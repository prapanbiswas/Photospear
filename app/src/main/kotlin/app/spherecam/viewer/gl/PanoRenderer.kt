package app.spherecam.viewer.gl

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import app.spherecam.core.viewer.ProjectionMode
import app.spherecam.core.viewer.VIEWER_DEFAULT_FOV_Y_DEG
import app.spherecam.core.viewer.ViewState
import app.spherecam.core.viewer.ViewerMath
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max

// GL_EXT_texture_filter_anisotropic constants and 4x cap per requirement.
private const val GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE
private const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FF
private const val MAX_ANISOTROPY_X = 4.0f
private const val MIN_REQUIRED_GLES_MAJOR = 3
private const val DEFAULT_FALLBACK_MAX_TEX_SIZE = 4096
private const val FPS_WINDOW_NS = 500_000_000L
private const val NS_PER_SECOND = 1_000_000_000.0
private const val DEG_TO_RAD = (PI / 180.0).toFloat()

// Background clear color matching DarkBackground (#0B0D10).
private const val BG_R = 0.043f
private const val BG_G = 0.051f
private const val BG_B = 0.063f

class ViewParams(
    val viewMatrix: FloatArray,
    val fovYRad: Float,
    val projectionId: Int,
    val cropOriginU: Float,
    val cropOriginV: Float,
    val cropScaleU: Float,
    val cropScaleV: Float
)

class PanoRenderer(
    private val onSurfaceReady: (maxTextureSize: Int) -> Unit,
    private val onError: (String) -> Unit,
    private val onFpsUpdated: (Int) -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    var viewParams: ViewParams = ViewParams(
        viewMatrix = ViewerMath.viewMatrix(ViewState()),
        fovYRad = VIEWER_DEFAULT_FOV_Y_DEG * DEG_TO_RAD,
        projectionId = ProjectionMode.NORMAL.uniformId,
        cropOriginU = 0f,
        cropOriginV = 0f,
        cropScaleU = 1f,
        cropScaleV = 1f
    )

    private var programId = 0
    private var vaoId = 0
    private var textureId = 0

    private var uTexLoc = -1
    private var uViewLoc = -1
    private var uProjectionLoc = -1
    private var uFovYRadLoc = -1
    private var uAspectLoc = -1
    private var uCropOriginLoc = -1
    private var uCropScaleLoc = -1
    private var uBackgroundLoc = -1
    private var uHasTextureLoc = -1

    private var viewportWidth = 1
    private var viewportHeight = 1
    private var aspectRatio = 1f
    private var maxAnisotropy = 0f
    private var esReady = false

    private var fpsWindowStartNs = 0L
    private var fpsFrameCount = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        esReady = false
        programId = 0
        vaoId = 0
        textureId = 0
        fpsWindowStartNs = 0L
        fpsFrameCount = 0

        val majorVersion = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, majorVersion, 0)
        if (majorVersion[0] < MIN_REQUIRED_GLES_MAJOR) {
            onError("OpenGL ES 3.0+ is required (detected ES ${majorVersion[0]})")
            return
        }

        val maxTexArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
        val maxTextureSize = if (maxTexArr[0] > 0) maxTexArr[0] else DEFAULT_FALLBACK_MAX_TEX_SIZE

        val extensions = GLES30.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
        maxAnisotropy = if (extensions.contains("GL_EXT_texture_filter_anisotropic")) {
            val maxAnisoArr = FloatArray(1)
            GLES30.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, maxAnisoArr, 0)
            maxAnisoArr[0].coerceIn(1.0f, MAX_ANISOTROPY_X)
        } else {
            0f
        }

        try {
            val vaos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            vaoId = vaos[0]

            programId = GlUtil.linkProgram(
                ShaderSources.VERTEX_SHADER,
                ShaderSources.FRAGMENT_SHADER
            )
            uTexLoc = GLES30.glGetUniformLocation(programId, "uTex")
            uViewLoc = GLES30.glGetUniformLocation(programId, "uView")
            uProjectionLoc = GLES30.glGetUniformLocation(programId, "uProjection")
            uFovYRadLoc = GLES30.glGetUniformLocation(programId, "uFovYRad")
            uAspectLoc = GLES30.glGetUniformLocation(programId, "uAspect")
            uCropOriginLoc = GLES30.glGetUniformLocation(programId, "uCropOrigin")
            uCropScaleLoc = GLES30.glGetUniformLocation(programId, "uCropScale")
            uBackgroundLoc = GLES30.glGetUniformLocation(programId, "uBackground")
            uHasTextureLoc = GLES30.glGetUniformLocation(programId, "uHasTexture")

            GLES30.glClearColor(BG_R, BG_G, BG_B, 1f)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GlUtil.checkGlError("onSurfaceCreated")

            esReady = true
            onSurfaceReady(maxTextureSize)
        } catch (t: Throwable) {
            onError(t.message ?: "Failed to initialize OpenGL ES 3.0 renderer")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = max(1, width)
        viewportHeight = max(1, height)
        aspectRatio = viewportWidth.toFloat() / viewportHeight.toFloat()
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (!esReady || programId == 0) return

        val params = viewParams
        GLES30.glUseProgram(programId)
        if (vaoId != 0) {
            GLES30.glBindVertexArray(vaoId)
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(uTexLoc, 0)
        GLES30.glUniformMatrix3fv(uViewLoc, 1, false, params.viewMatrix, 0)
        GLES30.glUniform1i(uProjectionLoc, params.projectionId)
        GLES30.glUniform1f(uFovYRadLoc, params.fovYRad)
        GLES30.glUniform1f(uAspectLoc, aspectRatio)
        GLES30.glUniform2f(uCropOriginLoc, params.cropOriginU, params.cropOriginV)
        GLES30.glUniform2f(uCropScaleLoc, params.cropScaleU, params.cropScaleV)
        GLES30.glUniform3f(uBackgroundLoc, BG_R, BG_G, BG_B)
        GLES30.glUniform1i(uHasTextureLoc, if (textureId != 0) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GlUtil.checkGlError("onDrawFrame")

        trackFps()
    }

    fun uploadTextureOnGlThread(bitmap: Bitmap, wrapHorizontalRepeat: Boolean) {
        try {
            if (!esReady) return

            if (textureId != 0) {
                val old = intArrayOf(textureId)
                GLES30.glDeleteTextures(1, old, 0)
                textureId = 0
            }

            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            val newId = texIds[0]
            if (newId == 0) {
                onError("Failed to allocate OpenGL texture")
                return
            }

            val maxDim = max(bitmap.width, bitmap.height)
            val mipLevels = 1 + floor(log2(maxDim.toDouble())).toInt()

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, newId)
            GLES30.glTexStorage2D(
                GLES30.GL_TEXTURE_2D,
                mipLevels,
                GLES30.GL_RGBA8,
                bitmap.width,
                bitmap.height
            )
            GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)

            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR_MIPMAP_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_WRAP_S,
                if (wrapHorizontalRepeat) GLES30.GL_REPEAT else GLES30.GL_CLAMP_TO_EDGE
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_CLAMP_TO_EDGE
            )
            if (maxAnisotropy > 1.0f) {
                GLES30.glTexParameterf(
                    GLES30.GL_TEXTURE_2D,
                    GL_TEXTURE_MAX_ANISOTROPY_EXT,
                    maxAnisotropy
                )
            }

            GlUtil.checkGlError("uploadTextureOnGlThread")
            textureId = newId
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun trackFps() {
        val now = System.nanoTime()
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = now
            fpsFrameCount = 1
            return
        }
        fpsFrameCount++
        val elapsedNs = now - fpsWindowStartNs
        if (elapsedNs >= FPS_WINDOW_NS) {
            val fps = ((fpsFrameCount * NS_PER_SECOND) / elapsedNs).toInt().coerceAtLeast(1)
            fpsWindowStartNs = now
            fpsFrameCount = 0
            onFpsUpdated(fps)
        }
    }
}
