package com.rs.dexgravador.recording

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import com.rs.dexgravador.model.AudioSourceOption
import com.rs.dexgravador.model.VideoConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-pipeline screen recorder optimized for Samsung DeX:
 * - NONE / MIC: Hardware-accelerated MediaRecorder (rock-solid, low overhead)
 * - INTERNAL / BOTH: MediaCodec (H.264 surface) + AudioPlaybackCapture + optional Mic mixing + MediaMuxer
 */
class ScreenRecorder(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onRecordingSaved(uri: Uri)
        fun onRecordingError(message: String)
        fun onProjectionStoppedExternally()
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    // MediaRecorder pipeline (NONE / MIC)
    private var mediaRecorder: MediaRecorder? = null
    private var usingMuxerPipeline = false

    // MediaCodec + MediaMuxer pipeline (INTERNAL / BOTH)
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var mediaMuxer: MediaMuxer? = null
    private var internalAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null
    private var muxerThread: Thread? = null
    private var audioThread: Thread? = null
    private val muxerLock = Object()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private val isRecording = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private var pauseStartUs = 0L
    private var totalPausedUs = 0L
    private var lastVideoPtsUs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            if (isRecording.get()) {
                val savedUri = stop()
                if (savedUri != null) {
                    mainHandler.post { listener.onRecordingSaved(savedUri) }
                }
            }
            mainHandler.post { listener.onProjectionStoppedExternally() }
        }
    }

    fun start(projection: MediaProjection, config: VideoConfig, hasMicPermission: Boolean): Boolean {
        if (isRecording.get()) return false

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val effectiveAudio = when (config.audioSource) {
            AudioSourceOption.MIC -> if (hasMicPermission) AudioSourceOption.MIC else AudioSourceOption.NONE
            AudioSourceOption.BOTH -> if (hasMicPermission) AudioSourceOption.BOTH else AudioSourceOption.INTERNAL
            else -> config.audioSource
        }

        return try {
            val handle = MediaStoreRepository.createVideoOutput(context)
            outputUri = handle.uri
            outputPfd = context.contentResolver.openFileDescriptor(handle.uri, "rw")
                ?: throw IllegalStateException("Falha ao abrir descritor de arquivo para gravação.")

            totalPausedUs = 0L
            pauseStartUs = 0L
            lastVideoPtsUs = 0L
            isPaused.set(false)

            val wantInternalAudio = effectiveAudio == AudioSourceOption.INTERNAL ||
                effectiveAudio == AudioSourceOption.BOTH

            if (wantInternalAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    startMuxerPipeline(projection, config.copy(audioSource = effectiveAudio), hasMicPermission)
                    usingMuxerPipeline = true
                } catch (e: Throwable) {
                    Log.w(TAG, "Internal audio pipeline unavailable, falling back to MediaRecorder", e)
                    cleanupMuxerResources()
                    // Re-create clean output PFD for fallback
                    safeClosePfd()
                    outputPfd = context.contentResolver.openFileDescriptor(handle.uri, "rw")
                        ?: throw IllegalStateException("Falha ao reabrir arquivo de saída.")
                    val fallbackAudio = if (hasMicPermission && effectiveAudio == AudioSourceOption.BOTH) {
                        AudioSourceOption.MIC
                    } else {
                        AudioSourceOption.NONE
                    }
                    startMediaRecorderPipeline(projection, config.copy(audioSource = fallbackAudio))
                    usingMuxerPipeline = false
                    mainHandler.post {
                        listener.onRecordingError(
                            "Áudio interno indisponível neste dispositivo. Gravando com ${fallbackAudio.labelPt}."
                        )
                    }
                }
            } else {
                startMediaRecorderPipeline(projection, config.copy(audioSource = effectiveAudio))
                usingMuxerPipeline = false
            }

            isRecording.set(true)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start recording", e)
            abortAndCleanup()
            mainHandler.post {
                listener.onRecordingError(e.message ?: "Erro ao iniciar a gravação.")
            }
            false
        }
    }

    fun pause() {
        if (!isRecording.get() || isPaused.get()) return
        isPaused.set(true)
        pauseStartUs = System.nanoTime() / 1000L
        if (!usingMuxerPipeline) {
            try {
                mediaRecorder?.pause()
            } catch (e: Throwable) {
                Log.w(TAG, "Pause failed", e)
            }
        }
    }

    fun resume() {
        if (!isRecording.get() || !isPaused.get()) return
        val nowUs = System.nanoTime() / 1000L
        totalPausedUs += (nowUs - pauseStartUs).coerceAtLeast(0L)
        isPaused.set(false)
        if (!usingMuxerPipeline) {
            try {
                mediaRecorder?.resume()
            } catch (e: Throwable) {
                Log.w(TAG, "Resume failed", e)
            }
        }
    }

    fun stop(): Uri? {
        if (!isRecording.getAndSet(false)) return null
        isPaused.set(false)
        val savedUri = outputUri
        var validOutput = false

        try {
            if (usingMuxerPipeline) {
                stopMuxerPipeline()
                validOutput = true
            } else {
                stopMediaRecorderPipeline()
                validOutput = true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error stopping recording", e)
            mainHandler.post {
                listener.onRecordingError("Erro ao finalizar o vídeo: ${e.message}")
            }
        } finally {
            releaseVirtualDisplayAndProjection()
            safeClosePfd()
            if (savedUri != null) {
                if (validOutput) {
                    MediaStoreRepository.finalizeVideoOutput(context, savedUri)
                } else {
                    MediaStoreRepository.deleteVideoOutput(context, savedUri)
                }
            }
            outputUri = null
        }

        return if (validOutput) savedUri else null
    }

    private fun startMediaRecorderPipeline(projection: MediaProjection, config: VideoConfig) {
        val pfd = outputPfd ?: throw IllegalStateException("FileDescriptor ausente.")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        recorder.apply {
            if (config.audioSource == AudioSourceOption.MIC) {
                setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (config.audioSource == AudioSourceOption.MIC) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(AUDIO_SAMPLE_RATE)
                setAudioChannels(2)
                setAudioEncodingBitRate(AUDIO_BITRATE)
            }
            setVideoSize(config.width, config.height)
            setVideoFrameRate(config.fps)
            setVideoEncodingBitRate(config.bitrateBps)
            setOutputFile(pfd.fileDescriptor)
            prepare()
        }

        val surface = recorder.surface
        virtualDisplay = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            config.width,
            config.height,
            config.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        recorder.start()
        mediaRecorder = recorder
    }

    private fun stopMediaRecorderPipeline() {
        val recorder = mediaRecorder
        mediaRecorder = null
        if (recorder != null) {
            try {
                recorder.stop()
            } finally {
                recorder.reset()
                recorder.release()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMuxerPipeline(
        projection: MediaProjection,
        config: VideoConfig,
        hasMicPermission: Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw UnsupportedOperationException("Áudio interno requer Android 10 ou superior.")
        }
        val pfd = outputPfd ?: throw IllegalStateException("FileDescriptor ausente.")

        // 1. Setup Video MediaCodec (H.264 surface input)
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            config.width,
            config.height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val vEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = vEncoder.createInputSurface()
        vEncoder.start()
        videoEncoder = vEncoder
        inputSurface = surface

        // 2. Setup Audio MediaCodec (AAC)
        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            AUDIO_SAMPLE_RATE,
            2
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aEncoder.start()
        audioEncoder = aEncoder

        // 3. Setup AudioPlaybackCapture for internal audio
        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val stereoFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBufStereo = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val internalRecord = AudioRecord.Builder()
            .setAudioFormat(stereoFormat)
            .setBufferSizeInBytes(minBufStereo * 2)
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()

        if (internalRecord.state != AudioRecord.STATE_INITIALIZED) {
            internalRecord.release()
            throw IllegalStateException("Falha ao inicializar AudioPlaybackCapture.")
        }
        internalAudioRecord = internalRecord

        // 4. Optional Mic AudioRecord (mixed in stereo)
        val wantMic = config.audioSource == AudioSourceOption.BOTH && hasMicPermission
        if (wantMic) {
            val minBufMic = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(2048)

            val micRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AUDIO_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBufMic * 2)
                .build()

            if (micRecord.state == AudioRecord.STATE_INITIALIZED) {
                micAudioRecord = micRecord
            } else {
                micRecord.release()
            }
        }

        // 5. Setup MediaMuxer
        val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mediaMuxer = muxer
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false

        // 6. Attach VirtualDisplay to encoder Surface
        virtualDisplay = projection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            config.width,
            config.height,
            config.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        internalRecord.startRecording()
        micAudioRecord?.startRecording()

        // 7. Start drain threads
        muxerThread = Thread({ drainVideoAndMux() }, "RsDexVideoMuxer").apply { start() }
        audioThread = Thread({ captureAndEncodeAudio(minBufStereo) }, "RsDexAudioEncoder").apply { start() }
    }

    private fun drainVideoAndMux() {
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val startNano = System.nanoTime()

        while (true) {
            val outputIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (_: Throwable) {
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRecording.get()) break
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex == -1) {
                            videoTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                outputIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outputIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        !isPaused.get()
                    ) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                val adjPts = ((System.nanoTime() - startNano) / 1000L - totalPausedUs)
                                    .coerceAtLeast(lastVideoPtsUs + 1L)
                                lastVideoPtsUs = adjPts
                                bufferInfo.presentationTimeUs = adjPts
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                try {
                                    mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                } catch (e: Throwable) {
                                    Log.w(TAG, "Video writeSampleData failed", e)
                                }
                            }
                        }
                    }
                    try {
                        encoder.releaseOutputBuffer(outputIndex, false)
                    } catch (_: Throwable) {
                        break
                    }
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun captureAndEncodeAudio(chunkSize: Int) {
        val encoder = audioEncoder ?: return
        val internal = internalAudioRecord ?: return
        val mic = micAudioRecord
        val internalBuf = ByteArray(chunkSize)
        val micMonoBuf = ByteArray(chunkSize / 2)
        val bufferInfo = MediaCodec.BufferInfo()
        val startNano = System.nanoTime()
        var lastAudioPtsUs = 0L

        while (isRecording.get()) {
            val readInternal = internal.read(internalBuf, 0, internalBuf.size)
            val readMic = mic?.read(micMonoBuf, 0, micMonoBuf.size) ?: 0

            if (isPaused.get()) {
                continue
            }

            if (readInternal > 0 || readMic > 0) {
                val pcmToEncode = if (mic != null && readMic > 0) {
                    val micStereo = PcmMixer.monoToStereo(micMonoBuf, readMic)
                    PcmMixer.mix16BitPcm(
                        internalPcm = internalBuf,
                        internalBytesRead = readInternal.coerceAtLeast(0),
                        micPcm = micStereo,
                        micBytesRead = micStereo.size
                    )
                } else {
                    internalBuf.copyOf(readInternal.coerceAtLeast(0))
                }

                if (pcmToEncode.isNotEmpty()) {
                    val inputIndex = try {
                        encoder.dequeueInputBuffer(10_000L)
                    } catch (_: Throwable) {
                        break
                    }
                    if (inputIndex >= 0) {
                        val inBuf: ByteBuffer? = encoder.getInputBuffer(inputIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toCopy = minOf(inBuf.remaining(), pcmToEncode.size)
                            inBuf.put(pcmToEncode, 0, toCopy)
                            val ptsUs = ((System.nanoTime() - startNano) / 1000L - totalPausedUs)
                                .coerceAtLeast(0L)
                            encoder.queueInputBuffer(inputIndex, 0, toCopy, ptsUs, 0)
                        }
                    }
                }
            }

            // Drain encoded AAC output
            while (true) {
                val outIndex = try {
                    encoder.dequeueOutputBuffer(bufferInfo, 0L)
                } catch (_: Throwable) {
                    break
                }
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (audioTrackIndex == -1) {
                                audioTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    val pts = bufferInfo.presentationTimeUs.coerceAtLeast(lastAudioPtsUs + 1L)
                                    lastAudioPtsUs = pts
                                    bufferInfo.presentationTimeUs = pts
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    try {
                                        mediaMuxer?.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                                    } catch (e: Throwable) {
                                        Log.w(TAG, "Audio writeSampleData failed", e)
                                    }
                                }
                            }
                        }
                        try {
                            encoder.releaseOutputBuffer(outIndex, false)
                        } catch (_: Throwable) {
                            break
                        }
                    }
                    else -> break
                }
            }
        }

        // Send EOS to audio encoder
        try {
            val idx = encoder.dequeueInputBuffer(10_000L)
            if (idx >= 0) {
                encoder.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (_: Throwable) {
        }
    }

    private fun maybeStartMuxerLocked() {
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            mediaMuxer?.start()
            muxerStarted = true
        }
    }

    private fun stopMuxerPipeline() {
        try {
            videoEncoder?.signalEndOfInputStream()
        } catch (_: Throwable) {
        }

        audioThread?.join(2500L)
        muxerThread?.join(2500L)
        cleanupMuxerResources()
    }

    private fun cleanupMuxerResources() {
        try {
            internalAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            internalAudioRecord?.release()
        } catch (_: Throwable) {
        }
        internalAudioRecord = null

        try {
            micAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            micAudioRecord?.release()
        } catch (_: Throwable) {
        }
        micAudioRecord = null

        try {
            videoEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Throwable) {
        }
        videoEncoder = null

        try {
            audioEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioEncoder?.release()
        } catch (_: Throwable) {
        }
        audioEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    mediaMuxer?.stop()
                } catch (_: Throwable) {
                }
            }
            try {
                mediaMuxer?.release()
            } catch (_: Throwable) {
            }
            mediaMuxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }
        audioThread = null
        muxerThread = null
    }

    private fun releaseVirtualDisplayAndProjection() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null
    }

    private fun safeClosePfd() {
        try {
            outputPfd?.close()
        } catch (_: Throwable) {
        }
        outputPfd = null
    }

    private fun abortAndCleanup() {
        isRecording.set(false)
        isPaused.set(false)
        cleanupMuxerResources()
        stopMediaRecorderPipelineSafe()
        releaseVirtualDisplayAndProjection()
        safeClosePfd()
        outputUri?.let { MediaStoreRepository.deleteVideoOutput(context, it) }
        outputUri = null
    }

    private fun stopMediaRecorderPipelineSafe() {
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Throwable) {
        }
        mediaRecorder = null
    }

    companion object {
        private const val TAG = "RsDexScreenRecorder"
        private const val VIRTUAL_DISPLAY_NAME = "RsDexGravadorCapture"
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_BITRATE = 128_000
    }
}
