package app.spherecam.ui.capture

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import app.spherecam.camera.Camera2Controller
import app.spherecam.core.camera.CameraGeometry
import app.spherecam.core.camera.CoverFitMath
import app.spherecam.core.camera.PixelSize
import kotlin.math.roundToInt

/**
 * Portrait-locked Camera2 preview hosting a [TextureView] sized and centered via [CoverFitMath.coverFit]
 * so the visible crop matches the guided-capture projection math of [OverlayProjection].
 */
@Composable
fun CameraPreview(
    controller: Camera2Controller,
    previewSize: PixelSize,
    sensorOrientation: Int,
    modifier: Modifier = Modifier
) {
    CameraPreview(
        onSurfaceChanged = controller::setPreviewSurface,
        previewSize = previewSize,
        sensorOrientation = sensorOrientation,
        modifier = modifier
    )
}

@Composable
fun CameraPreview(
    onSurfaceChanged: (Surface?) -> Unit,
    previewSize: PixelSize,
    sensorOrientation: Int,
    modifier: Modifier = Modifier
) {
    val portraitContentSize = remember(previewSize, sensorOrientation) {
        CameraGeometry.previewContentSizePortrait(
            previewW = previewSize.width,
            previewH = previewSize.height,
            sensorOrientation = sensorOrientation
        )
    }

    val currentOnSurfaceChanged by rememberUpdatedState(onSurfaceChanged)
    var activeSurface by remember { mutableStateOf<Surface?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            currentOnSurfaceChanged(null)
            activeSurface?.release()
            activeSurface = null
        }
    }

    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                                activeSurface?.release()
                                val created = Surface(surfaceTexture)
                                activeSurface = created
                                currentOnSurfaceChanged(created)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                            }

                            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                                currentOnSurfaceChanged(null)
                                activeSurface?.release()
                                activeSurface = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                        }
                    }
                },
                update = { textureView ->
                    textureView.surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
                }
            )
        }
    ) { measurables, constraints ->
        val viewW = constraints.maxWidth.coerceAtLeast(1)
        val viewH = constraints.maxHeight.coerceAtLeast(1)
        val fit = CoverFitMath.coverFit(
            viewW = viewW.toFloat(),
            viewH = viewH.toFloat(),
            contentW = portraitContentSize.width.toFloat(),
            contentH = portraitContentSize.height.toFloat()
        )
        val childW = fit.width.roundToInt().coerceAtLeast(1)
        val childH = fit.height.roundToInt().coerceAtLeast(1)
        val placeables = measurables.map { measurable ->
            measurable.measure(Constraints.fixed(childW, childH))
        }
        val offsetX = fit.offsetX.roundToInt()
        val offsetY = fit.offsetY.roundToInt()
        layout(viewW, viewH) {
            placeables.forEach { it.place(offsetX, offsetY) }
        }
    }
}
