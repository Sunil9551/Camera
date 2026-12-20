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

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Records H.264 video + AAC audio into an MP4 with a bitrate that stays put.
 *
 * Why this exists: MediaRecorder only treats the bitrate as a hint. Most phones then run
 * the encoder in VBR mode, so a busy outdoor scene can double the file size while a calm
 * indoor scene halves it. Here the encoder is asked for CBR (constant bitrate) directly.
 *
 * Phones whose encoder cannot do CBR get a second safety net: the real bitrate written to
 * the file is measured every second and the encoder is told to slow down whenever the
 * running average goes above the target.
 *
 * The public methods have the same names and order as MediaRecorder
 * (setOutputFile, prepare, surface, start, pause, resume, stop, release),
 * so MainActivity changes very little.
 *
 * @param videoBitrate video bits per second. Audio (128 kbps) is added on top,
 *                     so pass (total limit - audio).
 */
@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class CbrVideoRecorder(
    private val width: Int,
    private val height: Int,
    frameRate: Int,
    private val videoBitrate: Int,
    orientationHint: Int,
    private var withAudio: Boolean
) {

    private val frameRate: Int = max(1, frameRate)
    private val orientationHint: Int = ((orientationHint % 360) + 360) % 360

    private var outputFd: FileDescriptor? = null
    private var outputPath: String? = null

    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // Muxer state - everything below is guarded by muxerLock.
    private val muxerLock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private var audioActive = false

    private var prepared = false
    private var started = false
    private var stopped = false
    private var released = false

    @Volatile private var stopRequested = false
    @Volatile private var failed = false
    @Volatile private var paused = false
    @Volatile private var waitingForKeyFrame = false
    @Volatile private var pausedTotalUs = 0L
    @Volatile private var videoSamples = 0L

    private var pauseStartNanos = 0L
    private var lastAudioPtsUs = -1L

    // ---------------------------------------------------------------------------------
    // Output
    // ---------------------------------------------------------------------------------

    /** The descriptor must be opened read + write ("rw"). */
    fun setOutputFile(fd: FileDescriptor) {
        outputFd = fd
        outputPath = null
    }

    fun setOutputFile(path: String) {
        outputPath = path
        outputFd = null
    }

    // ---------------------------------------------------------------------------------
    // Prepare
    // ---------------------------------------------------------------------------------

    @Throws(IOException::class)
    fun prepare() {
        check(!prepared) { "Already prepared" }
        if (outputFd == null && outputPath == null) {
            throw IOException("No output file set")
        }

        try {
            setUpVideoEncoder()

            if (withAudio) {
                try {
                    setUpAudio()
                } catch (e: Exception) {
                    // No microphone is not a reason to refuse recording video.
                    Log.w(TAG, "Recording without sound: ${e.message}")
                    releaseAudio()
                    withAudio = false
                }
            }

            setUpMuxer()

            synchronized(muxerLock) {
                audioActive = withAudio
            }
            prepared = true
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    @Throws(IOException::class)
    private fun setUpVideoEncoder() {
        var codec = MediaCodec.createEncoderByType(VIDEO_MIME)
        var cbr = supportsCbr(codec)

        try {
            codec.configure(
                buildVideoFormat(cbr),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        } catch (e: RuntimeException) {
            codec.release()

            if (!cbr) {
                throw e
            }

            // Some phones say they support CBR and then refuse it. Try plain mode.
            Log.w(TAG, "CBR rejected, using guarded VBR: ${e.message}")
            cbr = false
            codec = MediaCodec.createEncoderByType(VIDEO_MIME)
            codec.configure(
                buildVideoFormat(false),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        }

        Log.i(TAG, "Video encoder: ${if (cbr) "CBR" else "VBR + guard"} @ $videoBitrate bps")

        inputSurface = codec.createInputSurface()
        videoCodec = codec
    }

    private fun buildVideoFormat(cbr: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (cbr) {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        }
        return format
    }

    private fun supportsCbr(codec: MediaCodec): Boolean {
        return try {
            val caps = codec.codecInfo
                .getCapabilitiesForType(VIDEO_MIME)
                .encoderCapabilities

            caps != null && caps.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        } catch (e: RuntimeException) {
            false
        }
    }

    @Throws(IOException::class)
    private fun setUpAudio() {
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minBuffer = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            channelConfig,
            encoding
        )
        if (minBuffer <= 0) {
            throw IOException("Microphone is not available")
        }

        // About 2 seconds of room. At the very start the audio thread may have to wait for the
        // first video frame; a big buffer means no sound is lost (and none shifts) meanwhile.
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_SAMPLE_RATE,
            channelConfig,
            encoding,
            max(minBuffer * 2, AUDIO_SAMPLE_RATE * 2 * 2)
        )
        audioRecord = record
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            throw IOException("Microphone could not be opened")
        }

        val format = MediaFormat.createAudioFormat(
            AUDIO_MIME,
            AUDIO_SAMPLE_RATE,
            1
        )
        format.setInteger(
            MediaFormat.KEY_AAC_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AACObjectLC
        )
        format.setInteger(
            MediaFormat.KEY_BIT_RATE,
            CameraCapabilities.AUDIO_BITRATE
        )
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_READ_BYTES * 4)

        val codec = MediaCodec.createEncoderByType(AUDIO_MIME)
        audioCodec = codec
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    @Throws(IOException::class)
    private fun setUpMuxer() {
        val fd = outputFd
        val path = outputPath

        val newMuxer = if (fd != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw IOException("Writing to a descriptor needs Android 8.0 or newer")
            }
            MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            MediaMuxer(path!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        newMuxer.setOrientationHint(orientationHint)
        muxer = newMuxer
    }

    /** The camera draws into this surface. Valid after prepare(). */
    val surface: Surface?
        get() = inputSurface

    // ---------------------------------------------------------------------------------
    // Start / pause / resume / stop
    // ---------------------------------------------------------------------------------

    fun start() {
        check(prepared && !started) { "Recorder is not ready to start" }

        videoCodec!!.start()
        if (withAudio) {
            audioCodec!!.start()
        }
        started = true

        videoThread = Thread({ videoLoop() }, "cbr-video").also { it.start() }

        if (withAudio) {
            audioThread = Thread({ audioLoop() }, "cbr-audio").also { it.start() }
        }
    }

    fun pause() {
        if (!started || stopped || paused) {
            return
        }
        pauseStartNanos = System.nanoTime()
        paused = true
    }

    fun resume() {
        if (!started || stopped || !paused) {
            return
        }

        // Video frames written after the pause must not point back at frames we threw
        // away, so wait for a fresh key frame and ask the encoder for one right now.
        pausedTotalUs += (System.nanoTime() - pauseStartNanos) / 1000L
        waitingForKeyFrame = true
        requestKeyFrame()
        paused = false
    }

    private fun requestKeyFrame() {
        try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            videoCodec?.setParameters(params)
        } catch (ignored: RuntimeException) {
            // The next regular key frame (at most 1 s away) does the same job.
        }
    }

    /**
     * Finishes the file. Throws IllegalStateException when nothing usable was recorded,
     * exactly like MediaRecorder.stop() does when it was stopped too early.
     */
    fun stop() {
        check(started && !stopped) { "Recorder is not running" }
        stopped = true
        stopRequested = true

        try {
            videoCodec?.signalEndOfInputStream()
        } catch (e: RuntimeException) {
            Log.w(TAG, "signalEndOfInputStream: ${e.message}")
        }

        join(videoThread, STOP_JOIN_MS)
        join(audioThread, STOP_JOIN_MS)

        var hadData = false
        synchronized(muxerLock) {
            muxerLock.notifyAll()
            hadData = muxerStarted
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "muxer.stop: ${e.message}")
                    failed = true
                }
                muxerStarted = false
            }
        }

        if (!hadData || failed || videoSamples == 0L) {
            throw IllegalStateException("Nothing was recorded")
        }
    }

    /** Safe to call at any time, any number of times. */
    fun release() {
        if (released) {
            return
        }
        released = true
        stopRequested = true

        if (started && !stopped) {
            try {
                videoCodec?.signalEndOfInputStream()
            } catch (ignored: RuntimeException) {
            }
            join(videoThread, RELEASE_JOIN_MS)
            join(audioThread, RELEASE_JOIN_MS)
        }

        synchronized(muxerLock) {
            muxerLock.notifyAll()
            val m = muxer
            if (muxerStarted && m != null) {
                try {
                    m.stop()
                } catch (ignored: RuntimeException) {
                }
                muxerStarted = false
            }
        }

        releaseCodec(videoCodec)
        videoCodec = null

        inputSurface?.release()
        inputSurface = null

        releaseAudio()

        muxer?.let {
            try {
                it.release()
            } catch (ignored: RuntimeException) {
            }
        }
        muxer = null
    }

    private fun releaseAudio() {
        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            } catch (ignored: RuntimeException) {
            }
            try {
                record.release()
            } catch (ignored: RuntimeException) {
            }
        }
        audioRecord = null

        releaseCodec(audioCodec)
        audioCodec = null
    }

    private fun releaseCodec(codec: MediaCodec?) {
        if (codec == null) {
            return
        }
        if (started) {
            try {
                codec.stop()
            } catch (ignored: RuntimeException) {
            }
        }
        try {
            codec.release()
        } catch (ignored: RuntimeException) {
        }
    }

    // ---------------------------------------------------------------------------------
    // Muxer helpers
    // ---------------------------------------------------------------------------------

    /**
     * Adds a track. The MP4 can only start once every track is known, so this waits
     * for the other one. A missing microphone never blocks the video for more than
     * AUDIO_WAIT_MS - after that the clip is simply recorded without sound.
     */
    private fun addTrackAndWait(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            if (muxerStarted) {
                return // tracks cannot be added after start
            }

            val m = muxer ?: return

            if (isVideo) {
                videoTrack = m.addTrack(format)
            } else {
                if (!audioActive) {
                    return
                }
                audioTrack = m.addTrack(format)
            }

            startMuxerIfReadyLocked()

            val deadline = SystemClock.elapsedRealtime() + AUDIO_WAIT_MS

            while (!muxerStarted && !failed && !stopRequested) {
                try {
                    if (isVideo) {
                        val left = deadline - SystemClock.elapsedRealtime()
                        if (left <= 0) {
                            audioActive = false
                            startMuxerIfReadyLocked()
                            break
                        }
                        muxerLock.wait(left)
                    } else {
                        muxerLock.wait(50)
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun startMuxerIfReadyLocked() {
        if (muxerStarted || videoTrack < 0) {
            return
        }
        if (audioActive && audioTrack < 0) {
            return
        }
        muxer?.start()
        muxerStarted = true
        muxerLock.notifyAll()
    }

    private fun disableAudio() {
        synchronized(muxerLock) {
            audioActive = false
            try {
                startMuxerIfReadyLocked()
            } catch (e: RuntimeException) {
                failed = true
            }
            muxerLock.notifyAll()
        }
    }

    private fun writeSample(
        isVideo: Boolean,
        data: ByteBuffer,
        info: MediaCodec.BufferInfo
    ): Boolean {
        return synchronized(muxerLock) {
            if (!muxerStarted) {
                return@synchronized false
            }

            val track = if (isVideo) videoTrack else audioTrack
            if (track < 0) {
                return@synchronized false
            }

            try {
                muxer?.writeSampleData(track, data, info)
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "writeSampleData: ${e.message}")
                if (isVideo) {
                    failed = true
                }
                false
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Video thread
    // ---------------------------------------------------------------------------------

    private fun videoLoop() {
        val info = MediaCodec.BufferInfo()

        var basePtsUs = -1L
        var lastPtsUs = -1L
        var lastGuardUs = 0L
        var writtenBytes = 0L
        var liveBitrate = videoBitrate

        try {
            val codec = videoCodec ?: return

            while (true) {

                val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)

                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue
                }

                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrackAndWait(true, codec.outputFormat)
                    continue
                }

                if (index < 0) {
                    continue
                }

                val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                val data = codec.getOutputBuffer(index)

                if (data != null && info.size > 0 && !codecConfig && !paused) {

                    val keyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                    if (!waitingForKeyFrame || keyFrame) {
                        waitingForKeyFrame = false

                        if (basePtsUs < 0) {
                            basePtsUs = info.presentationTimeUs
                        }

                        // Time starts at 0 and the paused part is cut out.
                        var ptsUs = info.presentationTimeUs - basePtsUs - pausedTotalUs
                        if (ptsUs <= lastPtsUs) {
                            ptsUs = lastPtsUs + 1
                        }
                        lastPtsUs = ptsUs

                        val size = info.size
                        data.position(info.offset)
                        data.limit(info.offset + size)
                        info.set(info.offset, size, ptsUs, info.flags)

                        if (writeSample(true, data, info)) {
                            writtenBytes += size
                            videoSamples++

                            if (ptsUs - lastGuardUs >= GUARD_INTERVAL_US) {
                                lastGuardUs = ptsUs
                                liveBitrate = guardBitrate(writtenBytes, ptsUs, liveBitrate)
                            }
                        }
                    }
                }

                codec.releaseOutputBuffer(index, false)

                if (endOfStream) {
                    break
                }
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Video encoding stopped: ${e.message}")
            failed = true
        }
    }

    /**
     * The safety net. Compares the real average bitrate with the target and
     * tells the encoder to go lower (or back up) when needed.
     * With a working CBR encoder this almost never changes anything.
     */
    private fun guardBitrate(writtenBytes: Long, recordedUs: Long, liveBitrate: Int): Int {
        if (recordedUs < GUARD_WARMUP_US) {
            return liveBitrate
        }

        val averageBps = writtenBytes * 8_000_000.0 / recordedUs
        var next = liveBitrate

        Log.i(
            TAG, "BITRATE CHECK: target=${videoBitrate}bps, actualAverage=${averageBps.toLong()}bps, " +
                    "live=${liveBitrate}bps, videoBytes=$writtenBytes, " +
                    "recordedSeconds=${recordedUs / 1_000_000.0}"
        )

        if (averageBps > videoBitrate) {
            next = max(
                (videoBitrate * GUARD_MIN_FACTOR).toDouble(),
                liveBitrate * 0.85
            ).toInt()
        } else if (averageBps < videoBitrate * 0.97 && liveBitrate < videoBitrate) {
            next = min(videoBitrate.toDouble(), liveBitrate * 1.10).toInt()
        }

        if (next == liveBitrate) {
            return liveBitrate
        }

        return try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next)
            videoCodec?.setParameters(params)
            Log.i(TAG, "GUARD UPDATED: $liveBitrate -> ${next}bps")
            next
        } catch (e: RuntimeException) {
            Log.e(TAG, "GUARD FAILED: could not change bitrate from $liveBitrate to ${next}bps", e)
            liveBitrate
        }
    }

    // ---------------------------------------------------------------------------------
    // Audio thread
    // ---------------------------------------------------------------------------------

    private fun audioLoop() {
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(AUDIO_READ_BYTES)

        var samplesFed = 0L
        var inputDone = false
        var outputDone = false

        try {
            val record = audioRecord ?: return
            val codec = audioCodec ?: return

            record.startRecording()

            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Microphone is busy")
            }

            while (!outputDone) {

                if (!inputDone) {
                    if (stopRequested) {
                        val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (inIndex >= 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                samplesFed * 1_000_000L / AUDIO_SAMPLE_RATE,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        }
                    } else {
                        val n = record.read(pcm, 0, pcm.size)
                        if (n < 0) {
                            throw IllegalStateException("Microphone read error $n")
                        }

                        // While paused the microphone keeps running (so nothing piles up)
                        // but the sound is thrown away.
                        if (n > 0 && !paused) {
                            samplesFed = feedAudio(codec, pcm, n, samplesFed, info)
                        }
                    }
                }

                outputDone = drainAudio(codec, info, inputDone)
            }
        } catch (e: RuntimeException) {
            // Video keeps going; the clip just has no (more) sound.
            Log.w(TAG, "Audio stopped: ${e.message}")
            disableAudio()
        }
    }

    private fun feedAudio(
        codec: MediaCodec,
        pcm: ByteArray,
        length: Int,
        samplesFedSoFar: Long,
        info: MediaCodec.BufferInfo
    ): Long {
        var samplesFed = samplesFedSoFar
        var offset = 0

        while (offset < length) {

            val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)

            if (inIndex < 0) {
                // Encoder is full - empty its output first.
                drainAudio(codec, info, false)
                if (stopRequested) {
                    return samplesFed
                }
                continue
            }

            val buffer = codec.getInputBuffer(inIndex)
                ?: throw IllegalStateException("No audio input buffer")
            buffer.clear()

            // Whole 16-bit samples only.
            val chunk = min(buffer.remaining(), length - offset) and 1.inv()
            if (chunk <= 0) {
                throw IllegalStateException("Audio buffer too small")
            }

            buffer.put(pcm, offset, chunk)

            codec.queueInputBuffer(
                inIndex,
                0,
                chunk,
                samplesFed * 1_000_000L / AUDIO_SAMPLE_RATE,
                0
            )

            samplesFed += chunk / 2
            offset += chunk
        }

        return samplesFed
    }

    /** Returns true once the encoder has delivered its last buffer. */
    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo, waitForEnd: Boolean): Boolean {
        val timeoutUs = if (waitForEnd) DEQUEUE_TIMEOUT_US else 0L

        while (true) {

            val index = codec.dequeueOutputBuffer(info, timeoutUs)

            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false
            }

            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrackAndWait(false, codec.outputFormat)
                continue
            }

            if (index < 0) {
                continue
            }

            val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

            val data = codec.getOutputBuffer(index)

            if (data != null && info.size > 0 && !codecConfig) {

                var ptsUs = info.presentationTimeUs
                if (ptsUs <= lastAudioPtsUs) {
                    ptsUs = lastAudioPtsUs + 1
                }
                lastAudioPtsUs = ptsUs

                val size = info.size
                data.position(info.offset)
                data.limit(info.offset + size)
                info.set(info.offset, size, ptsUs, info.flags)

                writeSample(false, data, info)
            }

            codec.releaseOutputBuffer(index, false)

            if (endOfStream) {
                return true
            }
        }
    }

    private companion object {

        const val TAG = "CbrVideoRecorder"

        const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC

        const val AUDIO_SAMPLE_RATE = 44_100
        const val AUDIO_READ_BYTES = 4096

        const val DEQUEUE_TIMEOUT_US = 10_000L

        // If the microphone is not ready this soon after the first video frame,
        // the clip is recorded without sound instead of not recording at all.
        const val AUDIO_WAIT_MS = 3_000L

        const val STOP_JOIN_MS = 4_000L
        const val RELEASE_JOIN_MS = 1_000L

        // Bitrate guard: start checking after 3 s, then once per second of recorded video.
        const val GUARD_WARMUP_US = 3_000_000L
        const val GUARD_INTERVAL_US = 1_000_000L
        const val GUARD_MIN_FACTOR = 0.6f

        fun join(thread: Thread?, timeoutMs: Long) {
            if (thread == null) {
                return
            }
            try {
                thread.join(timeoutMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
