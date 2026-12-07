package icu.kairo.link.record

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import icu.kairo.link.core.rover.RectF
import icu.kairo.link.core.rover.RoverFeedClock
import icu.kairo.link.core.rover.StackLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns one GL thread and EGL context. Every camera frame is drawn to the on-screen
 * viewfinder and, while an encoder is attached, as the stacked 1080×1920 video frame:
 * phone camera on the top half, the newest rover frame (or "rover view unavailable")
 * on the bottom half.
 */
class GlCompositor {
    private val thread = HandlerThread("compositor").apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var viewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var viewW = 1
    private var viewH = 1
    private var cameraW = 1080
    private var cameraH = 1920

    private var cameraTex = 0
    private var roverTex = 0
    private var unavailableTex = 0
    private var roverW = 0
    private var roverH = 0
    private var oesProgram = 0
    private var texProgram = 0
    private var cameraST: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    private val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    private val pendingRover = AtomicReference<Bitmap?>(null)
    private val feed = RoverFeedClock()
    @Volatile private var released = false
    private val pendingSnapshot = AtomicReference<((ByteArray?) -> Unit)?>(null)

    /** Sets up EGL on the GL thread, then hands the camera's SurfaceTexture to [onCameraTexture] on the main thread. */
    fun start(viewfinder: Surface, onCameraTexture: (SurfaceTexture) -> Unit) = gl.post {
        if (released) return@post
        runCatching {
            setupEgl(viewfinder)
            oesProgram = program(FRAG_OES)
            texProgram = program(FRAG_2D)
            cameraTex = newTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            roverTex = newTexture(GLES20.GL_TEXTURE_2D)
            unavailableTex = newTexture(GLES20.GL_TEXTURE_2D)
            uploadBitmap(unavailableTex, unavailableBitmap())
            val st = SurfaceTexture(cameraTex)
            st.setOnFrameAvailableListener({ drawFrame() }, gl)
            cameraST = st
            main.post { if (!released) onCameraTexture(st) }
        }.onFailure { Log.e(TAG, "GL setup failed", it) }
    }

    fun setViewfinderSize(w: Int, h: Int) = gl.post { viewW = maxOf(1, w); viewH = maxOf(1, h) }

    /** Upright size of the camera frames (see [CameraFeed.sensorSize]). */
    fun setCameraSize(w: Int, h: Int) = gl.post { cameraW = w; cameraH = h }

    /** Called from the MJPEG thread with each decoded rover frame. Only the newest is kept. */
    fun pushRoverFrame(bitmap: Bitmap) {
        pendingRover.set(bitmap)
        feed.frameArrived(SystemClock.elapsedRealtime())
    }

    /** Starts drawing stacked frames into the encoder's input surface. Blocks until attached. */
    fun attachEncoder(surface: Surface): Boolean = onGl {
        if (context == EGL14.EGL_NO_CONTEXT) return@onGl false
        encSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        encSurface != EGL14.EGL_NO_SURFACE
    } ?: false

    /** Stops drawing to the encoder. Blocks until no further frame can reach it. */
    fun detachEncoder() {
        onGl {
            if (encSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, viewSurface, viewSurface, context)
                EGL14.eglDestroySurface(display, encSurface)
                encSurface = EGL14.EGL_NO_SURFACE
            }
        }
    }

    fun release() {
        released = true
        pendingSnapshot.getAndSet(null)?.invoke(null)
        gl.post {
            cameraST?.release(); cameraST = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encSurface)
                if (viewSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, viewSurface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            encSurface = EGL14.EGL_NO_SURFACE; viewSurface = EGL14.EGL_NO_SURFACE
            context = EGL14.EGL_NO_CONTEXT; display = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
        }
    }

    /**
     * One JPEG of the viewfinder as Blaine sees it (for Kairo's "look" through the phone),
     * taken at the next camera frame; null if the compositor is gone. [cb] runs off the GL thread.
     */
    fun captureCamera(cb: (ByteArray?) -> Unit) {
        if (released) return cb(null)
        pendingSnapshot.getAndSet(cb)?.invoke(null)
    }

    private fun snapshot(w: Int, h: Int, cb: (ByteArray?) -> Unit) {
        val pixels = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        Thread {
            val jpeg = runCatching {
                val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels.rewind()) }
                val flip = android.graphics.Matrix().apply { preScale(1f, -1f) } // GL rows run bottom-up
                val upright = Bitmap.createBitmap(raw, 0, 0, w, h, flip, false)
                java.io.ByteArrayOutputStream().use { out ->
                    upright.compress(Bitmap.CompressFormat.JPEG, 85, out); out.toByteArray()
                }
            }.getOrNull()
            cb(jpeg)
        }.apply { isDaemon = true; start() }
    }

    private fun <T> onGl(block: () -> T): T? {
        if (Looper.myLooper() == thread.looper) return block()
        var result: T? = null
        val done = CountDownLatch(1)
        if (!gl.post { try { result = block() } finally { done.countDown() } }) return null
        done.await(2, TimeUnit.SECONDS)
        return result
    }

    private fun drawFrame() {
        val st = cameraST ?: return
        if (released || context == EGL14.EGL_NO_CONTEXT) return
        runCatching {
            EGL14.eglMakeCurrent(display, viewSurface, viewSurface, context)
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            pendingRover.getAndSet(null)?.let { bmp ->
                uploadBitmap(roverTex, bmp)
                roverW = bmp.width; roverH = bmp.height
            }

            GLES20.glViewport(0, 0, viewW, viewH)
            clear()
            drawCamera(StackLayout.cropToFill(cameraW, cameraH, viewW, viewH))
            pendingSnapshot.getAndSet(null)?.let { snapshot(viewW, viewH, it) }
            EGL14.eglSwapBuffers(display, viewSurface)

            if (encSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, encSurface, encSurface, context)
                val w = StackLayout.WIDTH
                val h = StackLayout.HEIGHT
                GLES20.glViewport(0, 0, w, h)
                clear()
                GLES20.glViewport(0, h / 2, w, h / 2) // GL origin is bottom-left: this is the top half
                drawCamera(StackLayout.cameraCrop(cameraW, cameraH))
                if (roverW == 0 || feed.isStale(SystemClock.elapsedRealtime())) {
                    GLES20.glViewport(0, 0, w, h / 2)
                    drawBitmapTexture(unavailableTex)
                } else {
                    val r = StackLayout.roverFit(roverW, roverH)
                    GLES20.glViewport(r.left.toInt(), (h - r.bottom).toInt(), (r.right - r.left).toInt(), (r.bottom - r.top).toInt())
                    drawBitmapTexture(roverTex)
                }
                EGLExt.eglPresentationTimeANDROID(display, encSurface, System.nanoTime())
                EGL14.eglSwapBuffers(display, encSurface)
                EGL14.eglMakeCurrent(display, viewSurface, viewSurface, context)
            }
        }.onFailure { Log.w(TAG, "frame dropped", it) }
    }

    private fun clear() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    /** Camera texture coordinates go through the SurfaceTexture matrix; crop is in upright, top-down terms. */
    private fun drawCamera(crop: RectF) {
        // GL texture space is bottom-up: the crop's top edge is v = 1 - top.
        quad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTex, stMatrix,
            crop.left, 1 - crop.bottom, crop.right, 1 - crop.top)
    }

    /** Bitmaps upload with row 0 at v = 0, so the quad's top uses v = 0. */
    private fun drawBitmapTexture(tex: Int) = quad(texProgram, GLES20.GL_TEXTURE_2D, tex, identity, 0f, 1f, 1f, 0f)

    private fun quad(prog: Int, target: Int, tex: Int, texMatrix: FloatArray, u0: Float, vBottom: Float, u1: Float, vTop: Float) {
        GLES20.glUseProgram(prog)
        val data = floatArrayOf(
            -1f, -1f, u0, vBottom,
            1f, -1f, u1, vBottom,
            -1f, 1f, u0, vTop,
            1f, 1f, u1, vTop,
        )
        val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(data)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aUv = GLES20.glGetAttribLocation(prog, "aUv")
        buf.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aPos)
        buf.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTex"), 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "sTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun setupEgl(viewfinder: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "eglChooseConfig" }
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        viewSurface = EGL14.eglCreateWindowSurface(display, config, viewfinder, intArrayOf(EGL14.EGL_NONE), 0)
        check(viewSurface != EGL14.EGL_NO_SURFACE) { "viewfinder surface" }
        EGL14.eglMakeCurrent(display, viewSurface, viewSurface, context)
    }

    private fun newTexture(target: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(target, t[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun uploadBitmap(tex: Int, bmp: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
    }

    private fun unavailableBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(StackLayout.WIDTH, StackLayout.HEIGHT / 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(150, 160, 180); textSize = 48f; textAlign = Paint.Align.CENTER }
        c.drawText("rover view unavailable", bmp.width / 2f, bmp.height / 2f, p)
        return bmp
    }

    private fun program(frag: String): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
            val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(it) }
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, VERT))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, frag))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private companion object {
        const val TAG = "GlCompositor"
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val VERT = """
            attribute vec4 aPos;
            attribute vec4 aUv;
            uniform mat4 uTex;
            varying vec2 vUv;
            void main() { gl_Position = aPos; vUv = (uTex * vec4(aUv.xy, 0.0, 1.0)).xy; }
        """
        const val FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """
        const val FRAG_2D = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vUv); }
        """
    }
}
