package com.feerlessleadr.sightline.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Draws ONE decoded Blue Iris group picture into many small surfaces, one per camera tile. Each tile has its own
 * TextureView inside the scrolling list, so the video moves with the tile exactly as the list scrolls (a single big
 * surface behind the list drew a frame late, and the video seemed to jump out of its tile while scrolling).
 *
 * One OpenGL thread owns everything: the decoder's SurfaceTexture, and an EGL window surface for each tile. All the
 * public functions may be called from any thread. [onSurface] and [onSamples] are called on the main thread.
 */
class GroupTileRenderer {
    private val thread = HandlerThread("group-tiles", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    /** The Surface to give MediaCodec, or null when it goes away. */
    @Volatile var onSurface: ((Surface?) -> Unit)? = null

    /** A small greyscale picture of each tile that asked for one (see [setTile]) after [requestSamples]. */
    @Volatile var onSamples: ((Map<String, GraySample>) -> Unit)? = null

    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0
    @Volatile private var sampleRequested = false

    // ---- touched on the GL thread only ----
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var aPos = 0
    private var aUv = 0
    private var uMatrix = 0
    private var uSrc = 0
    private var textureId = 0
    private var decoderTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private val frameReady = AtomicBoolean(false)
    private val texMatrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    private var fbo = 0
    private var fboTexture = 0
    private var released = false
    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
        position(0)
    }

    private class Target(val id: String) {
        var texture: SurfaceTexture? = null
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var src = floatArrayOf(0f, 0f, 1f, 1f)
        var letterbox = false

        /** False for a tile that shows its own stream: nothing is drawn into it, but it can still be sampled. */
        var draw = true

        /** True while the tile is on screen. Nothing is drawn into a tile that is not, because nothing would take the frame. */
        var visible = true
        var sample = false
        var width = 0
        var height = 0
    }

    private val targets = LinkedHashMap<String, Target>()
    private var visibleIds: Set<String>? = null
    private val size = IntArray(1)

    // ---- public ----

    /** Creates the decoder's surface (reported to [onSurface]). Call when the screen comes to the front. */
    fun startDecoderSurface() = gl.post {
        if (released) return@post
        if (!ensureGl()) return@post
        decoderSurface?.release()
        decoderTexture?.release()
        frameReady.set(false)
        val st = SurfaceTexture(textureId)
        st.setOnFrameAvailableListener({ frameReady.set(true); drawAll() }, gl)
        decoderTexture = st
        val s = Surface(st)
        decoderSurface = s
        main.post { onSurface?.invoke(s) }
    }

    /** Frees the decoder's surface (reported to [onSurface] as null). Call when the screen goes to the background. */
    fun stopDecoderSurface() {
        main.post { onSurface?.invoke(null) }
        gl.post {
            decoderSurface?.release()
            decoderTexture?.release()
            decoderSurface = null
            decoderTexture = null
        }
    }

    /** The size of the decoded picture, for cropping tiles to fill. Call when the stream header is read. */
    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        drawSoon()
    }

    /** A tile's TextureView has a surface: from now on the tile [id] is drawn into [texture]. */
    fun attachTile(id: String, texture: SurfaceTexture) = gl.post {
        if (released || !ensureGl()) return@post
        val t = targetFor(id)
        destroy(t)
        t.texture = texture
        t.surface = EGL14.eglCreateWindowSurface(display, config, texture, intArrayOf(EGL14.EGL_NONE), 0)
        drawAll()
    }

    /** The tile's surface is going away (the tile itself may stay). */
    fun detachSurface(id: String, texture: SurfaceTexture) = gl.post {
        val t = targets[id] ?: return@post
        if (t.texture !== texture) return@post // a newer surface for this tile has already replaced it
        destroy(t)
        t.texture = null
    }

    /** The tile has gone for good. */
    fun removeTile(id: String) = gl.post {
        val t = targets.remove(id) ?: return@post
        destroy(t)
    }

    private fun targetFor(id: String): Target =
        targets.getOrPut(id) { Target(id).also { t -> visibleIds?.let { t.visible = id in it } } }

    /**
     * Which part of the group picture tile [id] shows ([src] as `[left, top, right, bottom]` fractions), whether the
     * whole part is shown inside the tile ([letterbox], for portrait cameras), whether anything is drawn ([draw]),
     * and whether it is sampled for motion boxes ([sample]).
     */
    fun setTile(id: String, src: FloatArray, letterbox: Boolean, draw: Boolean, sample: Boolean) = gl.post {
        val t = targetFor(id)
        val changed = !t.src.contentEquals(src) || t.letterbox != letterbox || t.draw != draw
        t.src = src
        t.letterbox = letterbox
        t.draw = draw
        t.sample = sample
        if (changed) drawAll()
    }

    /** The tiles that are on screen right now (the others are left alone, as nothing would take the frame). */
    fun setVisible(ids: Set<String>) = gl.post {
        visibleIds = ids
        var changed = false
        for (t in targets.values) {
            val v = t.id in ids
            if (v != t.visible) {
                t.visible = v
                changed = true
            }
        }
        if (changed) drawAll()
    }

    /** Asks for one greyscale sample of every sampled tile (used by the motion boxes). */
    fun requestSamples() {
        sampleRequested = true
        drawSoon()
    }

    /** Frees everything. The renderer cannot be used afterwards. */
    fun release() {
        main.post { onSurface?.invoke(null) }
        gl.post {
            released = true
            for (t in targets.values) destroy(t)
            targets.clear()
            decoderSurface?.release()
            decoderTexture?.release()
            decoderSurface = null
            decoderTexture = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            pbuffer = EGL14.EGL_NO_SURFACE
            thread.quitSafely()
        }
    }

    // ---- GL thread ----

    private fun drawSoon() {
        gl.removeCallbacks(drawRunnable)
        gl.post(drawRunnable)
    }

    private val drawRunnable = Runnable { drawAll() }

    private fun destroy(t: Target) {
        if (t.surface != EGL14.EGL_NO_SURFACE && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, t.surface)
        }
        t.surface = EGL14.EGL_NO_SURFACE
    }

    private fun ensureGl(): Boolean {
        if (context != EGL14.EGL_NO_CONTEXT) return true
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) || count[0] < 1) return false
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return false
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) return false
        EGL14.eglSwapInterval(display, 0)
        program = buildProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uMatrix = GLES20.glGetUniformLocation(program, "uMatrix")
        uSrc = GLES20.glGetUniformLocation(program, "uSrc")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return true
    }

    private fun drawAll() {
        if (released || context == EGL14.EGL_NO_CONTEXT) return
        val st = decoderTexture ?: return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        if (frameReady.getAndSet(false)) {
            try {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            } catch (e: RuntimeException) {
                return // the decoder surface went away
            }
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, texMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        for (t in targets.values) {
            if (t.surface == EGL14.EGL_NO_SURFACE) continue
            EGL14.eglQuerySurface(display, t.surface, EGL14.EGL_WIDTH, size, 0)
            t.width = size[0]
            EGL14.eglQuerySurface(display, t.surface, EGL14.EGL_HEIGHT, size, 0)
            t.height = size[0]
            if (!t.draw || !t.visible || t.width <= 0 || t.height <= 0) continue
            if (!EGL14.eglMakeCurrent(display, t.surface, t.surface, context)) continue
            GLES20.glViewport(0, 0, t.width, t.height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawPicture(t.src, t.letterbox, t.width, t.height, 0)
            EGL14.eglSwapBuffers(display, t.surface)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        if (sampleRequested) {
            sampleRequested = false
            sampleTiles()
        }
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    /** Draws the part [src] of the decoded picture into the current surface of size [w] x [h]; [yBase] is the surface's bottom edge. */
    private fun drawPicture(src: FloatArray, letterbox: Boolean, w: Int, h: Int, yBase: Int) {
        var l = src[0]
        var t = src[1]
        var r = src[2]
        var b = src[3]
        var dx = 0
        var dy = 0
        var dw = w
        var dh = h
        val vw = videoWidth
        val vh = videoHeight
        if (vw > 0 && vh > 0) {
            val sw = (r - l) * vw
            val sh = (b - t) * vh
            if (sw >= 2f && sh >= 2f) {
                if (letterbox) {
                    val scale = min(w / sw, h / sh)
                    dw = (sw * scale).toInt()
                    dh = (sh * scale).toInt()
                    dx = (w - dw) / 2
                    dy = (h - dh) / 2
                } else {
                    val aspect = w.toFloat() / h
                    if (sw / sh > aspect) {
                        val keep = sh * aspect / vw // fraction of the width to keep
                        val mid = (l + r) / 2
                        l = mid - keep / 2
                        r = mid + keep / 2
                    } else {
                        val keep = sw / aspect / vh
                        val mid = (t + b) / 2
                        t = mid - keep / 2
                        b = mid + keep / 2
                    }
                }
            }
        }
        GLES20.glViewport(dx, yBase + dy, dw, dh)
        GLES20.glUniform4f(uSrc, l, 1f - b, r, 1f - t)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Draws each sampled tile again, small, into an off-screen picture and reads it back as greyscale. */
    private fun sampleTiles() {
        val sampled = targets.values.filter { it.sample && it.width > 0 && it.height > 0 }
        if (sampled.isEmpty()) return
        val sampleW = SAMPLE_WIDTH
        if (fbo == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            fboTexture = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexture)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, sampleW, SAMPLE_MAX_HEIGHT, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glGenFramebuffers(1, ids, 0)
            fbo = ids[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexture, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId) // the picture must be the bound texture again
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        val out = HashMap<String, GraySample>()
        for (t in sampled) {
            val sh = (sampleW * t.height / t.width.toFloat()).toInt().coerceIn(8, SAMPLE_MAX_HEIGHT)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(0, 0, sampleW, sh)
            GLES20.glViewport(0, 0, sampleW, sh)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawPicture(t.src, t.letterbox, sampleW, sh, 0)
            val buffer = ByteBuffer.allocateDirect(sampleW * sh * 4)
            GLES20.glReadPixels(0, 0, sampleW, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
            val raw = ByteArray(sampleW * sh * 4)
            buffer.get(raw)
            // GL rows run bottom-up; the detector wants the top row first.
            val flipped = ByteArray(raw.size)
            for (row in 0 until sh) System.arraycopy(raw, (sh - 1 - row) * sampleW * 4, flipped, row * sampleW * 4, sampleW * 4)
            out[t.id] = grayOf(flipped, sampleW, sh)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        if (out.isNotEmpty()) main.post { onSamples?.invoke(out) }
    }

    private fun buildProgram(): Int {
        val vertex = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            uniform mat4 uMatrix;
            uniform vec4 uSrc; // left, bottom, right, top of the wanted part, as fractions, bottom-up
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vec2 st = vec2(mix(uSrc.x, uSrc.z, aUv.x), mix(uSrc.y, uSrc.w, aUv.y));
                vUv = (uMatrix * vec4(st, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uTex;
            void main() { gl_FragColor = texture2D(uTex, vUv); }
        """.trimIndent()
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        return p
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    private companion object {
        const val SAMPLE_WIDTH = MotionDetector.SAMPLE_WIDTH
        const val SAMPLE_MAX_HEIGHT = 512
    }
}
