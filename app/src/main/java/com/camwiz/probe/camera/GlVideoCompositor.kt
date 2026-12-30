package com.camwiz.probe.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dual-OES EGL/GLES 3.0 compositor:
 * - Zero-copy routes Camera2 SurfaceTextures to both the live preview Surface AND MediaCodec input Surface.
 * - Slot 0 (primary) & Slot 1 (secondary) allow true 1-frame instant swapping when concurrent Rear+Front is active.
 * - Freeze-frame heartbeat keeps video output & encoder alive with zero blackout during hot-swap lens changes.
 */
class GlVideoCompositor(
    private val onError: (String) -> Unit
) {
    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec4 aPosition;
            layout(location = 1) in vec4 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            out vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform float uCleanMode;
            uniform float uBlackPoint;
            uniform float uExposureMul;
            out vec4 fragColor;

            void main() {
                vec3 c = texture(uTexture, vTexCoord).rgb;
                if (uCleanMode > 0.5) {
                    // Gentle anti-fog black-level anchor in display-referred space
                    c = max((c - vec3(uBlackPoint)) / (1.0 - uBlackPoint), vec3(0.0));
                    c = clamp(c * uExposureMul, 0.0, 1.0);
                }
                fragColor = vec4(c, 1.0);
            }
        """

        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 0f, 1f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 0f, 1f
        )

        private val TEX_COORDS = floatArrayOf(
            0f, 0f, 0f, 1f,
            1f, 0f, 0f, 1f,
            0f, 1f, 0f, 1f,
            1f, 1f, 0f, 1f
        )
    }

    private data class SlotMeta(
        var width: Int = 1080,
        var height: Int = 1920,
        var isFront: Boolean = false,
        var hasFrame: Boolean = false
    )

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 1080
    private var previewH = 1920

    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderW = 1080
    private var encoderH = 1920
    private var encoderDisplayRotationDeg = 0
    private var recordingStartNs = 0L
    private var lastPtsNs = -1L

    private var program = 0
    private var uMvpLoc = -1
    private var uTexLoc = -1
    private var uCleanLoc = -1
    private var uBlackLoc = -1
    private var uExpLoc = -1

    private lateinit var vertexBuf: FloatBuffer
    private lateinit var texBuf: FloatBuffer

    private val texIds = IntArray(2)
    private var primarySt: SurfaceTexture? = null
    private var secondarySt: SurfaceTexture? = null
    var primarySurface: Surface? = null
        private set
    var secondarySurface: Surface? = null
        private set

    private val texMatrices = arrayOf(FloatArray(16), FloatArray(16))
    private val mvpMatrix = FloatArray(16)
    private val slotMeta = arrayOf(SlotMeta(), SlotMeta())

    private val activeSlot = AtomicInteger(0)
    private val isFrozen = AtomicBoolean(false)
    private val isRecording = AtomicBoolean(false)

    @Volatile
    var cleanModeEnabled: Boolean = true
    @Volatile
    var mirrorFrontVideo: Boolean = false
    @Volatile
    var previewDisplayRotationDeg: Int = 0
    @Volatile
    var blackPoint: Float = 0.014f

    private var initialized = false
    private var unfreezeOnNextFrameSlot = -1

    private val freezeHeartbeat = object : Runnable {
        override fun run() {
            if (!initialized || !isFrozen.get()) return
            renderActiveSlot(pushToEncoder = isRecording.get())
            glHandler?.postDelayed(this, 33L)
        }
    }

    fun start(): Boolean {
        if (initialized) return true
        val thread = HandlerThread("CamWizGL").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            try {
                initEgl()
                initGlProgramAndTextures()
                ok = true
                initialized = true
            } catch (t: Throwable) {
                onError("GL init failed: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        glHandler?.post {
            if (!initialized) return@post
            destroyPreviewSurface()
            if (surface != null && surface.isValid) {
                try {
                    val attribs = intArrayOf(EGL14.EGL_NONE)
                    previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
                    previewW = width.coerceAtLeast(1)
                    previewH = height.coerceAtLeast(1)
                } catch (t: Throwable) {
                    onError("Preview EGL surface failed: ${t.message}")
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
            }
        }
    }

    fun setPreviewSize(width: Int, height: Int) {
        glHandler?.post {
            previewW = width.coerceAtLeast(1)
            previewH = height.coerceAtLeast(1)
        }
    }

    /**
     * Configure stream buffer size & metadata for slot 0 (primary) or 1 (secondary).
     * Sizes passed are upright (width/height already accounting for sensor orientation).
     */
    fun configureSlot(slot: Int, bufferW: Int, bufferH: Int, isFront: Boolean) {
        glHandler?.post {
            val st = if (slot == 0) primarySt else secondarySt
            st?.setDefaultBufferSize(bufferW, bufferH)
            val meta = slotMeta[slot]
            // Camera2 SurfaceTexture transform rotates sensor buffer relative to portrait
            meta.width = bufferH // upright portrait width ≈ raw sensor height when orient=90/270
            meta.height = bufferW
            meta.isFront = isFront
            meta.hasFrame = false
        }
    }

    fun setActiveSlot(slot: Int, unfreezeWhenReady: Boolean = false) {
        glHandler?.post {
            activeSlot.set(slot.coerceIn(0, 1))
            if (unfreezeWhenReady && !slotMeta[slot.coerceIn(0, 1)].hasFrame) {
                unfreezeOnNextFrameSlot = slot.coerceIn(0, 1)
            } else {
                isFrozen.set(false)
                glHandler?.removeCallbacks(freezeHeartbeat)
                renderActiveSlot(pushToEncoder = isRecording.get())
            }
        }
    }

    fun freezeCurrentFrame(waitForSlot: Int = activeSlot.get()) {
        glHandler?.post {
            unfreezeOnNextFrameSlot = waitForSlot
            if (!isFrozen.getAndSet(true)) {
                glHandler?.removeCallbacks(freezeHeartbeat)
                glHandler?.postDelayed(freezeHeartbeat, 33L)
            }
        }
    }

    fun startRecordingSurface(
        surface: Surface,
        encWidth: Int,
        encHeight: Int,
        displayRotationDeg: Int,
        startTimestampNs: Long
    ): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        glHandler?.post {
            try {
                destroyEncoderSurface()
                val attribs = intArrayOf(EGL14.EGL_NONE)
                encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
                encoderW = encWidth
                encoderH = encHeight
                encoderDisplayRotationDeg = displayRotationDeg
                recordingStartNs = startTimestampNs
                lastPtsNs = -1L
                isRecording.set(true)
                ok = true
            } catch (t: Throwable) {
                onError("Encoder EGL surface failed: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    fun stopRecordingSurface() {
        val latch = CountDownLatch(1)
        glHandler?.post {
            isRecording.set(false)
            destroyEncoderSurface()
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun release() {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                isRecording.set(false)
                isFrozen.set(false)
                handler.removeCallbacks(freezeHeartbeat)
                destroyEncoderSurface()
                destroyPreviewSurface()
                primarySurface?.release(); primarySurface = null
                secondarySurface?.release(); secondarySurface = null
                primarySt?.release(); primarySt = null
                secondarySt?.release(); secondarySt = null
                if (program != 0) { GLES30.glDeleteProgram(program); program = 0 }
                if (texIds[0] != 0 || texIds[1] != 0) GLES30.glDeleteTextures(2, texIds, 0)
                if (dummySurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, dummySurface)
                    dummySurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } catch (_: Throwable) {
            } finally {
                initialized = false
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        check(EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)) { "eglMakeCurrent dummy failed" }
    }

    private fun initGlProgramAndTextures() {
        vertexBuf = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_COORDS); position(0)
        }
        texBuf = ByteBuffer.allocateDirect(TEX_COORDS.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(TEX_COORDS); position(0)
        }

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES30.glCreateProgram().also { p ->
            GLES30.glAttachShader(p, vs)
            GLES30.glAttachShader(p, fs)
            GLES30.glLinkProgram(p)
            val status = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES30.GL_TRUE) { "Program link failed: ${GLES30.glGetProgramInfoLog(p)}" }
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        uMvpLoc = GLES30.glGetUniformLocation(program, "uMvpMatrix")
        uTexLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uCleanLoc = GLES30.glGetUniformLocation(program, "uCleanMode")
        uBlackLoc = GLES30.glGetUniformLocation(program, "uBlackPoint")
        uExpLoc = GLES30.glGetUniformLocation(program, "uExposureMul")

        GLES30.glGenTextures(2, texIds, 0)
        for (slot in 0..1) {
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[slot])
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            Matrix.setIdentityM(texMatrices[slot], 0)
        }

        val handler = glHandler!!
        primarySt = SurfaceTexture(texIds[0]).apply {
            setDefaultBufferSize(1920, 1080)
            setOnFrameAvailableListener({ onSlotFrame(0) }, handler)
        }
        secondarySt = SurfaceTexture(texIds[1]).apply {
            setDefaultBufferSize(1920, 1080)
            setOnFrameAvailableListener({ onSlotFrame(1) }, handler)
        }
        primarySurface = Surface(primarySt)
        secondarySurface = Surface(secondarySt)
    }

    private fun onSlotFrame(slot: Int) {
        if (!initialized) return
        val st = (if (slot == 0) primarySt else secondarySt) ?: return
        try {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(texMatrices[slot])
            slotMeta[slot].hasFrame = true
        } catch (_: Throwable) {
            return
        }

        // If we were frozen waiting for this slot's first valid frame, unfreeze immediately!
        if (isFrozen.get() && unfreezeOnNextFrameSlot == slot) {
            unfreezeOnNextFrameSlot = -1
            isFrozen.set(false)
            glHandler?.removeCallbacks(freezeHeartbeat)
        }

        // Only draw when this slot is the active one (background concurrent slot stays freshly updated!)
        if (!isFrozen.get() && activeSlot.get() == slot) {
            renderActiveSlot(pushToEncoder = isRecording.get())
        }
    }

    private fun renderActiveSlot(pushToEncoder: Boolean) {
        val slot = activeSlot.get()
        val meta = slotMeta[slot]
        if (!meta.hasFrame) return

        // 1. Render to preview SurfaceView
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                val mirror = meta.isFront // preview mirrors front selfie camera
                drawFrame(slot, previewW, previewH, mirror, previewDisplayRotationDeg)
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            }
        }

        // 2. Render to MediaCodec encoder surface (monotonic PTS clock synced with AudioRecord!)
        if (pushToEncoder && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                // Keep front video unmirrored unless user toggled mirrorFrontVideo
                val mirror = meta.isFront && mirrorFrontVideo
                drawFrame(slot, encoderW, encoderH, mirror, encoderDisplayRotationDeg)

                val nowNs = (SystemClock.elapsedRealtimeNanos() - recordingStartNs).coerceAtLeast(0L)
                val ptsNs = if (nowNs <= lastPtsNs) lastPtsNs + 1_000_000L else nowNs
                lastPtsNs = ptsNs
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        }
    }

    private fun drawFrame(slot: Int, targetW: Int, targetH: Int, mirrorX: Boolean, rotationDeg: Int) {
        GLES30.glViewport(0, 0, targetW, targetH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val meta = slotMeta[slot]
        val swapped = (rotationDeg == 90 || rotationDeg == 270)
        val srcW = if (swapped) meta.height.toFloat() else meta.width.toFloat()
        val srcH = if (swapped) meta.width.toFloat() else meta.height.toFloat()
        val srcAspect = if (srcH > 0f) srcW / srcH else 1f
        val dstAspect = if (targetH > 0) targetW.toFloat() / targetH.toFloat() else 1f

        // Center-crop scale (zero stretching!)
        var scaleX = 1f
        var scaleY = 1f
        if (srcAspect > dstAspect) {
            scaleX = srcAspect / dstAspect
        } else {
            scaleY = dstAspect / srcAspect
        }

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.scaleM(mvpMatrix, 0, if (mirrorX) -scaleX else scaleX, scaleY, 1f)
        if (rotationDeg != 0) {
            Matrix.rotateM(mvpMatrix, 0, -rotationDeg.toFloat(), 0f, 0f, 1f)
        }

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[slot])

        GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(uTexLoc, 1, false, texMatrices[slot], 0)
        GLES30.glUniform1f(uCleanLoc, if (cleanModeEnabled) 1f else 0f)
        GLES30.glUniform1f(uBlackLoc, blackPoint)
        GLES30.glUniform1f(uExpLoc, if (cleanModeEnabled) 1.015f else 1.0f)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 4, GLES30.GL_FLOAT, false, 0, vertexBuf)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, 0, texBuf)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun destroyPreviewSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun destroyEncoderSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES30.GL_TRUE) { "Shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}" }
        return shader
    }
}
