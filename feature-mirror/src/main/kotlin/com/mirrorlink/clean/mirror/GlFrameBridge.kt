package com.mirrorlink.clean.mirror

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
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * EGL14 + GLES2 GPU bridge from VirtualDisplay (native phone aspect SurfaceTexture)
 * to MediaCodec input Surface, handling Fit / Fill (crop) / Stretch, 0/90/180/270 rotation,
 * Force Landscape, and target FPS pacing cleanly without restarting MediaCodec.
 */
class GlFrameBridge(
    private val encoderSurface: Surface,
    private val encWidth: Int,
    private val encHeight: Int,
    private val captureWidth: Int,
    private val captureHeight: Int,
    initialScaleMode: AspectScaleMode,
    initialRotationDegrees: Int,
    initialForceLandscape: Boolean,
    initialTargetFps: Int,
) {
    private val glThread = HandlerThread("MirrorGlBridge").apply { start() }
    private val handler = Handler(glThread.looper)

    @Volatile private var scaleMode: AspectScaleMode = initialScaleMode
    @Volatile private var rotationDegrees: Int = initialRotationDegrees
    @Volatile private var forceLandscape: Boolean = initialForceLandscape
    @Volatile private var targetFps: Int = initialTargetFps.coerceIn(15, 60)
    @Volatile private var released = false
    @Volatile private var paused = false
    @Volatile private var hasFirstFrame = false

    fun setPaused(isPaused: Boolean) {
        if (released) return
        val wasPaused = paused
        paused = isPaused
        if (wasPaused && !isPaused) {
            handler.post {
                if (!released && !paused && hasFirstFrame) {
                    renderCurrentFrame(System.nanoTime())
                }
            }
        }
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var programId = 0
    private var uStMatrixLoc = -1
    private var uScaleLoc = -1
    private var uRotLoc = -1
    private var aPosLoc = -1
    private var aTexLoc = -1

    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null
        private set

    private val stMatrix = FloatArray(16)
    private var lastSwapNs = 0L
    private var pendingFrameAvailable = false

    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_COORDS)
            position(0)
        }

    private val periodicRefreshRunnable = object : Runnable {
        override fun run() {
            if (released) return
            if (!paused && hasFirstFrame) {
                renderCurrentFrame(System.nanoTime())
            }
            val intervalMs = (1000L / targetFps.coerceIn(15, 60)).coerceAtLeast(16L)
            handler.postDelayed(this, intervalMs)
        }
    }

    init {
        val latch = CountDownLatch(1)
        var initError: Throwable? = null
        handler.post {
            try {
                initGlOnThread()
            } catch (t: Throwable) {
                initError = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        if (initError != null) {
            release()
            throw initError!!
        }
    }

    fun updateTransform(
        newScaleMode: AspectScaleMode,
        newRotationDegrees: Int,
        newForceLandscape: Boolean,
        newTargetFps: Int,
    ) {
        scaleMode = newScaleMode
        rotationDegrees = newRotationDegrees
        forceLandscape = newForceLandscape
        targetFps = newTargetFps.coerceIn(15, 60)
        if (!released) {
            handler.post {
                if (!released && hasFirstFrame) {
                    renderCurrentFrame(System.nanoTime())
                }
            }
        }
    }

    private fun initGlOnThread() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        require(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)) {
            "eglChooseConfig failed"
        }
        val cfg = configs[0] ?: error("No EGLConfig found")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        require(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, encoderSurface, surfAttribs, 0)
        require(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        textureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosLoc = GLES20.glGetAttribLocation(programId, "aPos")
        aTexLoc = GLES20.glGetAttribLocation(programId, "aTex")
        uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uStMatrix")
        uScaleLoc = GLES20.glGetUniformLocation(programId, "uScale")
        uRotLoc = GLES20.glGetUniformLocation(programId, "uRot")

        val st = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(captureWidth, captureHeight)
            setOnFrameAvailableListener({
                if (released) return@setOnFrameAvailableListener
                pendingFrameAvailable = true
                if (paused) return@setOnFrameAvailableListener
                val now = System.nanoTime()
                val minStepNs = 1_000_000_000L / targetFps.coerceIn(15, 60)
                if (now - lastSwapNs >= minStepNs / 2L) {
                    renderCurrentFrame(now)
                }
            }, handler)
        }
        surfaceTexture = st
        inputSurface = Surface(st)

        // Start steady frame pacer so target FPS & static-screen updates stay responsive
        handler.postDelayed(periodicRefreshRunnable, 33L)
    }

    private fun renderCurrentFrame(nowNs: Long) {
        if (released || paused) return
        val st = surfaceTexture ?: return
        if (pendingFrameAvailable) {
            pendingFrameAvailable = false
            runCatching { st.updateTexImage() }.onFailure { return }
            hasFirstFrame = true
        }
        if (!hasFirstFrame) return
        runCatching { st.getTransformMatrix(stMatrix) }.onFailure { return }

        val effectiveRot = computeEffectiveRotation(
            captureWidth = captureWidth,
            captureHeight = captureHeight,
            rotationDegrees = rotationDegrees,
            forceLandscape = forceLandscape,
        )
        val (sx, sy) = computeAspectVertexScale(
            captureWidth = captureWidth,
            captureHeight = captureHeight,
            encWidth = encWidth,
            encHeight = encHeight,
            effectiveRotationDegrees = effectiveRot,
            scaleMode = scaleMode,
        )

        GLES20.glViewport(0, 0, encWidth, encHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uScaleLoc, sx, sy)
        GLES20.glUniform1f(uRotLoc, effectiveRot.toFloat())

        vertexBuf.position(0)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)
        GLES20.glEnableVertexAttribArray(aPosLoc)

        vertexBuf.position(2)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTexLoc)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        runCatching {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nowNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            lastSwapNs = nowNs
        }
    }

    fun release() {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        handler.post {
            handler.removeCallbacksAndMessages(null)
            runCatching { inputSurface?.release() }
            runCatching { surfaceTexture?.release() }
            if (programId != 0) GLES20.glDeleteProgram(programId)
            if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            inputSurface = null
            surfaceTexture = null
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        glThread.quitSafely()
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uStMatrix;
            uniform vec2 uScale;
            uniform float uRot;
            varying vec2 vTex;
            void main() {
                vec2 p = aPos;
                if (uRot > 45.0 && uRot < 135.0) {
                    p = vec2(aPos.y, -aPos.x);
                } else if (uRot >= 135.0 && uRot < 225.0) {
                    p = vec2(-aPos.x, -aPos.y);
                } else if (uRot >= 225.0 && uRot < 315.0) {
                    p = vec2(-aPos.y, aPos.x);
                }
                gl_Position = vec4(p * uScale, 0.0, 1.0);
                vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTex;
            varying vec2 vTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """

        fun align16(v: Int): Int = ((v + 8) / 16) * 16

        fun computeEffectiveRotation(
            captureWidth: Int,
            captureHeight: Int,
            rotationDegrees: Int,
            forceLandscape: Boolean,
        ): Int {
            val base = ((rotationDegrees % 360) + 360) % 360
            return if (forceLandscape && captureWidth < captureHeight && (base % 180) == 0) {
                (base + 90) % 360
            } else {
                base
            }
        }

        fun computeAspectVertexScale(
            captureWidth: Int,
            captureHeight: Int,
            encWidth: Int,
            encHeight: Int,
            effectiveRotationDegrees: Int,
            scaleMode: AspectScaleMode,
        ): Pair<Float, Float> {
            if (scaleMode == AspectScaleMode.STRETCH) return 1f to 1f
            val rotated90 = (effectiveRotationDegrees % 180) != 0
            val srcW = if (rotated90) captureHeight.toFloat() else captureWidth.toFloat()
            val srcH = if (rotated90) captureWidth.toFloat() else captureHeight.toFloat()
            val srcAspect = (srcW / srcH.coerceAtLeast(1f)).coerceAtLeast(0.1f)
            val dstAspect = (encWidth.toFloat() / encHeight.coerceAtLeast(1).toFloat()).coerceAtLeast(0.1f)

            return when (scaleMode) {
                AspectScaleMode.FIT -> {
                    if (srcAspect > dstAspect) 1f to (dstAspect / srcAspect)
                    else (srcAspect / dstAspect) to 1f
                }
                AspectScaleMode.FILL -> {
                    if (srcAspect > dstAspect) (srcAspect / dstAspect) to 1f
                    else 1f to (dstAspect / srcAspect)
                }
                AspectScaleMode.STRETCH -> 1f to 1f
            }
        }

        fun computeTargetDimensions(
            config: MirrorConfig,
            phoneWidth: Int,
            phoneHeight: Int,
        ): Pair<Int, Int> {
            val baseH = when (config.resolutionPreset) {
                ResolutionPreset.P480 -> 480
                ResolutionPreset.P720, ResolutionPreset.AUTO -> 720
                ResolutionPreset.P1080 -> 1080
            }
            if (config.monitorAspect == MonitorAspect.PHONE_NATIVE) {
                val safeW = phoneWidth.coerceAtLeast(320)
                val safeH = phoneHeight.coerceAtLeast(320)
                val rot90 = (computeEffectiveRotation(safeW, safeH, config.rotationDegrees, config.forceLandscape) % 180) != 0
                val effW = if (rot90) safeH else safeW
                val effH = if (rot90) safeW else safeH
                val targetW: Int
                val targetH: Int
                if (effW >= effH) {
                    targetH = align16(baseH)
                    targetW = align16((targetH * (effW.toFloat() / effH.toFloat())).roundToInt()).coerceIn(320, 1920)
                } else {
                    targetW = align16(baseH)
                    targetH = align16((targetW * (effH.toFloat() / effW.toFloat())).roundToInt()).coerceIn(320, 1920)
                }
                return targetW to targetH
            }
            val rawW = (baseH * (config.monitorAspect.ratioW.toFloat() / config.monitorAspect.ratioH.toFloat())).roundToInt()
            val w = align16(rawW).coerceIn(320, 1920)
            val h = if (baseH == 1080) 1080 else align16(baseH).coerceIn(320, 1088)
            return w to h
        }
    }
}
