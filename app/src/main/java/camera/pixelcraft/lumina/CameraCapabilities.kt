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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Asks the phone what its camera and video encoder can really do, so the app never
 * has to guess. Budget phones and flagships answer differently; the app just follows
 * the answers (frame rate, resolution, bitrate, flash, zoom, anti-flicker).
 */
object CameraCapabilities {

    private const val TARGET_FPS = 30

    // Biggest 4:3 option we ever offer.
    private const val MAX_WIDTH = 2880

    // Preview does not need more.
    private const val MAX_PREVIEW_WIDTH = 1600

    private const val MAX_ZOOM = Float.MAX_VALUE

    // Bitrate formula (video only):
    // width × height × fps × 0.13
    private const val BITS_PER_PIXEL = 0.13f

    /** Audio (AAC) bitrate used by CbrVideoRecorder. It is counted inside the caps below. */
    const val AUDIO_BITRATE = 128_000

    // Hard caps for audio + video TOGETHER:
    //   up to 1600×1200 -> 8 Mbps   (1 minutes ≈ 60 MB)
    //   2880×2160       -> 24 Mbps
    // Sizes in between get a cap in between.
    private const val CAP_LOW_PIXELS = 1600L * 1200L
    private const val CAP_HIGH_PIXELS = 2880L * 2160L
    private const val CAP_LOW_BITRATE = 8_000_000L
    private const val CAP_HIGH_BITRATE = 24_000_000L

    // Stay ~1.5% under the cap so the MP4 container overhead can never push it over.
    private const val CAP_SAFETY = 0.985f

    private val FALLBACK_SIZE = Size(640, 480)

    private var avcEncoders: List<MediaCodecInfo.VideoCapabilities>? = null

    /** Everything needed to start one recording, already checked against the device. */
    class RecordingConfig internal constructor(
        val videoSize: Size,
        val previewSize: Size,
        val fpsRange: Range<Int>?,
        val frameRate: Int,
        /** VIDEO bitrate in bits per second (the audio bitrate comes on top of it). */
        val bitrate: Int
    )

    // ---------------------------------------------------------------------------------
    // Camera selection
    // ---------------------------------------------------------------------------------

    /** Back camera first, then front, then any other usable camera. */
    fun findDefaultCameraId(manager: CameraManager): String? {
        return findCameraId(manager, CameraCharacteristics.LENS_FACING_BACK)
            ?: findCameraId(manager, CameraCharacteristics.LENS_FACING_FRONT)
            ?: findCameraId(manager, -1)
    }

    /**
     * First usable camera that faces the given direction.
     * Pass -1 for "any direction".
     *
     * Cameras that only give depth/IR data are skipped.
     */
    fun findCameraId(manager: CameraManager, facing: Int): String? {
        try {
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)

                    if (!isUsable(c)) {
                        continue
                    }

                    val lens = c.get(CameraCharacteristics.LENS_FACING)

                    if (facing == -1 || (lens != null && lens == facing)) {
                        return id
                    }
                } catch (ignored: CameraAccessException) {
                    // Some phones list cameras they refuse to describe.
                    // Just skip those.
                } catch (ignored: IllegalArgumentException) {
                }
            }
        } catch (ignored: CameraAccessException) {
        }

        return null
    }

    private fun isUsable(c: CameraCharacteristics): Boolean {
        if (c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) == null) {
            return false
        }

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return true

        for (cap in caps) {
            if (cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                return true
            }
        }

        return false
    }

    // ---------------------------------------------------------------------------------
    // Frame rate
    // ---------------------------------------------------------------------------------

    /**
     * Picks the steadiest range the camera supports, up to 30 fps
     * (for example [30,30]).
     *
     * Returns null when the camera does not report ranges.
     */
    fun pickFpsRange(c: CameraCharacteristics): Range<Int>? {
        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)

        if (ranges == null || ranges.isEmpty()) {
            return null
        }

        var best: Range<Int>? = null

        for (r in ranges) {
            if (r.upper > TARGET_FPS) {
                continue
            }

            if (best == null
                || r.upper > best.upper
                || (r.upper == best.upper && r.lower > best.lower)
            ) {
                best = r
            }
        }

        if (best == null) {
            // Camera only offers ranges above 30 fps.
            // Take the slowest one.
            for (r in ranges) {
                if (best == null || r.upper < best.upper) {
                    best = r
                }
            }
        }

        return best
    }

    private fun frameRateFor(range: Range<Int>?): Int {
        return range?.upper ?: TARGET_FPS
    }

    // ---------------------------------------------------------------------------------
    // Resolution
    // ---------------------------------------------------------------------------------

    /**
     * All video sizes that BOTH the camera and the phone's H.264 encoder
     * can handle at the chosen frame rate, smallest first.
     *
     * Only 4:3 sizes are listed when the camera has any.
     */
    fun getSupportedVideoSizes(c: CameraCharacteristics): List<Size> {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return arrayListOf(FALLBACK_SIZE)

        val all: Array<Size>? = map.getOutputSizes(MediaRecorder::class.java)

        if (all == null || all.isEmpty()) {
            return arrayListOf(FALLBACK_SIZE)
        }

        val fps = frameRateFor(pickFpsRange(c))
        val frameDurationNs = 1_000_000_000L / max(1, fps)

        val fourByThree = ArrayList<Size>()
        val others = ArrayList<Size>()

        for (s in all) {
            if (s.width > MAX_WIDTH || s.width < s.height) {
                continue
            }

            if (!canCameraDeliver(map, s, frameDurationNs)) {
                continue
            }

            if (!isEncodable(s, fps)) {
                continue
            }

            if (isFourByThree(s)) {
                fourByThree.add(s)
            } else {
                others.add(s)
            }
        }

        val result = if (fourByThree.isNotEmpty()) fourByThree else others

        if (result.isEmpty()) {
            // Last resort: smallest size the camera offers.
            var smallest = all[0]

            for (s in all) {
                if (area(s) < area(smallest)) {
                    smallest = s
                }
            }

            result.add(smallest)
        }

        result.sortBy { area(it) }

        return result
    }

    /**
     * Picks the supported size whose width is closest to the wish,
     * but not wider than maxWidth.
     */
    fun chooseVideoSize(supported: List<Size>, preferredWidth: Int, maxWidth: Int): Size? {
        var best: Size? = null

        for (s in supported) {
            if (s.width > maxWidth) {
                continue
            }

            if (best == null
                || abs(s.width - preferredWidth) < abs(best.width - preferredWidth)
            ) {
                best = s
            }
        }

        return best
    }

    /**
     * Preview uses the same shape as the video
     * so the picture is not stretched but stays small.
     */
    fun choosePreviewSize(c: CameraCharacteristics, videoSize: Size): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        val sizes: Array<Size> = map?.getOutputSizes(SurfaceTexture::class.java)
            ?: return videoSize

        var best: Size? = null

        for (s in sizes) {
            val sameShape =
                s.width.toLong() * videoSize.height == s.height.toLong() * videoSize.width

            if (!sameShape || s.width > MAX_PREVIEW_WIDTH) {
                continue
            }

            if (best == null || s.width > best.width) {
                best = s
            }
        }

        return best ?: videoSize
    }

    /**
     * Builds a ready-to-use recording setup,
     * or null if no size fits under maxWidth.
     */
    fun createConfig(
        c: CameraCharacteristics,
        supportedSizes: List<Size>,
        preferredWidth: Int,
        maxWidth: Int
    ): RecordingConfig? {
        val video = chooseVideoSize(supportedSizes, preferredWidth, maxWidth) ?: return null

        val fpsRange = pickFpsRange(c)
        val fps = frameRateFor(fpsRange)

        return RecordingConfig(
            video,
            choosePreviewSize(c, video),
            fpsRange,
            fps,
            calculateBitrate(video, fps)
        )
    }

    private fun canCameraDeliver(
        map: StreamConfigurationMap,
        size: Size,
        frameDurationNs: Long
    ): Boolean {
        return try {
            val minDuration = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)

            minDuration <= 0 || minDuration <= frameDurationNs * 1.05
        } catch (e: IllegalArgumentException) {
            true
        }
    }

    private fun isFourByThree(s: Size): Boolean {
        return s.width * 3 == s.height * 4
    }

    private fun area(s: Size): Long {
        return s.width.toLong() * s.height
    }

    // ---------------------------------------------------------------------------------
    // Encoder (H.264)
    // ---------------------------------------------------------------------------------

    /**
     * Audio + video together never go above the cap for this picture size
     * (8 Mbps up to 1600×1200, 24 Mbps at 2880×2160).
     */
    private fun totalBitrateCap(size: Size): Long {
        val pixels = area(size)

        if (pixels <= CAP_LOW_PIXELS) {
            return CAP_LOW_BITRATE
        }

        if (pixels >= CAP_HIGH_PIXELS) {
            return CAP_HIGH_BITRATE
        }

        val t = (pixels - CAP_LOW_PIXELS).toDouble() / (CAP_HIGH_PIXELS - CAP_LOW_PIXELS).toDouble()

        return (CAP_LOW_BITRATE + t * (CAP_HIGH_BITRATE - CAP_LOW_BITRATE)).toLong()
    }

    /**
     * VIDEO bitrate for this size and fps.
     *
     * Bitrate scales with picture size and fps, is then limited so that
     * audio + video together stay under the cap, and finally squeezed
     * into what the encoder allows.
     *
     * Examples (30 fps):
     * 1600x1200 -> 7.75 Mbps video + 0.128 audio ≈ 7.88 Mbps total (2 min ≈ 118 MB)
     * 2880x2160 -> 23.5 Mbps video + 0.128 audio ≈ 23.6 Mbps total
     */
    fun calculateBitrate(size: Size, fps: Int): Int {
        val safeFps = max(1, fps).toLong()

        val videoCap = (totalBitrateCap(size) * CAP_SAFETY).toLong() - AUDIO_BITRATE

        var calculatedBitrate =
            (size.width.toDouble() * size.height * safeFps * BITS_PER_PIXEL).toLong()

        // Minimum bitrate = 500 kbps.
        calculatedBitrate = max(500_000L, calculatedBitrate)

        // The cap always wins.
        calculatedBitrate = min(calculatedBitrate, videoCap)

        var bitrate = min(calculatedBitrate, Int.MAX_VALUE.toLong()).toInt()

        for (vc in getAvcEncoders()) {
            try {
                if (vc.isSizeSupported(size.width, size.height)) {
                    val bitrateRange = vc.bitrateRange

                    if (bitrateRange != null) {
                        bitrate = bitrateRange.clamp(bitrate)
                    }

                    break
                }
            } catch (ignored: RuntimeException) {
            }
        }

        // Our cap wins over whatever the encoder range said.
        return max(500_000L, min(bitrate.toLong(), videoCap)).toInt()
    }

    private fun isEncodable(s: Size, fps: Int): Boolean {
        val encoders = getAvcEncoders()

        if (encoders.isEmpty()) {
            // Cannot check - let runtime fallback handle it.
            return true
        }

        for (vc in encoders) {
            try {
                if (vc.isSizeSupported(s.width, s.height)
                    && vc.areSizeAndRateSupported(s.width, s.height, fps.toDouble())
                ) {
                    return true
                }
            } catch (ignored: RuntimeException) {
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
                if (!info.isEncoder) {
                    continue
                }

                for (type in info.supportedTypes) {
                    if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(type, ignoreCase = true)) {
                        continue
                    }

                    try {
                        val vc = info.getCapabilitiesForType(type).videoCapabilities

                        if (vc != null) {
                            list.add(vc)
                        }
                    } catch (ignored: RuntimeException) {
                        // One broken codec must not stop the others.
                    }
                }
            }
        } catch (ignored: RuntimeException) {
        }

        avcEncoders = list

        return list
    }

    // ---------------------------------------------------------------------------------
    // Flash, zoom, anti-flicker
    // ---------------------------------------------------------------------------------

    fun hasFlash(c: CameraCharacteristics): Boolean {
        return c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    }

    /** Digital zoom limit reported by the active camera hardware. */
    fun maxZoom(c: CameraCharacteristics): Float {
        val max = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: return 1.0f

        return min(max, MAX_ZOOM)
    }

    /**
     * AUTO anti-banding (the phone picks 50/60 Hz itself)
     * if supported, otherwise null.
     */
    fun pickAntibandingMode(c: CameraCharacteristics): Int? {
        val modes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
            ?: return null

        for (mode in modes) {
            if (mode == CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO) {
                return mode
            }
        }

        return null
    }
}
