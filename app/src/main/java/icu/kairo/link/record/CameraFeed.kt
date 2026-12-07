package icu.kairo.link.record

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * The S22+'s back camera, streaming into a SurfaceTexture owned by [GlCompositor].
 * Camera2 sets the SurfaceTexture transform so frames come out upright for a portrait
 * phone; [sensorSize] is that upright size.
 */
@SuppressLint("MissingPermission") // RoverActivity opens this only after CAMERA is granted
class CameraFeed(context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val cameraId: String? = manager.cameraIdList.firstOrNull {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }
    private val bufferSize: Size
    private val fps30: Range<Int>?
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    @Volatile private var closed = false
    @Volatile private var opening = false // an open in flight keeps the thread alive so it can be closed

    /** Upright (portrait) size of the frames the compositor receives. */
    val sensorSize: Size

    init {
        val chars = cameraId?.let { manager.getCameraCharacteristics(it) }
        val sizes = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        // Closest 16:9 size to 1920×1080 (the video's top half is centre-cropped from it).
        bufferSize = sizes.filter { it.width * 9 == it.height * 16 }
            .minByOrNull { abs(it.width - 1920) + abs(it.height - 1080) }
            ?: sizes.maxByOrNull { it.width * it.height } ?: Size(1920, 1080)
        val orientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        sensorSize = if (orientation % 180 == 90) Size(bufferSize.height, bufferSize.width) else bufferSize
        fps30 = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.firstOrNull { it.lower == 30 && it.upper == 30 }
    }

    val available: Boolean get() = cameraId != null

    fun open(target: SurfaceTexture, onError: (String) -> Unit) {
        val id = cameraId ?: return onError("No back camera")
        target.setDefaultBufferSize(bufferSize.width, bufferSize.height)
        val out = Surface(target).also { surface = it }
        opening = true
        runCatching {
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    opening = false
                    if (closed) { cam.close(); thread.quitSafely(); return } // left the screen while opening
                    device = cam
                    startSession(cam, out, onError)
                }
                override fun onDisconnected(cam: CameraDevice) {
                    opening = false
                    cam.close(); device = null
                    if (closed) thread.quitSafely()
                }
                override fun onError(cam: CameraDevice, error: Int) {
                    opening = false
                    cam.close(); device = null
                    if (closed) thread.quitSafely() else onError("Camera error $error")
                }
            })
        }.onFailure { opening = false; onError("Camera unavailable: ${it.message}") }
    }

    private fun startSession(cam: CameraDevice, out: Surface, onError: (String) -> Unit) {
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(out)), executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) return s.close()
                    session = s
                    runCatching {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(out)
                            fps30?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        }
                        s.setRepeatingRequest(req.build(), null, handler)
                    }.onFailure { onError("Camera preview failed: ${it.message}") }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = onError("Camera preview failed")
            })
        runCatching { cam.createCaptureSession(config) }.onFailure { onError("Camera preview failed: ${it.message}") }
    }

    fun close() {
        closed = true
        handler.post {
            session?.close(); session = null
            device?.close(); device = null
            surface?.release(); surface = null
            if (!opening) thread.quitSafely() // else onOpened/onError closes the camera, then quits

        }
    }
}
