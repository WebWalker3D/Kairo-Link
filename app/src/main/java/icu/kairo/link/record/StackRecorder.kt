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
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import icu.kairo.link.core.rover.StackLayout
import icu.kairo.link.core.rover.recordingName
import java.time.ZoneId

/**
 * Records the compositor's stacked frames (H.264) and, when allowed, the phone's mic (AAC)
 * into one MP4 in the Gallery album "Kairo Rover". [stop] is idempotent and never blocks
 * on the encoders: finishing the file happens on a background thread.
 */
class StackRecorder(context: Context, private val compositor: GlCompositor, private val withAudio: Boolean) {
    private val resolver = context.applicationContext.contentResolver
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()

    var onFinished: ((saved: Boolean, message: String) -> Unit)? = null

    @Volatile var recording = false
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
    @Volatile private var stopping = false
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    /** Starts a recording; false (with [onFinished] called) if anything could not be set up. */
    @SuppressLint("MissingPermission") // withAudio is true only once RECORD_AUDIO is granted
    fun start(): Boolean {
        if (recording || stopping) return false
        return runCatching {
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

            if (withAudio) {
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
            }

            check(compositor.attachEncoder(input)) { "Could not connect the camera to the encoder" }
            recording = true
            videoThread = Thread({ drainVideo(v) }, "rec-video").apply { start() }
            if (withAudio) audioThread = Thread({ pumpAudio(mic!!, audio!!) }, "rec-audio").apply { start() }
            true
        }.getOrElse {
            Log.e(TAG, "start failed", it)
            failure = it.message ?: "Recording failed to start"
            recording = true // let stop() run its normal cleanup path
            stop()
            false
        }
    }

    /** Ends the recording. Safe to call repeatedly and from onPause. */
    fun stop() {
        synchronized(lock) {
            if (!recording || stopping) return
            stopping = true
        }
        compositor.detachEncoder() // no frame reaches the encoder after this returns
        runCatching { video?.signalEndOfInputStream() }
        Thread({ finish() }, "rec-finish").start()
    }

    private fun finish() {
        runCatching { audioThread?.join(3_000) }
        runCatching { videoThread?.join(3_000) }
        runCatching { mic?.stop() }; runCatching { mic?.release() }
        runCatching { audio?.stop() }; runCatching { audio?.release() }
        runCatching { video?.stop() }; runCatching { video?.release() }
        val saved = synchronized(lock) {
            val ok = muxing && wroteVideo && failure == null
            if (muxing) runCatching { muxer?.stop() }.onFailure { failure = failure ?: "Could not finish the video" }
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
            saved -> "Saved to Gallery › Kairo Rover"
            failure != null -> "Recording failed: $failure"
            else -> "Recording too short — nothing saved"
        }
        synchronized(lock) { recording = false; stopping = false }
        main.post { onFinished?.invoke(saved, message) }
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
        }.onFailure { synchronized(lock) { failure = failure ?: "video encoder: ${it.message}" } }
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
        }.onFailure { synchronized(lock) { failure = failure ?: "audio encoder: ${it.message}" } }
    }

    /** Call holding [lock]: the muxer starts once every track it will carry is known. */
    private fun maybeStartMuxer() {
        if (muxing || videoTrack < 0 || (withAudio && audioTrack < 0)) return
        muxer!!.start()
        muxing = true
    }

    private companion object {
        const val TAG = "StackRecorder"
        const val SAMPLE_RATE = 48_000
    }
}
