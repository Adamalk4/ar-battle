package com.arbattle.game.render

import android.opengl.GLES30
import com.arbattle.game.core.Logx
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Small OpenGL ES 3.0 helpers.
 *
 * GLES3 (not GLES2) is used on purpose: it matches the official ARCore samples and lets
 * the camera background shader use `samplerExternalOES` with `#version 300 es`. Every
 * device that can run ARCore supports GLES3.
 *
 * All functions here check `glGetError` and log instead of throwing, because a GL error
 * on the render thread must never crash the game loop.
 */
object GlUtil {

    private const val SCOPE = "GL"

    fun checkGlError(operation: String) {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            Logx.e(SCOPE, "GL error $error after $operation")
        }
    }

    fun createShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) {
            Logx.e(SCOPE, "glCreateShader failed for type $type")
            return 0
        }
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == GLES30.GL_FALSE) {
            val log = GLES30.glGetShaderInfoLog(shader)
            Logx.e(SCOPE, "shader compile failed: $log")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = createShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fragment = createShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertex == 0 || fragment == 0) return 0

        val program = GLES30.glCreateProgram()
        if (program == 0) {
            Logx.e(SCOPE, "glCreateProgram failed")
            return 0
        }
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)

        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == GLES30.GL_FALSE) {
            val log = GLES30.glGetProgramInfoLog(program)
            Logx.e(SCOPE, "program link failed: $log")
            GLES30.glDeleteProgram(program)
            return 0
        }

        // Shaders are no longer needed once linked.
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        return program
    }

    /** Allocates a native-order direct float buffer, the only kind GL accepts. */
    fun createFloatBuffer(size: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(size.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(size); position(0) }

    /** Uploads (or re-uploads) float data into an existing buffer object. */
    fun uploadFloatBuffer(target: Int, data: FloatBuffer, usage: Int) {
        data.position(0)
        GLES30.glBufferData(target, data.capacity() * 4, data, usage)
    }
}