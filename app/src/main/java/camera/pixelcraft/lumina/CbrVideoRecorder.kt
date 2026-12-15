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
 * (setOutputFile, prepare, getSurface, start, pause, resume, stop, release),
 * so MainActivity changes very little.
 */
class CbrVideoRecorder(
    private val width: Int,
    private val height: Int,
    frameRate: Int,
    private val videoBitrate: Int,
    orientationHint: Int,
    withAudio: Boolean
) {
    private val frameRate: Int = maxOf(1, frameRate)
    private val orientationHint: Int = ((orientationHint % 360) + 360) % 360
    private var withAudio: Boolean = withAudio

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
    @Volatile private var lastAudioPtsUs = -1L

    /** The descriptor must be opened read + write ("rw"). */
    fun setOutputFile(fd: FileDescriptor) {
        outputFd = fd
        outputPath = null
    }

    fun setOutputFile(path: String) {
        outputPath = path
        outputFd = null
    }

    @Throws(IOException::class)
    fun prepare() {
        if (prepared) throw IllegalStateException("Already prepared")
        if (outputFd == null && outputPath == null) throw IOException("No output file set")

        try {
            setUpVideoEncoder()
            if (withAudio) {
                try {
                    setUpAudio()
                } catch (e: IOException) {
                    Log.w(TAG, "Recording without sound: ${e.message}")
                    releaseAudio()
                    withAudio = false
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Recording without sound: ${e.message}")
                    releaseAudio()
                    withAudio = false
                }
            }
            setUpMuxer()
            synchronized(muxerLock) { audioActive = withAudio }
            prepared = true
        } catch (e: IOException) {
            release()
            throw e
        } catch (e: RuntimeException) {
            release()
            throw e
        }
    }

    @Throws(IOException::class)
    private fun setUpVideoEncoder() {
        var codec = MediaCodec.createEncoderByType(VIDEO_MIME)
        var cbr = supportsCbr(codec)
        try {
            codec.configure(buildVideoFormat(cbr), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: RuntimeException) {
            codec.release()
            if (!cbr) throw e
            // Some phones say they support CBR and then refuse it. Try plain mode.
            Log.w(TAG, "CBR rejected, using guarded VBR: ${e.message}")
            cbr = false
            codec = MediaCodec.createEncoderByType(VIDEO_MIME)
            codec.configure(buildVideoFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        Log.i(TAG, "Video encoder: ${if (cbr) "CBR" else "VBR + guard"} @ $videoBitrate bps")
        inputSurface = codec.createInputSurface()
        videoCodec = codec
    }

    private fun buildVideoFormat(cbr: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (cbr) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }
        return format
    }

    private fun supportsCbr(codec: MediaCodec): Boolean {
        return try {
            val caps = codec.codecInfo.getCapabilitiesForType(VIDEO_MIME).encoderCapabilities
            caps != null && caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        } catch (_: RuntimeException) {
            false
        }
    }

    @Throws(IOException::class)
    private fun setUpAudio() {
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE, channelConfig, encoding)
        if (minBuffer <= 0) throw IOException("Microphone is not available")

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AUDIO_SAMPLE_RATE,
            channelConfig,
            encoding,
            maxOf(minBuffer * 2, AUDIO_SAMPLE_RATE * 2 * 2)
        )
        if (audioRecord!!.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone could not be opened")

        val format = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, CameraCapabilities.AUDIO_BITRATE)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_READ_BYTES * 4)

        audioCodec = MediaCodec.createEncoderByType(AUDIO_MIME)
        audioCodec!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    @Throws(IOException::class)
    private fun setUpMuxer() {
        val fd = outputFd
        muxer = if (fd != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw IOException("Writing to a descriptor needs Android 8.0 or newer")
            }
            MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            MediaMuxer(outputPath!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        muxer!!.setOrientationHint(orientationHint)
    }

    /** The camera draws into this surface. Valid after prepare(). */
    fun getSurface(): Surface? = inputSurface

    fun start() {
        if (!prepared || started) throw IllegalStateException("Recorder is not ready to start")
        videoCodec!!.start()
        if (withAudio) audioCodec!!.start()
        started = true
        videoThread = Thread({ videoLoop() }, "cbr-video").also { it.start() }
        if (withAudio) audioThread = Thread({ audioLoop() }, "cbr-audio").also { it.start() }
    }

    fun pause() {
        if (!started || stopped || paused) return
        pauseStartNanos = System.nanoTime()
        paused = true
    }

    fun resume() {
        if (!started || stopped || !paused) return
        pausedTotalUs += (System.nanoTime() - pauseStartNanos) / 1000L
        waitingForKeyFrame = true
        requestKeyFrame()
        paused = false
    }

    private fun requestKeyFrame() {
        try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            videoCodec!!.setParameters(params)
        } catch (_: RuntimeException) {
            // The next regular key frame (at most 1 s away) does the same job.
        }
    }

    /** Finishes the file. Throws IllegalStateException when nothing usable was recorded. */
    fun stop() {
        if (!started || stopped) throw IllegalStateException("Recorder is not running")
        stopped = true
        stopRequested = true
        try {
            videoCodec!!.signalEndOfInputStream()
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
                    muxer!!.stop()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "muxer.stop: ${e.message}")
                    failed = true
                }
                muxerStarted = false
            }
        }
        if (!hadData || failed || videoSamples == 0L) throw IllegalStateException("Nothing was recorded")
    }

    private fun join(thread: Thread?, timeoutMs: Long) {
        if (thread == null) return
        try {
            thread.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Safe to call at any time, any number of times. */
    fun release() {
        if (released) return
        released = true
        stopRequested = true
        if (started && !stopped) {
            try { videoCodec?.signalEndOfInputStream() } catch (_: RuntimeException) { }
            join(videoThread, RELEASE_JOIN_MS)
            join(audioThread, RELEASE_JOIN_MS)
        }
        synchronized(muxerLock) {
            muxerLock.notifyAll()
            if (muxerStarted && muxer != null) {
                try { muxer!!.stop() } catch (_: RuntimeException) { }
                muxerStarted = false
            }
        }
        releaseCodec(videoCodec)
        videoCodec = null
        inputSurface?.let { it.release() }
        inputSurface = null
        releaseAudio()
        try { muxer?.release() } catch (_: RuntimeException) { }
        muxer = null
    }

    private fun releaseAudio() {
        val record = audioRecord
        if (record != null) {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (_: RuntimeException) { }
            try { record.release() } catch (_: RuntimeException) { }
            audioRecord = null
        }
        releaseCodec(audioCodec)
        audioCodec = null
    }

    private fun releaseCodec(codec: MediaCodec?) {
        if (codec == null) return
        if (started) {
            try { codec.stop() } catch (_: RuntimeException) { }
        }
        try { codec.release() } catch (_: RuntimeException) { }
    }

    // Muxer helpers
    private fun addTrackAndWait(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            if (muxerStarted) return
            if (isVideo) {
                videoTrack = muxer!!.addTrack(format)
            } else {
                if (!audioActive) return
                audioTrack = muxer!!.addTrack(format)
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
        if (muxerStarted || videoTrack < 0) return
        if (audioActive && audioTrack < 0) return
        muxer!!.start()
        muxerStarted = true
        muxerLock.notifyAll()
    }

    private fun disableAudio() {
        synchronized(muxerLock) {
            audioActive = false
            try { startMuxerIfReadyLocked() } catch (_: RuntimeException) { failed = true }
            muxerLock.notifyAll()
        }
    }

    private fun writeSample(isVideo: Boolean, data: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
        synchronized(muxerLock) {
            if (!muxerStarted) return false
            val track = if (isVideo) videoTrack else audioTrack
            if (track < 0) return false
            return try {
                muxer!!.writeSampleData(track, data, info)
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "writeSampleData: ${e.message}")
                if (isVideo) failed = true
                false
            }
        }
    }

    // Video thread
    private fun videoLoop() {
        val info = MediaCodec.BufferInfo()
        var basePtsUs = -1L
        var lastPtsUs = -1L
        var lastGuardUs = 0L
        var writtenBytes = 0L
        var liveBitrate = videoBitrate
        try {
            while (true) {
                val codec = videoCodec ?: break
                val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrackAndWait(true, codec.outputFormat)
                    continue
                }
                if (index < 0) continue

                val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val data = codec.getOutputBuffer(index)
                if (data != null && info.size > 0 && !codecConfig && !paused) {
                    val keyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    if (!waitingForKeyFrame || keyFrame) {
                        waitingForKeyFrame = false
                        if (basePtsUs < 0) basePtsUs = info.presentationTimeUs
                        var ptsUs = info.presentationTimeUs - basePtsUs - pausedTotalUs
                        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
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
                if (endOfStream) break
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Video encoding stopped: ${e.message}")
            failed = true
        }
    }

    private fun guardBitrate(writtenBytes: Long, recordedUs: Long, liveBitrate: Int): Int {
        if (recordedUs < GUARD_WARMUP_US) return liveBitrate
        val averageBps = writtenBytes * 8_000_000.0 / recordedUs
        var next = liveBitrate
        Log.i(TAG, "BITRATE CHECK: target=${videoBitrate}bps, actualAverage=${averageBps.toLong()}bps, live=${liveBitrate}bps, videoBytes=$writtenBytes, recordedSeconds=${recordedUs / 1_000_000.0}")
        if (averageBps > videoBitrate) {
            next = maxOf(videoBitrate * GUARD_MIN_FACTOR, liveBitrate * 0.85).toInt()
        } else if (averageBps < videoBitrate * 0.97 && liveBitrate < videoBitrate) {
            next = minOf(videoBitrate.toDouble(), liveBitrate * 1.10).toInt()
        }
        if (next == liveBitrate) return liveBitrate
        return try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next)
            videoCodec!!.setParameters(params)
            Log.i(TAG, "GUARD UPDATED: $liveBitrate -> ${next}bps")
            next
        } catch (e: RuntimeException) {
            Log.e(TAG, "GUARD FAILED: could not change bitrate from $liveBitrate to $next bps", e)
            liveBitrate
        }
    }

    // Audio thread
    private fun audioLoop() {
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(AUDIO_READ_BYTES)
        var samplesFed = 0L
        var inputDone = false
        var outputDone = false
        try {
            val record = audioRecord ?: throw IllegalStateException("Microphone is not available")
            val codec = audioCodec ?: throw IllegalStateException("Audio encoder is not available")
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IllegalStateException("Microphone is busy")
            while (!outputDone) {
                if (!inputDone) {
                    if (stopRequested) {
                        val input = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (input >= 0) {
                            codec.queueInputBuffer(input, 0, 0, samplesFed * 1_000_000L / AUDIO_SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    } else {
                        val n = record.read(pcm, 0, pcm.size)
                        if (n < 0) throw IllegalStateException("Microphone read error $n")
                        // While paused the microphone keeps running (so nothing piles up), but sound is discarded.
                        if (n > 0 && !paused) samplesFed = feedAudio(pcm, n, samplesFed, info)
                    }
                }
                outputDone = drainAudio(info, inputDone)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Audio stopped: ${e.message}")
            disableAudio()
        }
    }

    private fun feedAudio(pcm: ByteArray, length: Int, samplesFed: Long, info: MediaCodec.BufferInfo): Long {
        var offset = 0
        var samples = samplesFed
        while (offset < length) {
            val codec = audioCodec ?: throw IllegalStateException("Audio encoder is not available")
            val input = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (input < 0) {
                drainAudio(info, false)
                if (stopRequested) return samples
                continue
            }
            val buffer = codec.getInputBuffer(input) ?: throw IllegalStateException("No audio input buffer")
            buffer.clear()
            val chunk = minOf(buffer.remaining(), length - offset) and -2
            if (chunk <= 0) throw IllegalStateException("Audio buffer too small")
            buffer.put(pcm, offset, chunk)
            codec.queueInputBuffer(input, 0, chunk, samples * 1_000_000L / AUDIO_SAMPLE_RATE, 0)
            samples += chunk / 2
            offset += chunk
        }
        return samples
    }

    /** Returns true once the encoder has delivered its last buffer. */
    private fun drainAudio(info: MediaCodec.BufferInfo, waitForEnd: Boolean): Boolean {
        val timeoutUs = if (waitForEnd) DEQUEUE_TIMEOUT_US else 0L
        while (true) {
            val codec = audioCodec ?: return true
            val index = codec.dequeueOutputBuffer(info, timeoutUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrackAndWait(false, codec.outputFormat)
                continue
            }
            if (index < 0) continue
            val endOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            val data = codec.getOutputBuffer(index)
            if (data != null && info.size > 0 && !codecConfig) {
                var ptsUs = info.presentationTimeUs
                if (ptsUs <= lastAudioPtsUs) ptsUs = lastAudioPtsUs + 1
                lastAudioPtsUs = ptsUs
                val size = info.size
                data.position(info.offset)
                data.limit(info.offset + size)
                info.set(info.offset, size, ptsUs, info.flags)
                writeSample(false, data, info)
            }
            codec.releaseOutputBuffer(index, false)
            if (endOfStream) return true
        }
    }

    companion object {
        private const val TAG = "CbrVideoRecorder"
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_READ_BYTES = 4096
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val AUDIO_WAIT_MS = 3_000L
        private const val STOP_JOIN_MS = 4_000L
        private const val RELEASE_JOIN_MS = 1_000L
        private const val GUARD_WARMUP_US = 3_000_000L
        private const val GUARD_INTERVAL_US = 1_000_000L
        private const val GUARD_MIN_FACTOR = 0.6f
    }
}
