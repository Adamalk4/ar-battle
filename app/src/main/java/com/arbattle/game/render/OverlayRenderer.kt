package com.arbattle.game.render

import android.opengl.GLES30
import com.arbattle.game.core.Logx
import com.arbattle.game.math.Vector3
import java.nio.FloatBuffer

/**
 * Batched renderer for every virtual gameplay element: player markers, virtual targets,
 * health pickups and laser beams.
 *
 * Everything is drawn as an **oriented billboard quad** with a radial alpha falloff, which
 * gives soft glowing discs and laser bolts without any texture assets:
 *
 *  - a player marker is a camera-facing disc;
 *  - a laser beam is a disc stretched along the shot direction (right = beam direction,
 *    up = perpendicular), so it reads as a glowing bolt from any angle.
 *
 * All quads for one frame are packed into a single pre-allocated vertex buffer and drawn
 * with one `glDrawArrays` call. That keeps the overlay cheap enough for mid-range devices
 * and avoids per-frame allocations on the render thread.
 *
 * No real-world geometry is ever rendered or targeted here: only virtual markers.
 */
class OverlayRenderer {

    companion object {
        private const val SCOPE = "Overlay"

        /** Maximum quads submitted per frame. Excess quads are dropped, never grown. */
        const val MAX_QUADS = 192

        private const val VERTS_PER_QUAD = 6
        private const val FLOATS_PER_VERTEX = 9 // x,y,z, r,g,b,a, u,v
        private const val FLOATS_PER_QUAD = VERTS_PER_QUAD * FLOATS_PER_VERTEX

        private const val VERT_SHADER = """
#version 300 es
layout(location = 0) in vec3 a_Position;
layout(location = 1) in vec4 a_Color;
layout(location = 2) in vec2 a_Uv;
uniform mat4 u_Mvp;
out vec4 v_Color;
out vec2 v_Uv;
void main() {
    v_Color = a_Color;
    v_Uv = a_Uv;
    gl_Position = u_Mvp * vec4(a_Position, 1.0);
}
"""

        private const val FRAG_SHADER = """
#version 300 es
precision mediump float;
in vec4 v_Color;
in vec2 v_Uv;
layout(location = 0) out vec4 o_FragColor;
void main() {
    vec2 p = v_Uv * 2.0 - 1.0;
    float d = length(p);
    float alpha = v_Color.a * (1.0 - smoothstep(0.55, 1.0, d));
    if (alpha < 0.01) discard;
    o_FragColor = vec4(v_Color.rgb, alpha);
}
"""
    }

    private var program = 0

    // GLES30 Kotlin bindings return out-parameters through IntArray.
    private val vaoHandle = IntArray(1)
    private val vboHandle = IntArray(1)

    private var vao = 0
    private var vbo = 0
    private var initialized = false

    private val vertexData = FloatArray(MAX_QUADS * FLOATS_PER_QUAD)

    /**
     * Reusable native-order buffer for uploads. Allocating this per frame would create
     * GC pressure on the render thread, so it is sized once and reused.
     */
    private var uploadBuffer: FloatBuffer? = null
    private var vertexCount = 0

    // Camera basis in world space, extracted from the view matrix once per frame.
    private var cameraRight = Vector3(1f, 0f, 0f)
    private var cameraUp = Vector3(0f, 1f, 0f)

    val isInitialized: Boolean get() = initialized

    fun init() {
        if (initialized) return

        program = GlUtil.createProgram(VERT_SHADER, FRAG_SHADER)
        if (program == 0) {
            Logx.e(SCOPE, "failed to build overlay program")
            return
        }

        GLES30.glGenVertexArrays(1, vaoHandle, 0)
        vao = vaoHandle[0]
        GLES30.glBindVertexArray(vao)

        GLES30.glGenBuffers(1, vboHandle, 0)
        vbo = vboHandle[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        // Whole-buffer orphaning: cheapest way to re-upload a dynamic buffer each frame.
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            vertexData.size * 4,
            null,
            GLES30.GL_DYNAMIC_DRAW
        )
        uploadBuffer = GlUtil.createFloatBuffer(FloatArray(vertexData.size))

        val stride = FLOATS_PER_VERTEX * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, stride, 3 * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, stride, 7 * 4)

        GLES30.glBindVertexArray(0)

        // Alpha blending so overlapping glows composite instead of muddying.
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)

        initialized = true
        Logx.i(SCOPE, "overlay renderer ready (${MAX_QUADS} quads/frame)")
    }

    /** Starts a new frame's batch. */
    fun begin() {
        vertexCount = 0
    }

    /**
     * Caches the camera's world-space basis vectors from a column-major view matrix so
     * camera-facing billboards stay screen-aligned.
     */
    fun setCameraBasis(viewMatrix: FloatArray, offset: Int = 0) {
        cameraRight = Vector3(viewMatrix[offset], viewMatrix[offset + 4], viewMatrix[offset + 8])
        cameraUp = Vector3(viewMatrix[offset + 1], viewMatrix[offset + 5], viewMatrix[offset + 9])
    }

    /**
     * Adds a disc that always faces the camera. Used for player markers and pickups.
     *
     * @param color RGBA in `[0, 1]`.
     */
    fun addCameraFacingDisc(center: Vector3, radius: Float, color: FloatArray) {
        addBillboard(center = center, right = cameraRight * radius, up = cameraUp * radius, color = color)
    }

    /**
     * Adds a glow stretched between two world points. Used for laser beams.
     *
     * @param width beam thickness in metres.
     */
    fun addBeam(start: Vector3, end: Vector3, width: Float, color: FloatArray) {
        val mid = (start + end) * 0.5f
        val delta = end - start
        val length = delta.length()
        if (length < Vector3.EPSILON) return

        val direction = delta * (1f / length)
        // Perpendicular to the beam, biased towards the camera so the quad stays visible.
        val toCamera = (cameraRight + cameraUp).normalized()
        var side = direction.cross(toCamera)
        if (side.lengthSquared() < Vector3.EPSILON) side = direction.cross(Vector3.UP)
        side = side.normalized() * (width * 0.5f)

        addBillboard(center = mid, right = direction * (length * 0.5f), up = side, color = color)
    }

    /**
     * Adds an arbitrary oriented quad.
     *
     * @param right half-extent vector along the quad's horizontal axis.
     * @param up    half-extent vector along the quad's vertical axis.
     */
    fun addBillboard(center: Vector3, right: Vector3, up: Vector3, color: FloatArray) {
        if (vertexCount >= MAX_QUADS * FLOATS_PER_QUAD) {
            // Silently drop: better to lose a decorative glow than to stall the frame.
            Logx.w(SCOPE, "quad batch full, dropping geometry")
            return
        }

        val c0 = center - right - up
        val c1 = center + right - up
        val c2 = center - right + up
        val c3 = center + right + up

        // Two triangles: (c0, c1, c2) and (c2, c1, c3), with matching UV corners.
        writeVertex(c0, color, 0f, 0f)
        writeVertex(c1, color, 1f, 0f)
        writeVertex(c2, color, 0f, 1f)
        writeVertex(c2, color, 0f, 1f)
        writeVertex(c1, color, 1f, 0f)
        writeVertex(c3, color, 1f, 1f)
    }

    private fun writeVertex(position: Vector3, color: FloatArray, u: Float, v: Float) {
        val base = vertexCount
        vertexData[base] = position.x
        vertexData[base + 1] = position.y
        vertexData[base + 2] = position.z
        vertexData[base + 3] = color[0]
        vertexData[base + 4] = color[1]
        vertexData[base + 5] = color[2]
        vertexData[base + 6] = if (color.size > 3) color[3] else 1f
        vertexData[base + 7] = u
        vertexData[base + 8] = v
        vertexCount += FLOATS_PER_VERTEX
    }

    /**
     * Uploads the batch and draws it.
     *
     * @param mvp projection * view, column-major `FloatArray(16)`.
     */
    fun flush(mvp: FloatArray) {
        if (!initialized || vertexCount == 0) return

        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        // Reuse the pre-allocated upload buffer; only the used slice is submitted.
        val buffer = uploadBuffer
        if (buffer != null) {
            buffer.clear()
            buffer.put(vertexData, 0, vertexCount)
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER,
                vertexCount * 4,
                buffer,
                GLES30.GL_STREAM_DRAW
            )
        }

        val mvpLoc = GLES30.glGetUniformLocation(program, "u_Mvp")
        if (mvpLoc >= 0) GLES30.glUniformMatrix4fv(mvpLoc, 1, false, mvp, 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, vertexCount / FLOATS_PER_VERTEX)

        GLES30.glBindVertexArray(0)
        vertexCount = 0
    }

    fun release() {
        if (!initialized) return
        if (program != 0) GLES30.glDeleteProgram(program)
        GLES30.glDeleteBuffers(1, vboHandle, 0)
        GLES30.glDeleteVertexArrays(1, vaoHandle, 0)
        program = 0
        vbo = 0
        vao = 0
        initialized = false
        Logx.i(SCOPE, "released")
    }
}