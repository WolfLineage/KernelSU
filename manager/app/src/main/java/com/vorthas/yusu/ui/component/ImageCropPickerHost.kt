/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.component

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.scale
import com.vorthas.yusu.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_CROP_SIDE = 2560
private const val MAX_SOURCE_SIDE = 4096

/**
 * The single image-upload flow every caller shares: pick a picture, then crop it to [aspect] or use
 * it as is.
 *
 * Set [trigger] to a non-null value to start it; the photo picker opens, then a dialog offers the
 * crop-or-direct choice. Cropping runs in-app through [SurfaceCropDialog], never through the
 * platform `com.android.camera.action.CROP` intent, so the result is always written to a file the
 * app can read back and the framing matches exactly what the target will show. [onPicked] receives
 * the final image and the caller clears [trigger] once it is handled; a new [trigger] value restarts
 * the flow from a clean state. [aspect] is width / height.
 */
@Composable
fun ImageCropPickerHost(
    trigger: Any?,
    aspect: Float,
    onDismissRequest: () -> Unit,
    onPicked: (Uri) -> Unit,
    lossless: Boolean = false,
) {
    var picked by rememberSaveable(trigger) { mutableStateOf<Uri?>(null) }
    var cropping by rememberSaveable(trigger) { mutableStateOf(false) }
    var launched by rememberSaveable(trigger) { mutableStateOf(false) }

    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (trigger != null) {
            if (uri != null) picked = uri else onDismissRequest()
        }
    }

    if (trigger == null) return
    LaunchedEffect(trigger) {
        if (!launched && picked == null) {
            launched = true
            pickLauncher.launch("image/*")
        }
    }

    val target = picked ?: return
    if (cropping) {
        SurfaceCropDialog(
            source = target,
            aspect = aspect,
            onDismiss = { cropping = false },
            onCropped = onPicked,
            lossless = lossless,
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.wallpaper_crop_title)) },
        text = { Text(stringResource(R.string.wallpaper_crop_message)) },
        dismissButton = {
            TextButton(onClick = { onPicked(target) }) {
                Text(stringResource(R.string.wallpaper_crop_direct))
            }
        },
        confirmButton = {
            TextButton(onClick = { cropping = true }) {
                Text(stringResource(R.string.wallpaper_crop_confirm))
            }
        },
    )
}

/** A single transformed preview; the same geometry maps the frame back to source pixels. */
@Composable
fun SurfaceCropDialog(
    source: Uri,
    aspect: Float,
    onDismiss: () -> Unit,
    onCropped: (Uri) -> Unit,
    lossless: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(source) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(source) { mutableStateOf(true) }
    var saving by remember(source) { mutableStateOf(false) }
    var failed by remember(source) { mutableStateOf(false) }

    LaunchedEffect(source) {
        bitmap = withContext(Dispatchers.IO) { decodeSource(context, source) }
        loading = false
        failed = bitmap == null
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val image = bitmap
            if (loading) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (image != null) {
                SurfaceCropEditor(
                    bitmap = image,
                    aspect = aspect,
                    saving = saving,
                    failed = failed,
                    onCancel = onDismiss,
                    onCropped = { region ->
                        if (!saving) {
                            saving = true
                            failed = false
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    writeCropped(context, image, region, source, lossless)
                                }
                                saving = false
                                if (result != null) onCropped(result) else failed = true
                            }
                        }
                    },
                )
            } else {
                Text(
                    stringResource(R.string.wallpaper_save_failed),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.BottomCenter)) {
                    Text(stringResource(android.R.string.cancel), color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun SurfaceCropEditor(
    bitmap: Bitmap,
    aspect: Float,
    saving: Boolean,
    failed: Boolean,
    onCancel: () -> Unit,
    onCropped: (CropRegion) -> Unit,
) {
    val density = LocalDensity.current
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val buttonBarHeight = 72.dp
        val areaWidth = with(density) { maxWidth.toPx() }
        val areaHeight = with(density) { (maxHeight - buttonBarHeight).toPx() }
        if (areaWidth <= 0f || areaHeight <= 0f) return@BoxWithConstraints
        val geometry = remember(bitmap, aspect, areaWidth, areaHeight) {
            CropGeometry(bitmap.width, bitmap.height, areaWidth, areaHeight, aspect)
        }
        var zoom by remember(geometry) { mutableFloatStateOf(1f) }
        var offset by remember(geometry) { mutableStateOf(Offset.Zero) }

        Canvas(
            Modifier
                .fillMaxSize()
                .padding(bottom = buttonBarHeight)
                .clipToBounds()
                .pointerInput(geometry, saving) {
                    if (!saving) {
                        detectTransformGestures { _, pan, scale, _ ->
                            val nextZoom = (zoom * scale).coerceIn(1f, 6f)
                            offset = Offset(
                                geometry.clampX(offset.x + pan.x, nextZoom),
                                geometry.clampY(offset.y + pan.y, nextZoom),
                            )
                            zoom = nextZoom
                        }
                    }
                },
        ) {
            withTransform({
                translate(size.width / 2f + offset.x, size.height / 2f + offset.y)
                scale(geometry.fitScale * zoom, geometry.fitScale * zoom, pivot = Offset.Zero)
            }) {
                drawImage(image, topLeft = Offset(-bitmap.width / 2f, -bitmap.height / 2f))
            }
            val left = geometry.windowLeft
            val top = geometry.windowTop
            val width = geometry.windowWidth
            val height = geometry.windowHeight
            val scrim = Color.Black.copy(alpha = 0.6f)
            drawRect(scrim, size = Size(size.width, top))
            drawRect(
                scrim,
                Offset(0f, top + height),
                Size(size.width, (size.height - top - height).coerceAtLeast(0f)),
            )
            drawRect(scrim, Offset(0f, top), Size(left, height))
            drawRect(
                scrim,
                Offset(left + width, top),
                Size((size.width - left - width).coerceAtLeast(0f), height),
            )
            drawRect(Color.White, Offset(left, top), Size(width, height), style = Stroke(2.dp.toPx()))
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel, enabled = !saving) {
                Text(stringResource(android.R.string.cancel), color = Color.White)
            }
            if (saving) CircularProgressIndicator()
            if (failed) {
                Text(
                    stringResource(R.string.wallpaper_save_failed),
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
            }
            TextButton(
                enabled = !saving,
                onClick = { onCropped(geometry.crop(zoom, offset.x, offset.y)) },
            ) {
                Text(stringResource(android.R.string.ok), color = Color.White)
            }
        }
    }
}

/** Shared pixel geometry for both the preview and the exported bitmap. */
internal class CropGeometry(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val areaWidth: Float,
    val areaHeight: Float,
    aspect: Float,
) {
    init {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(areaWidth.isFinite() && areaWidth > 0f)
        require(areaHeight.isFinite() && areaHeight > 0f)
        require(aspect.isFinite() && aspect > 0f)
    }

    val fitScale = min(areaWidth / sourceWidth, areaHeight / sourceHeight)
    val displayWidth = sourceWidth * fitScale
    val displayHeight = sourceHeight * fitScale
    val windowWidth = min(displayWidth, displayHeight * aspect)
    val windowHeight = windowWidth / aspect
    val windowLeft = (areaWidth - windowWidth) / 2f
    val windowTop = (areaHeight - windowHeight) / 2f

    fun clampX(offset: Float, zoom: Float): Float {
        val limit = ((displayWidth * zoom - windowWidth) / 2f).coerceAtLeast(0f)
        return offset.coerceIn(-limit, limit)
    }

    fun clampY(offset: Float, zoom: Float): Float {
        val limit = ((displayHeight * zoom - windowHeight) / 2f).coerceAtLeast(0f)
        return offset.coerceIn(-limit, limit)
    }

    fun crop(zoom: Float, offsetX: Float, offsetY: Float): CropRegion {
        require(zoom.isFinite() && zoom >= 1f)
        val scale = fitScale * zoom
        val width = (windowWidth / scale).roundToInt().coerceIn(1, sourceWidth)
        val height = (windowHeight / scale).roundToInt().coerceIn(1, sourceHeight)
        val left = (sourceWidth / 2f - (windowWidth / 2f + clampX(offsetX, zoom)) / scale)
            .roundToInt()
            .coerceIn(0, sourceWidth - width)
        val top = (sourceHeight / 2f - (windowHeight / 2f + clampY(offsetY, zoom)) / scale)
            .roundToInt()
            .coerceIn(0, sourceHeight - height)
        return CropRegion(left, top, width, height)
    }
}

internal data class CropRegion(val left: Int, val top: Int, val width: Int, val height: Int)

/** Sampled on a grid: a cutout has large see-through areas, so a fraction of the cost answers it. */
private fun hasTransparentPixel(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha()) return false
    val stepX = (bitmap.width / 64).coerceAtLeast(1)
    val stepY = (bitmap.height / 64).coerceAtLeast(1)
    var y = 0
    while (y < bitmap.height) {
        var x = 0
        while (x < bitmap.width) {
            if ((bitmap.getPixel(x, y) ushr 24) != 0xFF) return true
            x += stepX
        }
        y += stepY
    }
    return false
}

private fun decodeSource(context: Context, uri: Uri): Bitmap? = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val longest = max(info.size.width, info.size.height)
            if (longest > MAX_SOURCE_SIDE) {
                decoder.setTargetSampleSize((longest + MAX_SOURCE_SIDE - 1) / MAX_SOURCE_SIDE)
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = max(bounds.outWidth, bounds.outHeight)
        val sample = if (longest > MAX_SOURCE_SIDE) (longest + MAX_SOURCE_SIDE - 1) / MAX_SOURCE_SIDE else 1
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

private fun writeCropped(
    context: Context,
    source: Bitmap,
    region: CropRegion,
    original: Uri,
    lossless: Boolean,
): Uri? {
    if (region.left == 0 && region.top == 0 &&
        region.width == source.width && region.height == source.height
    ) {
        return original
    }
    var cropped: Bitmap? = null
    var output: Bitmap? = null
    var file: File? = null
    try {
        cropped = Bitmap.createBitmap(source, region.left, region.top, region.width, region.height)
        val longest = max(cropped.width, cropped.height)
        output = if (longest > MAX_CROP_SIDE) {
            val ratio = MAX_CROP_SIDE.toFloat() / longest
            cropped.scale(
                (cropped.width * ratio).roundToInt().coerceAtLeast(1),
                (cropped.height * ratio).roundToInt().coerceAtLeast(1),
            )
        } else {
            cropped
        }
        val directory = File(context.cacheDir, "surface_crop_cache").apply { mkdirs() }
        val encodeLosslessly = lossless || hasTransparentPixel(output)
        file = File.createTempFile("cropped_", if (encodeLosslessly) ".png" else ".jpg", directory)
        file.outputStream().use {
            val written = if (encodeLosslessly) {
                output.compress(Bitmap.CompressFormat.PNG, 100, it)
            } else {
                output.compress(Bitmap.CompressFormat.JPEG, 92, it)
            }
            check(written)
        }
        return Uri.fromFile(file)
    } catch (e: CancellationException) {
        file?.delete()
        throw e
    } catch (_: Exception) {
        file?.delete()
        return null
    } finally {
        if (output !== source && output !== cropped) output?.recycle()
        if (cropped !== source) cropped?.recycle()
    }
}
