package com.camwiz.probe.camera

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent MediaCodec (HEVC/AVC) + AudioRecord (UNPROCESSED/CAMCORDER/MIC) -> MediaMuxer engine.
 * Never restarts during camera swaps, sharing one monotonic CLOCK_MONOTONIC PTS origin so
 * Rear <-> Front (concurrent or hot-swap) always outputs 1 clean, synced MP4 file.
 */
class VideoRecorderEngine(
    private val context: Context,
    private val onStatus: (String) -> Unit
) {
    private val muxerLock = Object()
    private var muxer: MediaMuxer? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var audioEnabled = false
    private var muxerStarted = false
    private var videoFramesWritten = 0L

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    var inputSurface: Surface? = null
        private set
    var startTimestampNs: Long = 0L
        private set

    private val recording = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    private var lastAudioPtsUs = -1L

    @SuppressLint("MissingPermission")
    fun start(
        width: Int,
        height: Int,
        config: RecordingConfig,
        recordAudio: Boolean
    ): Result<Uri> = runCatching {
        check(!recording.get()) { "Recorder already running" }

        val (uri, pfd) = MediaSaver.createPendingVideoEntry(context)
        outputUri = uri
        outputPfd = pfd
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        videoFramesWritten = 0L
        lastAudioPtsUs = -1L
        audioEnabled = recordAudio

        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(0) // Upright pixels baked directly by GlVideoCompositor
        }

        // Configure video encoder (HEVC preferred, fallback to H.264/AVC)
        val vCodec = createVideoEncoder(width, height, config)
        videoCodec = vCodec
        inputSurface = vCodec.createInputSurface()
        vCodec.start()

        // Configure continuous 48 kHz stereo audio encoder (optional)
        if (recordAudio) {
            val audioOk = setupAudio(config.useUnprocessedAudio)
            if (!audioOk) {
                onStatus("Audio unavailable — recording video only")
                audioEnabled = false
            }
        }

        startTimestampNs = SystemClock.elapsedRealtimeNanos()
        recording.set(true)

        videoDrainThread = Thread({ drainVideoLoop() }, "CamWizVEnc").apply { start() }
        if (audioEnabled) {
            audioThread = Thread({ audioLoop() }, "CamWizAudio").apply { start() }
        }

        uri
    }.onFailure { err ->
        onStatus("Recorder start failed: ${err.message}")
        cleanupOnFailure()
    }

    fun stop(): Uri? {
        if (!recording.getAndSet(false)) return null
        val uri = outputUri

        // Signal end of video input stream
        runCatching { videoCodec?.signalEndOfInputStream() }

        // Wait cleanly for both drain loops
        runCatching { videoDrainThread?.join(3500L) }
        runCatching { audioThread?.join(3500L) }
        videoDrainThread = null
        audioThread = null

        val wroteFrames: Boolean
        synchronized(muxerLock) {
            wroteFrames = muxerStarted && videoFramesWritten > 0L
            runCatching {
                if (muxerStarted) muxer?.stop()
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { outputPfd?.close() }
        outputPfd = null

        return if (uri != null) {
            if (wroteFrames) {
                MediaSaver.finalizeVideoEntry(context, uri)
                uri
            } else {
                MediaSaver.deletePendingEntry(context, uri)
                null
            }
        } else null
    }

    private fun createVideoEncoder(width: Int, height: Int, config: RecordingConfig): MediaCodec {
        val candidates = if (config.codec == VideoCodec.HEVC) {
            listOf(VideoCodec.HEVC, VideoCodec.AVC)
        } else {
            listOf(VideoCodec.AVC, VideoCodec.HEVC)
        }
        var lastError: Throwable? = null
        for (codecChoice in candidates) {
            try {
                val fmt = MediaFormat.createVideoFormat(codecChoice.mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateMbps * 1_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    // Explicit BT.709 color tagging prevents washed-out/foggy video playback
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
                val codec = MediaCodec.createEncoderByType(codecChoice.mime)
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("No video encoder available")
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio(preferUnprocessed: Boolean): Boolean {
        val sampleRate = 48_000
        val channelCfg = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, encoding)
        if (minBuf <= 0) return false
        val bufSize = maxOf(minBuf * 3, 8192)

        val sources = buildList {
            if (preferUnprocessed) add(MediaRecorder.AudioSource.UNPROCESSED)
            add(MediaRecorder.AudioSource.CAMCORDER)
            add(MediaRecorder.AudioSource.MIC)
        }
        var record: AudioRecord? = null
        for (src in sources) {
            try {
                val r = AudioRecord(src, sampleRate, channelCfg, encoding, bufSize)
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    record = r
                    break
                } else {
                    r.release()
                }
            } catch (_: Throwable) {
            }
        }
        if (record == null) return false

        return try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufSize)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            record.startRecording()
            audioRecord = record
            audioCodec = codec
            true
        } catch (_: Throwable) {
            runCatching { record.release() }
            false
        }
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var tryAgainAfterStop = 0
        while (true) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 15_000L)
            } catch (_: Throwable) {
                break
            }
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!recording.get()) {
                        if (++tryAgainAfterStop > 120) break
                        continue
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer ?: return
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = m.addTrack(codec.outputFormat)
                            tryStartMuxerLocked()
                        }
                    }
                }
                idx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(idx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                runCatching {
                                    muxer?.writeSampleData(videoTrackIndex, outBuf, info)
                                    videoFramesWritten++
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcmBuf = ByteBuffer.allocateDirect(4096)
        val info = MediaCodec.BufferInfo()
        var eosSent = false

        while (true) {
            if (!eosSent) {
                val readBytes = if (recording.get()) {
                    pcmBuf.clear()
                    rec.read(pcmBuf, pcmBuf.capacity())
                } else {
                    0
                }

                val inIdx = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Throwable) {
                    -1
                }
                if (inIdx >= 0) {
                    if (!recording.get()) {
                        val ptsUs = ((SystemClock.elapsedRealtimeNanos() - startTimestampNs) / 1000L).coerceAtLeast(lastAudioPtsUs + 1L)
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    } else if (readBytes > 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            pcmBuf.position(0)
                            pcmBuf.limit(readBytes)
                            inBuf.put(pcmBuf)
                            val ptsUs = ((SystemClock.elapsedRealtimeNanos() - startTimestampNs) / 1000L).coerceAtLeast(lastAudioPtsUs + 1L)
                            lastAudioPtsUs = ptsUs
                            codec.queueInputBuffer(inIdx, 0, readBytes, ptsUs, 0)
                        }
                    }
                }
            }

            // Drain encoded AAC packets
            while (true) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(info, 0L)
                } catch (_: Throwable) {
                    -1
                }
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        val m = muxer
                        if (m != null && audioTrackIndex < 0) {
                            audioTrackIndex = m.addTrack(codec.outputFormat)
                            tryStartMuxerLocked()
                        }
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                runCatching { muxer?.writeSampleData(audioTrackIndex, outBuf, info) }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                } else {
                    break
                }
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val m = muxer ?: return
        if (muxerStarted) return
        val ready = videoTrackIndex >= 0 && (!audioEnabled || audioTrackIndex >= 0)
        if (ready) {
            runCatching {
                m.start()
                muxerStarted = true
            }
        }
    }

    private fun cleanupOnFailure() {
        recording.set(false)
        runCatching { audioRecord?.release() }; audioRecord = null
        runCatching { audioCodec?.release() }; audioCodec = null
        runCatching { videoCodec?.release() }; videoCodec = null
        runCatching { inputSurface?.release() }; inputSurface = null
        synchronized(muxerLock) {
            runCatching { muxer?.release() }; muxer = null
        }
        runCatching { outputPfd?.close() }; outputPfd = null
        outputUri?.let { MediaSaver.deletePendingEntry(context, it) }
        outputUri = null
    }
}
