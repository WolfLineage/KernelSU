/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.component

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.vorthas.yusu.wallpaper.surface.SurfaceId
import com.vorthas.yusu.wallpaper.surface.surfaceAspect

/**
 * Shared image-upload flow for a card surface, used by both the wallpaper settings page and
 * surface customization dialogs.
 *
 * Set [request] to the surface being edited to start it: the photo picker opens, then a dialog
 * lets the user crop the picture to the card's exact bounds or use it as is. [onPicked] receives
 * the final image; the caller must keep [request] set until then.
 */
@Composable
fun SurfaceImagePickerHost(
    request: SurfaceId?,
    onDismissRequest: () -> Unit,
    onPicked: (SurfaceId, Uri) -> Unit,
) {
    val id = request
    ImageCropPickerHost(
        trigger = id?.value,
        aspect = remember(id) { id?.let { surfaceAspect(it) } ?: 1f },
        onDismissRequest = onDismissRequest,
        onPicked = { uri -> id?.let { onPicked(it, uri) } },
    )
}
