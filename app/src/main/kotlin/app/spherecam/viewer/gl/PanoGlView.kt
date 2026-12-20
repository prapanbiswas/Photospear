package app.spherecam.viewer.gl

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import app.spherecam.viewer.RenderSnapshot
import kotlin.math.PI

// OpenGL ES 3.0 requirement bitmask (0x30000).
private const val GLES_3_0_REQ = 0x00030000
private const val RGBA_CHANNEL_BITS = 8
private const val ZERO_DEPTH_BITS = 0
private const val ZERO_STENCIL_BITS = 0
private const val DEG_TO_RAD = (PI / 180.0).toFloat()

@SuppressLint("ViewConstructor")
class PanoGlView(
    context: Context,
    private val onTouchInput: (MotionEvent) -> Boolean,
    private val onViewportHeightChanged: (Int) -> Unit,
    private val onSurfaceReady: (maxTextureSize: Int) -> Unit,
    private val onRendererError: (String) -> Unit,
    private val onFpsUpdated: (Int) -> Unit
) : GLSurfaceView(context) {

    private val renderer: PanoRenderer
    private val supportsEs3: Boolean

    init {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val glEsVersion = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        supportsEs3 = glEsVersion >= GLES_3_0_REQ

        renderer = PanoRenderer(
            onSurfaceReady = { maxTex -> post { onSurfaceReady(maxTex) } },
            onError = { msg -> post { onRendererError(msg) } },
            onFpsUpdated = { fps -> post { onFpsUpdated(fps) } }
        )

        if (!supportsEs3) {
            post { onRendererError("OpenGL ES 3.0 is not supported on this device") }
        } else {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(
                RGBA_CHANNEL_BITS,
                RGBA_CHANNEL_BITS,
                RGBA_CHANNEL_BITS,
                RGBA_CHANNEL_BITS,
                ZERO_DEPTH_BITS,
                ZERO_STENCIL_BITS
            )
            preserveEGLContextOnPause = false
            setRenderer(renderer)
            renderMode = RENDERMODE_WHEN_DIRTY
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0) {
            onViewportHeightChanged(h)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return onTouchInput(event) || super.onTouchEvent(event)
    }

    fun updateRenderSnapshot(snapshot: RenderSnapshot) {
        renderer.viewParams = ViewParams(
            viewMatrix = snapshot.viewMatrix,
            fovYRad = snapshot.fovYDeg * DEG_TO_RAD,
            projectionId = snapshot.projection.uniformId,
            cropOriginU = snapshot.cropOriginU,
            cropOriginV = snapshot.cropOriginV,
            cropScaleU = snapshot.cropScaleU,
            cropScaleV = snapshot.cropScaleV
        )
        if (supportsEs3) {
            requestRender()
        }
    }

    fun uploadTexture(bitmap: Bitmap, wrapHorizontalRepeat: Boolean) {
        if (!supportsEs3) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return
        }
        queueEvent {
            renderer.uploadTextureOnGlThread(bitmap, wrapHorizontalRepeat)
            requestRender()
        }
    }

    override fun onPause() {
        if (supportsEs3) {
            super.onPause()
        }
    }

    override fun onResume() {
        if (supportsEs3) {
            super.onResume()
        }
    }
}
