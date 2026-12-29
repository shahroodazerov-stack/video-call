package com.aether.core.webrtc.ultralow

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Critically-damped 60 fps interpolator turning sparse `2–15 fps` [FaceMotionFrame] updates into
 * fluid, jitter-free talking-head motion.
 */
class FaceMotionInterpolator(private val smoothingAlpha: Float = 0.24f) {
    private var current: FaceMotionFrame = FaceMotionFrame.NEUTRAL
    private var target: FaceMotionFrame = FaceMotionFrame.NEUTRAL

    fun pushTarget(frame: FaceMotionFrame) {
        target = frame
    }

    fun step(dtMs: Float = 16.6f): FaceMotionFrame {
        val a = (smoothingAlpha * (dtMs / 16.6f)).coerceIn(0.05f, 1.0f)
        val cPose = current.toPoseArray()
        val tPose = target.toPoseArray()
        val nextPose = FloatArray(6) { i -> cPose[i] + (tPose[i] - cPose[i]) * a }
        val cShapes = current.toBlendshapeArray()
        val tShapes = target.toBlendshapeArray()
        val nextShapes = FloatArray(FaceMotionFrame.BLENDSHAPE_COUNT) { i -> cShapes[i] + (tShapes[i] - cShapes[i]) * a }
        current = FaceMotionFrame.fromArrays(target.timestampMs, nextPose, nextShapes)
        return current
    }

    fun currentFrame(): FaceMotionFrame = current
}

/**
 * Pure-Kotlin 2.5D portrait mesh geometry deformer (100% JVM unit-testable, zero Android GL deps).
 *
 * Builds a `13×13` (`169`-vertex, `288`-triangle) canonical portrait grid and smoothly warps face
 * landmarks (jaw drop, lip funnel/pucker/smile, eyelid closure, brow lift/furrow, 3D head yaw/pitch/roll)
 * while anchoring outer portrait edges so there are never black borders.
 */
class FaceMeshDeformer(val gridSize: Int = 12) {
    val vertexCount: Int = (gridSize + 1) * (gridSize + 1)
    val indexCount: Int = gridSize * gridSize * 6
    val baseUvs: FloatArray = FloatArray(vertexCount * 2)
    val indices: ShortArray = ShortArray(indexCount)

    init {
        var v = 0
        for (row in 0..gridSize) {
            val ty = row.toFloat() / gridSize.toFloat()
            for (col in 0..gridSize) {
                val tx = col.toFloat() / gridSize.toFloat()
                baseUvs[v * 2] = tx
                baseUvs[v * 2 + 1] = ty
                v++
            }
        }
        var idx = 0
        val stride = gridSize + 1
        for (row in 0 until gridSize) {
            for (col in 0 until gridSize) {
                val tl = (row * stride + col).toShort()
                val tr = (tl + 1).toShort()
                val bl = (tl + stride).toShort()
                val br = (bl + 1).toShort()
                indices[idx++] = tl
                indices[idx++] = bl
                indices[idx++] = tr
                indices[idx++] = tr
                indices[idx++] = bl
                indices[idx++] = br
            }
        }
    }

    /**
     * Computes deformed clip-space XY positions (`-1..+1`, Y-up) and UVs into `outInterleaved`
     * (`vertexCount * 4` floats: `x, y, u, v` per vertex).
     */
    fun deform(frame: FaceMotionFrame, outInterleaved: FloatArray = FloatArray(vertexCount * 4)): FloatArray {
        require(outInterleaved.size >= vertexCount * 4)
        val yawRad = Math.toRadians(frame.yawDeg.toDouble()).toFloat()
        val pitchRad = Math.toRadians(frame.pitchDeg.toDouble()).toFloat()
        val rollRad = Math.toRadians(frame.rollDeg.toDouble()).toFloat()
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)

        for (v in 0 until vertexCount) {
            val u = baseUvs[v * 2]
            val tv = baseUvs[v * 2 + 1]

            // Edge anchor weight keeps outer border pinned smoothly (0 at edges, 1 across face center).
            val edgeX = 4f * u * (1f - u)
            val edgeY = 4f * tv * (1f - tv)
            val faceMask = (edgeX * edgeY).coerceIn(0f, 1f)

            var dx = 0f
            var dy = 0f

            // 1. Jaw open + chin drop around mouth lower lip (0.50, 0.70)
            val wJaw = gaussian(u, tv, 0.50f, 0.71f, 0.14f, 0.11f)
            dy += frame.jawOpen * 0.085f * wJaw

            // 2. Mouth smile & frown corners at (0.41, 0.67) and (0.59, 0.67)
            val wMouthL = gaussian(u, tv, 0.41f, 0.67f, 0.08f, 0.06f)
            val wMouthR = gaussian(u, tv, 0.59f, 0.67f, 0.08f, 0.06f)
            dx -= frame.mouthSmileLeft * 0.032f * wMouthL
            dy -= frame.mouthSmileLeft * 0.025f * wMouthL
            dx += frame.mouthSmileRight * 0.032f * wMouthR
            dy -= frame.mouthSmileRight * 0.025f * wMouthR
            dy += frame.mouthFrown * 0.022f * (wMouthL + wMouthR)

            // 3. Mouth funnel / pucker draws lips horizontally toward center
            val pucker = (frame.mouthFunnel * 0.5f + frame.mouthPucker * 0.8f).coerceIn(0f, 1f)
            dx += (0.50f - u) * pucker * 0.22f * (wMouthL + wMouthR)

            // 4. Upper eyelid closure on left (0.37, 0.41) & right (0.63, 0.41) eyes
            val wEyeL = gaussian(u, tv, 0.37f, 0.40f, 0.07f, 0.045f)
            val wEyeR = gaussian(u, tv, 0.63f, 0.40f, 0.07f, 0.045f)
            dy += frame.eyeBlinkLeft * 0.036f * wEyeL
            dy += frame.eyeBlinkRight * 0.036f * wEyeR

            // 5. Eyebrow raise & furrow
            val wBrowL = gaussian(u, tv, 0.37f, 0.33f, 0.085f, 0.045f)
            val wBrowR = gaussian(u, tv, 0.63f, 0.33f, 0.085f, 0.045f)
            val wBrowMid = gaussian(u, tv, 0.50f, 0.34f, 0.08f, 0.05f)
            dy -= frame.browOuterUpLeft * 0.030f * wBrowL
            dy -= frame.browOuterUpRight * 0.030f * wBrowR
            dy -= frame.browInnerUp * 0.028f * wBrowMid
            dy += frame.browDown * 0.022f * (wBrowL + wBrowR + wBrowMid)

            // 6. 2.5D head yaw/pitch parallax + roll + translation inside faceMask
            val cx = (u - 0.5f)
            val cy = (tv - 0.5f)
            val rx = cx * cosR - cy * sinR - cx
            val ry = cx * sinR + cy * cosR - cy
            val yawParallax = sin(yawRad) * 0.09f * (1f - (cx * cx + cy * cy) * 1.4f).coerceAtLeast(0f)
            val pitchParallax = sin(pitchRad) * 0.08f * (1f - (cx * cx + cy * cy) * 1.4f).coerceAtLeast(0f)

            val warpedU = (u + (dx + rx * 0.45f + yawParallax + frame.tx * 0.06f) * faceMask).coerceIn(0f, 1f)
            val warpedV = (tv + (dy + ry * 0.45f - pitchParallax + frame.ty * 0.06f) * faceMask).coerceIn(0f, 1f)

            // Convert normalized [0..1] screen coords to OpenGL clip space [-1..+1] (Y inverted for screen->GL).
            val clipX = (warpedU * 2f - 1f) * (1f + frame.tz * 0.05f * faceMask)
            val clipY = (1f - warpedV * 2f) * (1f + frame.tz * 0.05f * faceMask)

            val outOff = v * 4
            outInterleaved[outOff] = clipX
            outInterleaved[outOff + 1] = clipY
            outInterleaved[outOff + 2] = u
            outInterleaved[outOff + 3] = tv
        }
        return outInterleaved
    }

    private fun gaussian(x: Float, y: Float, cx: Float, cy: Float, sx: Float, sy: Float): Float {
        val nx = (x - cx) / sx
        val ny = (y - cy) / sy
        return exp(-0.5f * (nx * nx + ny * ny))
    }
}

/**
 * Play-Services-free OpenGL ES 3.0 60 fps Talking-Head portrait renderer.
 * Animates a contact's cached portrait bitmap smoothly using incoming `1.2–4 kbps` [FaceMotionFrame]s.
 */
class FaceMeshGlRenderer : GLSurfaceView.Renderer {
    private val deformer = FaceMeshDeformer()
    private val interpolator = FaceMotionInterpolator()
    private val interleaved = FloatArray(deformer.vertexCount * 4)
    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(interleaved.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val indexBuf: ShortBuffer = ByteBuffer.allocateDirect(deformer.indices.size * 2)
        .order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            put(deformer.indices)
            position(0)
        }

    @Volatile
    private var pendingBitmap: Bitmap? = null

    private var programId = 0
    private var textureId = 0
    private var lightUniformLoc = -1

    fun updatePortrait(bitmap: Bitmap) {
        pendingBitmap = bitmap
    }

    fun updateMotion(frame: FaceMotionFrame) {
        interpolator.pushTarget(frame)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.05f, 0.06f, 0.09f, 1.0f)
        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        lightUniformLoc = GLES30.glGetUniformLocation(programId, "uLightShift")
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val bmp = pendingBitmap
        if (bmp != null && !bmp.isRecycled) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            pendingBitmap = null
        }
        val frame = interpolator.step()
        deformer.deform(frame, interleaved)
        vertexBuf.position(0)
        vertexBuf.put(interleaved)
        vertexBuf.position(0)

        GLES30.glUseProgram(programId)
        if (lightUniformLoc >= 0) {
            GLES30.glUniform2f(lightUniformLoc, frame.yawDeg / 60f, frame.pitchDeg / 45f)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glEnableVertexAttribArray(1)
        vertexBuf.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexBuf)
        vertexBuf.position(2)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexBuf)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, deformer.indexCount, GLES30.GL_UNSIGNED_SHORT, indexBuf)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun createProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vShader)
        GLES30.glAttachShader(prog, fShader)
        GLES30.glLinkProgram(prog)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        return id
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""
        private const val FRAGMENT_SHADER = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform vec2 uLightShift;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec4 tex = texture(uTex, vUv);
    float shade = 1.0 + dot(vUv - vec2(0.5), uLightShift) * 0.14;
    fragColor = vec4(clamp(tex.rgb * shade, 0.0, 1.0), tex.a);
}
"""
    }
}
