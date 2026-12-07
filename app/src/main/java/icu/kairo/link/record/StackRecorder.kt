package icu.kairo.link.record

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import icu.kairo.link.core.rover.MuxerGate
import icu.kairo.link.core.rover.StackLayout
import icu.kairo.link.core.rover.recordingName
import java.time.ZoneId

/**
 * Records the compositor's stacked frames (H.264) and, when allowed, the phone's mic (AAC)
 * into one MP4 in the Gallery album "Kairo Rover".
 *
 * [start] and [stop] return at once and are safe on the main thread, which is the rover's
 * drive path: codec/MediaStore setup and teardown run on the recorder's own thread.
 * A video failure ends the take with a message; a microphone failure keeps recording
 * without sound.
 */
class StackRecorder(context: Context, private val compositor: GlCompositor, private val withAudio: Boolean) {
    private val resolver = context.applicationContext.contentResolver
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val worker = HandlerThread("recorder").apply { start() }
    private val work = Handler(worker.looper)

    /** Main thread, once the first frame can be recorded. */
    var onStarted: (() -> Unit)? = null
    /** Main thread, exactly once per [start]. */
    var onFinished: ((saved: Boolean, message: String) -> Unit)? = null

    /** True from [start] until the file is finished (or abandoned). */
    @Volatile var active = false
        private set
    @Volatile var started = false
        private set

    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var video: MediaCodec? = null
    private var audio: MediaCodec? = null
    private var mic: AudioRecord? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxing = false
    private var baseUs = -1L
    private var wroteVideo = false
    private var lastAudioUs = -1L
    private var failure: String? = null
    @Volatile private var audioFailed = false
    @Volatile private var stopping = false
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    /** Begins a recording in the background; [onStarted] or [onFinished] reports the outcome. */
    fun start() {
        if (active) return
        active = true
        work.post { setUp() }
    }

    @SuppressLint("MissingPermission") // withAudio is true only once RECORD_AUDIO is granted
    private fun setUp() {
        if (stopping) return // stop() already queued finish() behind this
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, recordingName(System.currentTimeMillis(), ZoneId.systemDefault()))
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Kairo Rover")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: error("Gallery refused a new video")
            uri = u
            val fd = resolver.openFileDescriptor(u, "rw") ?: error("Cannot open the new video file")
            pfd = fd
            muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, StackLayout.WIDTH, StackLayout.HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val v = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            video = v
            v.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = v.createInputSurface()
            v.start()

            if (withAudio) runCatching {
                val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192) * 2)
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                mic = rec
                val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                val a = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                audio = a
                a.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                a.start()
                rec.startRecording()
                check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone busy" }
            }.onFailure {
                Log.w(TAG, "recording without sound", it)
                audioFailed = true
                runCatching { mic?.release() }; mic = null
                runCatching { audio?.release() }; audio = null
            }

            check(compositor.attachEncoder(input)) { "Could not connect the camera to the encoder" }
            videoThread = Thread({ drainVideo(v) }, "rec-video").apply { start() }
            val m = mic; val a = audio
            if (m != null && a != null) audioThread = Thread({ pumpAudio(m, a) }, "rec-audio").apply { start() }
            started = true
            main.post { if (!stopping) onStarted?.invoke() }
        }.onFailure {
            Log.e(TAG, "start failed", it)
            synchronized(lock) { failure = failure ?: (it.message ?: "Recording failed to start") }
            stop()
        }
    }

    /** Ends the recording and saves it. Returns at once; safe to call repeatedly and from onPause. */
    fun stop() {
        synchronized(lock) {
            if (!active || stopping) return
            stopping = true
        }
        work.post {
            compositor.detachEncoder() // no frame reaches the encoder after this returns
            runCatching { video?.signalEndOfInputStream() }
            finish()
        }
    }

    private fun finish() {
        runCatching { audioThread?.join(3_000) }
        runCatching { videoThread?.join(3_000) }
        runCatching { mic?.stop() }; runCatching { mic?.release() }
        runCatching { audio?.stop() }; runCatching { audio?.release() }
        runCatching { video?.stop() }; runCatching { video?.release() }
        val saved = synchronized(lock) {
            val ok = muxing && wroteVideo && failure == null
            // A muxer that started but never got a sample throws on stop(): just release it.
            if (muxing && wroteVideo) runCatching { muxer?.stop() }.onFailure { failure = failure ?: "Could not finish the video" }
            runCatching { muxer?.release() }
            ok && failure == null
        }
        runCatching { pfd?.close() }
        uri?.let { u ->
            runCatching {
                if (saved) resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                else resolver.delete(u, null, null) // never leave an empty or broken entry in the Gallery
            }
        }
        val message = when {
            saved && withAudio && audioFailed -> "Saved to Gallery › Kairo Rover (without sound: the microphone failed)"
            saved -> "Saved to Gallery › Kairo Rover"
            failure != null -> "Recording failed: $failure"
            else -> "Recording too short — nothing saved"
        }
        main.post {
            active = false
            onFinished?.invoke(saved, message)
        }
        worker.quitSafely()
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var keyRequested = false
        runCatching {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(lock) {
                        videoTrack = muxer!!.addTrack(codec.outputFormat)
                        maybeStartMuxer()
                    }
                    idx >= 0 -> {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) synchronized(lock) {
                            if (muxing) {
                                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                if (baseUs < 0 && !key && !keyRequested) {
                                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                                    keyRequested = true
                                }
                                if (baseUs >= 0 || key) {
                                    if (baseUs < 0) baseUs = info.presentationTimeUs
                                    val out = codec.getOutputBuffer(idx)!!
                                    info.presentationTimeUs -= baseUs
                                    muxer!!.writeSampleData(videoTrack, out, info)
                                    wroteVideo = true
                                }
                            }
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (eos) return
                    }
                }
                if (stopping && idx == MediaCodec.INFO_TRY_AGAIN_LATER && !recordingAlive()) return
            }
        }.onFailure {
            synchronized(lock) { failure = failure ?: "video encoder: ${it.message}" }
            stop() // end the take now rather than recording into a dead encoder
        }
    }

    /** After stop, the video drain waits for EOS; this guards against an encoder that never sends it. */
    private var stopSeenAt = 0L
    private fun recordingAlive(): Boolean {
        val now = System.nanoTime()
        if (stopSeenAt == 0L) stopSeenAt = now
        return now - stopSeenAt < 2_000_000_000L
    }

    private fun pumpAudio(rec: AudioRecord, codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var eosQueued = false
        runCatching {
            while (true) {
                if (!eosQueued) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        buf.clear()
                        val n = rec.read(buf, buf.capacity())
                        // Timestamp the end of the read, minus the samples it holds.
                        val ptsUs = System.nanoTime() / 1000 - (maxOf(n, 0) / 2) * 1_000_000L / SAMPLE_RATE
                        val end = stopping
                        codec.queueInputBuffer(inIdx, 0, maxOf(n, 0), ptsUs,
                            if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        eosQueued = end
                    }
                }
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) synchronized(lock) {
                    audioTrack = muxer!!.addTrack(codec.outputFormat)
                    maybeStartMuxer()
                } else if (idx >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) synchronized(lock) {
                        // Audio waits for the first video key frame, then shares its time base.
                        if (muxing && baseUs >= 0 && info.presentationTimeUs >= baseUs) {
                            val pts = info.presentationTimeUs - baseUs
                            if (pts > lastAudioUs) {
                                info.presentationTimeUs = pts
                                muxer!!.writeSampleData(audioTrack, codec.getOutputBuffer(idx)!!, info)
                                lastAudioUs = pts
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (eos) return
                }
            }
        }.onFailure {
            Log.w(TAG, "audio failed; continuing without sound", it)
            synchronized(lock) {
                audioFailed = true
                maybeStartMuxer() // if it was only waiting for audio, start with video alone
            }
        }
    }

    /** Call holding [lock]: the muxer starts once every track it will carry is known. */
    private fun maybeStartMuxer() {
        if (muxing || !MuxerGate.ready(videoTrack, audioTrack, withAudio, audioFailed)) return
        muxer!!.start()
        muxing = true
    }

    private companion object {
        const val TAG = "StackRecorder"
        const val SAMPLE_RATE = 48_000
    }
}
