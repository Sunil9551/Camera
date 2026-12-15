/*
 * Copyright 2026 Sunil Kumar
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://apache.org
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package camera.pixelcraft.lumina

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import androidx.annotation.NonNull
import androidx.annotation.Nullable
import java.util.ArrayList
import java.util.Collections

/**
 * Asks the phone what its camera and video encoder can really do, so the app never
 * has to guess. Budget phones and flagships answer differently; the app just follows
 * the answers (frame rate, resolution, bitrate, flash, zoom, anti-flicker).
 */
object CameraCapabilities {

    private const val TARGET_FPS = 30
    private const val MAX_WIDTH = 2880
    private const val MAX_PREVIEW_WIDTH = 1600
    private const val MAX_ZOOM = Float.MAX_VALUE
    private const val BITS_PER_PIXEL = 0.13f

    /** Audio (AAC) bitrate used by CbrVideoRecorder. It is counted inside the caps below. */
    const val AUDIO_BITRATE = 128_000

    private const val CAP_LOW_PIXELS = 1600L * 1200L
    private const val CAP_HIGH_PIXELS = 2880L * 2160L
    private const val CAP_LOW_BITRATE = 8_000_000L
    private const val CAP_HIGH_BITRATE = 24_000_000L
    private const val CAP_SAFETY = 0.985f

    private val FALLBACK_SIZE = Size(640, 480)
    @Volatile private var avcEncoders: List<MediaCodecInfo.VideoCapabilities>? = null

    /** Everything needed to start one recording, already checked against the device. */
    class RecordingConfig internal constructor(
        @JvmField val videoSize: Size,
        @JvmField val previewSize: Size,
        @JvmField @Nullable val fpsRange: Range<Int>?,
        @JvmField val frameRate: Int,
        /** VIDEO bitrate in bits per second (the audio bitrate comes on top of it). */
        @JvmField val bitrate: Int
    )

    /** Back camera first, then front, then any other usable camera. */
    @JvmStatic
    @Nullable
    fun findDefaultCameraId(@NonNull manager: CameraManager): String? {
        var id = findCameraId(manager, CameraCharacteristics.LENS_FACING_BACK)
        if (id == null) id = findCameraId(manager, CameraCharacteristics.LENS_FACING_FRONT)
        if (id == null) id = findCameraId(manager, -1)
        return id
    }

    /** First usable camera that faces the given direction. Pass -1 for any direction. */
    @JvmStatic
    @Nullable
    fun findCameraId(@NonNull manager: CameraManager, facing: Int): String? {
        try {
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (!isUsable(c)) continue
                    val lens = c.get(CameraCharacteristics.LENS_FACING)
                    if (facing == -1 || (lens != null && lens == facing)) return id
                } catch (_: CameraAccessException) {
                    // Some phones list cameras they refuse to describe. Skip those.
                } catch (_: IllegalArgumentException) {
                    // Some phones list cameras they refuse to describe. Skip those.
                }
            }
        } catch (_: CameraAccessException) {
        }
        return null
    }

    private fun isUsable(@NonNull c: CameraCharacteristics): Boolean {
        if (c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) == null) return false
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return true
        for (cap in caps) {
            if (cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) return true
        }
        return false
    }

    /** Picks the steadiest range supported, up to 30 fps. */
    @JvmStatic
    @Nullable
    fun pickFpsRange(@NonNull c: CameraCharacteristics): Range<Int>? {
        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        if (ranges.isEmpty()) return null
        var best: Range<Int>? = null
        for (r in ranges) {
            if (r.upper > TARGET_FPS) continue
            if (best == null || r.upper > best.upper ||
                (r.upper == best.upper && r.lower > best.lower)) {
                best = r
            }
        }
        if (best == null) {
            // Camera only offers ranges above 30 fps. Take the slowest one.
            for (r in ranges) {
                if (best == null || r.upper < best.upper) best = r
            }
        }
        return best
    }

    private fun frameRateFor(range: Range<Int>?): Int = range?.upper ?: TARGET_FPS

    /** All video sizes that both the camera and H.264 encoder can handle, smallest first. */
    @JvmStatic
    @NonNull
    fun getSupportedVideoSizes(@NonNull c: CameraCharacteristics): List<Size> {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val all = map?.getOutputSizes(MediaRecorder::class.java)
        if (all == null || all.isEmpty()) return ArrayList(Collections.singletonList(FALLBACK_SIZE))

        val fps = frameRateFor(pickFpsRange(c))
        val frameDurationNs = 1_000_000_000L / maxOf(1, fps)
        val fourByThree = ArrayList<Size>()
        val others = ArrayList<Size>()

        for (s in all) {
            if (s == null || s.width > MAX_WIDTH || s.width < s.height) continue
            if (map != null && !canCameraDeliver(map, s, frameDurationNs)) continue
            if (!isEncodable(s, fps)) continue
            if (isFourByThree(s)) fourByThree.add(s) else others.add(s)
        }

        val result = if (fourByThree.isNotEmpty()) fourByThree else others
        if (result.isEmpty()) {
            var smallest = all[0]
            for (s in all) if (area(s) < area(smallest)) smallest = s
            result.add(smallest)
        }
        result.sortWith(Comparator { a, b -> java.lang.Long.compare(area(a), area(b)) })
        return result
    }

    /** Picks the supported size whose width is closest to the wish, but not wider than maxWidth. */
    @JvmStatic
    @Nullable
    fun chooseVideoSize(@NonNull supported: List<Size>, preferredWidth: Int, maxWidth: Int): Size? {
        var best: Size? = null
        for (s in supported) {
            if (s.width > maxWidth) continue
            if (best == null || kotlin.math.abs(s.width - preferredWidth) <
                kotlin.math.abs(best.width - preferredWidth)) best = s
        }
        return best
    }

    /** Preview uses the same shape as the video so the picture is not stretched but stays small. */
    @JvmStatic
    @NonNull
    fun choosePreviewSize(@NonNull c: CameraCharacteristics, @NonNull videoSize: Size): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return videoSize
        var best: Size? = null
        for (s in sizes) {
            val sameShape = s.width.toLong() * videoSize.height == s.height.toLong() * videoSize.width
            if (!sameShape || s.width > MAX_PREVIEW_WIDTH) continue
            if (best == null || s.width > best.width) best = s
        }
        return best ?: videoSize
    }

    /** Builds a ready-to-use recording setup, or null if no size fits under maxWidth. */
    @JvmStatic
    @Nullable
    fun createConfig(
        @NonNull c: CameraCharacteristics,
        @NonNull supportedSizes: List<Size>,
        preferredWidth: Int,
        maxWidth: Int
    ): RecordingConfig? {
        val video = chooseVideoSize(supportedSizes, preferredWidth, maxWidth) ?: return null
        val fpsRange = pickFpsRange(c)
        val fps = frameRateFor(fpsRange)
        return RecordingConfig(video, choosePreviewSize(c, video), fpsRange, fps, calculateBitrate(video, fps))
    }

    private fun canCameraDeliver(map: StreamConfigurationMap, size: Size, frameDurationNs: Long): Boolean {
        return try {
            val minDuration = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
            minDuration <= 0L || minDuration <= frameDurationNs * 1.05
        } catch (_: IllegalArgumentException) {
            true
        }
    }

    private fun isFourByThree(s: Size): Boolean = s.width * 3 == s.height * 4
    private fun area(s: Size): Long = s.width.toLong() * s.height

    /** Audio + video together never go above the cap for this picture size. */
    private fun totalBitrateCap(@NonNull size: Size): Long {
        val pixels = area(size)
        if (pixels <= CAP_LOW_PIXELS) return CAP_LOW_BITRATE
        if (pixels >= CAP_HIGH_PIXELS) return CAP_HIGH_BITRATE
        val t = (pixels - CAP_LOW_PIXELS).toDouble() / (CAP_HIGH_PIXELS - CAP_LOW_PIXELS).toDouble()
        return (CAP_LOW_BITRATE + t * (CAP_HIGH_BITRATE - CAP_LOW_BITRATE)).toLong()
    }

    /** VIDEO bitrate for this size and fps. Audio is counted inside the total cap. */
    @JvmStatic
    fun calculateBitrate(@NonNull size: Size, fps: Int): Int {
        val safeFps = maxOf(1, fps).toLong()
        val videoCap = (totalBitrateCap(size) * CAP_SAFETY).toLong() - AUDIO_BITRATE
        var calculatedBitrate = (
            size.width.toDouble() * size.height * safeFps * BITS_PER_PIXEL.toDouble()
        ).toLong()
        calculatedBitrate = maxOf(500_000L, calculatedBitrate)
        calculatedBitrate = minOf(calculatedBitrate, videoCap)
        var bitrate = minOf(calculatedBitrate, Int.MAX_VALUE.toLong()).toInt()

        for (vc in getAvcEncoders()) {
            try {
                if (vc.isSizeSupported(size.width, size.height)) {
                    val bitrateRange = vc.bitrateRange
                    if (bitrateRange != null) bitrate = bitrateRange.clamp(bitrate)
                    break
                }
            } catch (_: RuntimeException) {
            }
        }
        // Our cap wins over whatever the encoder range said.
        return maxOf(500_000L, minOf(bitrate.toLong(), videoCap)).toInt()
    }

    private fun isEncodable(s: Size, fps: Int): Boolean {
        val encoders = getAvcEncoders()
        if (encoders.isEmpty()) return true
        for (vc in encoders) {
            try {
                if (vc.isSizeSupported(s.width, s.height) &&
                    vc.areSizeAndRateSupported(s.width, s.height, fps.toDouble())) return true
            } catch (_: RuntimeException) {
            }
        }
        return false
    }

    @Synchronized
    private fun getAvcEncoders(): List<MediaCodecInfo.VideoCapabilities> {
        avcEncoders?.let { return it }
        val list = ArrayList<MediaCodecInfo.VideoCapabilities>()
        try {
            val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in codecInfos) {
                if (!info.isEncoder) continue
                for (type in info.supportedTypes) {
                    if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(type, ignoreCase = true)) continue
                    try {
                        val vc = info.getCapabilitiesForType(type).videoCapabilities
                        if (vc != null) list.add(vc)
                    } catch (_: RuntimeException) {
                        // One broken codec must not stop the others.
                    }
                }
            }
        } catch (_: RuntimeException) {
        }
        avcEncoders = list
        return list
    }

    @JvmStatic
    fun hasFlash(@NonNull c: CameraCharacteristics): Boolean {
        val available = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
        return available != null && available
    }

    /** Digital zoom limit reported by the active camera hardware. */
    @JvmStatic
    fun maxZoom(@NonNull c: CameraCharacteristics): Float {
        val max = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: return 1.0f
        return minOf(max, MAX_ZOOM)
    }

    /** AUTO anti-banding (the phone picks 50/60 Hz itself) if supported, otherwise null. */
    @JvmStatic
    @Nullable
    fun pickAntibandingMode(@NonNull c: CameraCharacteristics): Int? {
        val modes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: return null
        for (mode in modes) {
            if (mode == CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO) return mode
        }
        return null
    }
}
