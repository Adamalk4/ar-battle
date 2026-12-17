package com.arbattle.game.render

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.arbattle.game.core.Logx
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.FloatBuffer

/**
 * Renders the ARCore camera feed as a full-screen background.
 *
 * Approach (mirrors the official `hello_ar_kotlin` sample):
 *  1. Allocate a `GL_TEXTURE_EXTERNAL_OES` texture and hand its id to
 *     `Session.setCameraTextureName()`; ARCore then fills it with the camera image.
 *  2. Each frame, if the display geometry changed, ask ARCore to map the NDC quad onto
 *     texture coordinates via `Frame.transformCoordinates2d()`. This is what keeps the
 *     camera image correctly rotated/scaled for the current display orientation — the
 *     reason the game can be held in landscape without the feed appearing sideways.
 *  3. Draw the quad in clip space (no MVP matrix) sampling `samplerExternalOES`.
 *
 * Depth testing and depth writes are disabled here so the virtual overlay drawn
 * afterwards sits cleanly on top.
 */
class BackgroundRenderer {

    companion object {
        private const val SCOPE = "Background"

        private const val VERT_SHADER = """
#version 300 es
layout(location = 0) in vec4 a_Position;
layout(location = 1) in vec2 a_CameraTexCoord;
out vec2 v_CameraTexCoord;
void main() {
    gl_Position = a_Position;
    v_CameraTexCoord = a_CameraTexCoord;
}
"""

        private const val FRAG_SHADER = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES u_CameraColorTexture;
in vec2 v_CameraTexCoord;
layout(location = 0) out vec4 o_FragColor;
void main() {
    o_FragColor = texture(u_CameraColorTexture, v_CameraTexCoord);
}
"""

        /** Full-screen quad in normalized device coordinates, triangle strip order. */
        private val NDC_QUAD = floatArrayOf(
            -1f, -1f, //
            1f, -1f, //
            -1f, 1f, //
            1f, 1f
        )
    }

    private var program = 0

    /** Texture id handed to `Session.setCameraTextureName()`. */
    var textureId = 0
        private set

    // GL handles are stored in IntArrays because the GLES30 Kotlin bindings take
    // (int, IntArray, int) out-parameters rather than returning the value.
    private val vaoHandle = IntArray(1)
    private val bufferHandles = IntArray(2)
    private val textureHandle = IntArray(1)

    private var vao = 0
    private var ndcBuffer = 0
    private var texCoordBuffer = 0

    private val texCoordData = FloatArray(8)
    private var texCoordGlBuffer: FloatBuffer? = null
    private var initialized = false

    val isInitialized: Boolean get() = initialized

    /**
     * Creates the GL resources. Must be called on the render thread, from
     * `GLSurfaceView.Renderer.onSurfaceCreated`.
     */
    fun createOnGlThread() {
        if (initialized) return

        program = GlUtil.createProgram(VERT_SHADER, FRAG_SHADER)
        if (program == 0) {
            Logx.e(SCOPE, "failed to build background program")
            return
        }

        GLES30.glGenVertexArrays(1, vaoHandle, 0)
        vao = vaoHandle[0]
        GLES30.glBindVertexArray(vao)

        // Static NDC quad.
        GLES30.glGenBuffers(2, bufferHandles, 0)
        ndcBuffer = bufferHandles[0]
        texCoordBuffer = bufferHandles[1]

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ndcBuffer)
        GlUtil.uploadFloatBuffer(
            GLES30.GL_ARRAY_BUFFER,
            GlUtil.createFloatBuffer(NDC_QUAD),
            GLES30.GL_STATIC_DRAW
        )

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)

        // Dynamic camera texture coordinates, filled once per display-geometry change.
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, texCoordBuffer)
        texCoordGlBuffer = GlUtil.createFloatBuffer(FloatArray(8))
        GlUtil.uploadFloatBuffer(
            GLES30.GL_ARRAY_BUFFER,
            texCoordGlBuffer!!,
            GLES30.GL_DYNAMIC_DRAW
        )

        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 8, 0)

        GLES30.glBindVertexArray(0)

        // External OES texture that ARCore writes the camera image into.
        GLES30.glGenTextures(1, textureHandle, 0)
        textureId = textureHandle[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        initialized = true
        Logx.i(SCOPE, "background renderer ready (tex=$textureId)")
    }

    /**
     * Refreshes the camera texture coordinates when ARCore reports a display geometry
     * change. Call once per frame, before [draw].
     */
    fun updateDisplayGeometry(frame: Frame) {
        if (!initialized || !frame.hasDisplayGeometryChanged()) return

        // ARCore maps our NDC quad into the camera image's texture space.
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
            NDC_QUAD,
            Coordinates2d.TEXTURE_NORMALIZED,
            texCoordData
        )

        val buffer = texCoordGlBuffer ?: return
        buffer.clear()
        buffer.put(texCoordData)
        buffer.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, texCoordBuffer)
        GlUtil.uploadFloatBuffer(GLES30.GL_ARRAY_BUFFER, buffer, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** Draws the camera feed. Call after [updateDisplayGeometry]. */
    fun draw() {
        if (!initialized) return

        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        val loc = GLES30.glGetUniformLocation(program, "u_CameraColorTexture")
        if (loc >= 0) GLES30.glUniform1i(loc, 0)

        // Background never writes depth: virtual content must always be able to draw on top.
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Restore depth state so the overlay drawn afterwards is depth-tested correctly.
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glBindVertexArray(0)
    }

    /** Releases GL resources. Render thread only. */
    fun release() {
        if (!initialized) return
        if (program != 0) GLES30.glDeleteProgram(program)
        if (textureId != 0) GLES30.glDeleteTextures(1, textureHandle, 0)
        GLES30.glDeleteBuffers(2, bufferHandles, 0)
        GLES30.glDeleteVertexArrays(1, vaoHandle, 0)
        program = 0
        textureId = 0
        vao = 0
        ndcBuffer = 0
        texCoordBuffer = 0
        initialized = false
        Logx.i(SCOPE, "released")
    }
}