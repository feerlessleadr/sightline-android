package com.feerlessleadr.sightline.ui

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.fillMaxSize
import com.feerlessleadr.sightline.video.GroupTileRenderer

/**
 * One tile's part of the shared live picture: a TextureView that scrolls with the tile (so the video can never
 * trail its border), filled by [renderer] from the single decoded group picture.
 */
@Composable
internal fun GroupTileVideo(
    renderer: GroupTileRenderer,
    id: String,
    src: FloatArray,
    letterbox: Boolean,
    draw: Boolean,
    sample: Boolean,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    SideEffect { renderer.setTile(id, src, letterbox, draw, sample) }
    DisposableEffect(renderer, id) { onDispose { renderer.removeTile(id) } }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        renderer.attachTile(id, st)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        renderer.attachTile(id, st) // a new size: re-create the window surface for it
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        renderer.detachSurface(id, st)
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
    )
}
