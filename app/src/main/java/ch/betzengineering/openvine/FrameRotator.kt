package ch.betzengineering.openvine

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Passes camera frames on to the encoder, turned by 180 degrees if [turn] is set.
 *
 * A video track has a single orientation for its whole length, but front sensors are usually
 * mounted the other way round than rear sensors. Turning the pixels of those cameras allows
 * clips of all cameras to be stitched into one video.
 *
 * Frames of the other cameras have to take this way too. The encoder picks the color format
 * depending on what draws to its surface, and a video track can only have one of those as well.
 *
 * The camera draws to [inputSurface], the turned frames go to [output] with their original
 * timestamps. [output] can only have one producer: call [release] before giving it to a camera.
 */
class FrameRotator(
    private val output: Surface,
    private val width: Int,
    private val height: Int,
    private val turn: Boolean
) {
    private val thread = HandlerThread("FrameRotator").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null

    lateinit var inputSurface: Surface
        private set

    init {
        try {
            runOnThread { setUp() }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    /** Waits until [output] is free to be used by another producer */
    fun release() {
        try {
            runOnThread { tearDown() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release", e)
        }
        thread.quitSafely()
    }

    private fun runOnThread(block: () -> Unit) {
        val task = FutureTask(block, Unit)
        handler.post(task)
        task.get(2, TimeUnit.SECONDS)
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        check(
            EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, configCount, 0) &&
                    configCount[0] > 0
        ) { "No recordable EGL config" }

        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(
            display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreateWindowSurface failed: ${EGL14.eglGetError()}"
        }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            "eglMakeCurrent failed"
        }

        val textureIds = IntArray(1)
        GLES20.glGenTextures(1, textureIds, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureIds[0])
        for ((name, value) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_NEAREST,
            GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_NEAREST,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE,
            GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE,
        )) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, value)

        val program = buildProgram()
        GLES20.glUseProgram(program)
        setAttribute(program, "aPosition", POSITIONS)
        setAttribute(program, "aTexCoord", if (turn) TURNED_TEX_COORDS else UPRIGHT_TEX_COORDS)
        GLES20.glViewport(0, 0, width, height)

        val st = SurfaceTexture(textureIds[0])
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ drawFrame(it) }, handler)
        texture = st
        inputSurface = Surface(st)
    }

    private fun drawFrame(st: SurfaceTexture) {
        if (texture !== st) return // released in the meantime
        try {
            st.updateTexImage()
            // The transform matrix of the SurfaceTexture is left out on purpose: it contains the
            // rotation and mirroring for the preview, which the encoder does not get either.
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, st.timestamp)
            if (!EGL14.eglSwapBuffers(display, eglSurface))
                Log.w(TAG, "eglSwapBuffers failed: ${EGL14.eglGetError()}")
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to draw frame", e)
        }
    }

    private fun tearDown() {
        texture?.setOnFrameAvailableListener(null)
        if (::inputSurface.isInitialized) inputSurface.release()
        texture?.release()
        texture = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun setAttribute(program: Int, name: String, data: FloatBuffer) {
        val location = GLES20.glGetAttribLocation(program, name)
        GLES20.glEnableVertexAttribArray(location)
        GLES20.glVertexAttribPointer(location, 2, GLES20.GL_FLOAT, false, 0, data)
    }

    private fun buildProgram(): Int {
        val program = GLES20.glCreateProgram()
        for ((type, source) in listOf(
            GLES20.GL_VERTEX_SHADER to VERTEX_SHADER,
            GLES20.GL_FRAGMENT_SHADER to FRAGMENT_SHADER,
        )) {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            GLES20.glAttachShader(program, shader)
        }
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Shader program failed: ${GLES20.glGetProgramInfoLog(program)}"
        }
        return program
    }

    private companion object {
        const val TAG = "OpenVineRotator"

        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        const val FRAGMENT_SHADER = """#extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying highp vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        fun floats(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(values); position(0) }

        // Bottom left, bottom right, top left, top right
        val POSITIONS = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

        // Buffers start at the top left, so the bottom left is (0, 1)
        val UPRIGHT_TEX_COORDS = floats(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        val TURNED_TEX_COORDS = floats(1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f)
    }
}
