package com.kaii.bphotos.helpers.editing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastMap
import androidx.compose.ui.util.fastMapNotNull
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Crop
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.kaii.lavender.snackbars.LavenderSnackbarController
import com.kaii.lavender.snackbars.LavenderSnackbarEvents
import com.kaii.bphotos.R
import com.kaii.bphotos.helpers.getDateTakenForMedia
import com.kaii.bphotos.helpers.getParentFromPath
import com.kaii.bphotos.helpers.permanentlyDeletePhotoList
import com.kaii.bphotos.helpers.setDateTakenForMedia
import com.kaii.bphotos.helpers.toBasePath
import com.kaii.bphotos.mediastore.MediaStoreData
import com.kaii.bphotos.mediastore.MediaType
import com.kaii.bphotos.mediastore.copyMedia
import com.kaii.bphotos.mediastore.getUriFromAbsolutePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

private const val TAG = "com.kaii.bphotos.helpers.editing.FileHandling"

/** return the id of the newly created video, or -1 if an error occurs */
@OptIn(UnstableApi::class)
suspend fun saveVideo(
    context: Context,
    modifications: List<VideoModification>,
    videoEditingState: VideoEditingState,
    basicVideoData: BasicVideoData,
    uri: Uri,
    absolutePath: String,
    overwrite: Boolean,
    containerDimens: Size,
    canvasSize: Size,
    textMeasurer: TextMeasurer,
    isFromOpenWithView: Boolean,
    onFailure: () -> Unit
): Long = withContext(Dispatchers.Main) {
    // 100 * 2 for each of the transformer.start's, and 40 for the copying
    val totalPercentage = 120f * 2
    val percentage = mutableFloatStateOf(0f)
    val progressHolder = ProgressHolder()
    val body = mutableStateOf(context.resources.getString(R.string.editing_export_video_loading_body, 0, 3))

    LavenderSnackbarController.pushEvent(
        LavenderSnackbarEvents.ProgressEvent(
            message = context.resources.getString(R.string.editing_export_video_loading),
            body = body,
            icon = R.drawable.videocam,
            percentage = percentage
        )
    )

    val trimPositions = (modifications.lastOrNull {
        it is VideoModification.Trim
    } ?: VideoModification.Trim(start = 0f, end = 0f)) as VideoModification.Trim

    val hasValidTrim = trimPositions.end > trimPositions.start && trimPositions.end > 0f
    val mediaItemBuilder = MediaItem.Builder()
        .setUri(uri)
    if (hasValidTrim) {
        mediaItemBuilder.setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs((trimPositions.start * 1000f).toLong().coerceAtLeast(0L))
                .setEndPositionMs((trimPositions.end * 1000f).toLong())
                .build()
        )
    }
    val modList = mutableListOf<Effect>()

    if (videoEditingState.rotation != 0f) {
        modList.add(
            ScaleAndRotateTransformation.Builder()
                .setRotationDegrees(-videoEditingState.rotation)
                .build()
        )
    }

    val filter = modifications.lastOrNull {
        it is VideoModification.Filter
    } as? VideoModification.Filter

    if (filter != null) {
        modList.add(
            filter.type.toEffect()
        )
    }

    val mediaItem = mediaItemBuilder.build()

    val audioEffectList = mutableListOf<AudioProcessor>()

    if (basicVideoData.audioChannelCount > 0) {
        val minDb = -40f
        val maxDb = 0f
        val dbChange = minDb + (maxDb - minDb) * videoEditingState.volume
        val linearGain = 10f.pow(dbChange / 20f)

        Log.d(TAG, "Item has ${basicVideoData.audioChannelCount} audio channels.")

        if (kotlin.math.abs(linearGain - 1f) > 0.01f) {
            try {
                val audioProcessor = ChannelMixingAudioProcessor()
                audioProcessor.putChannelMixingMatrix(
                    ChannelMixingMatrix.createForConstantGain(
                        basicVideoData.audioChannelCount,
                        basicVideoData.audioChannelCount
                    ).scaleBy(linearGain)
                )
                audioEffectList.add(audioProcessor)
            } catch (e: Throwable) {
                Log.e(TAG, "Skipping audio gain, channel config unsupported", e)
            }
        }

        if (videoEditingState.speed != 1f) {
            modList.add(
                SpeedChangeEffect(videoEditingState.speed)
            )
            audioEffectList.add(SonicAudioProcessor().apply {
                setSpeed(videoEditingState.speed)
            })
        }
    } else {
        Log.d(TAG, "Video has no audio, skipping audio effects.")
        if (videoEditingState.speed != 1f) {
            modList.add(
                SpeedChangeEffect(videoEditingState.speed)
            )
        }
    }

    val ratio =
        if (containerDimens.width > 0f && containerDimens.height > 0f && basicVideoData.width > 0 && basicVideoData.height > 0) {
            max(
                basicVideoData.width / containerDimens.width,
                basicVideoData.height / containerDimens.height
            ).let { if (it.isFinite() && it > 0f) it else 1f }
        } else {
            1f
        }

    val overlayEffects = mutableListOf<BitmapOverlay>()
    val textOverlays =
        modifications.mapNotNull {
            it as? VideoModification.DrawingText
        }
    if (textOverlays.isNotEmpty()) {
        textOverlays.forEach { overlay ->
            overlayEffects.add(
                overlay.type.toEffect(
                    value = overlay,
                    timespan = overlay.timespan,
                    ratio = ratio,
                    context = context,
                    externalCanvasSize = canvasSize,
                    textMeasurer = textMeasurer
                )
            )
        }
    }

    val pathOverlays =
        modifications.mapNotNull {
            it as? VideoModification.DrawingPath
        }
    if (pathOverlays.isNotEmpty()) {
        pathOverlays.forEach { overlay ->
            val effect =
                if (overlay.type == DrawingItems.Pencil) {
                    overlay.type.toEffect(
                        value = overlay.path,
                        timespan = overlay.timespan,
                        ratio = ratio,
                        context = context,
                        externalCanvasSize = canvasSize,
                        textMeasurer = textMeasurer
                    )
                } else {
                    overlay.type.toEffect(
                        value = overlay.path,
                        timespan = overlay.timespan,
                        ratio = ratio,
                        context = context,
                        externalCanvasSize = canvasSize,
                        textMeasurer = textMeasurer
                    )
                }

            overlayEffects.add(effect)
        }
    }

    val bitmapOverlays =
        modifications.mapNotNull {
            it as? VideoModification.DrawingImage
        }

    if (bitmapOverlays.isNotEmpty()) {
        bitmapOverlays.forEach { overlay ->
            val effect =
                overlay.type.toEffect(
                    value = overlay,
                    timespan = overlay.timespan,
                    ratio = ratio,
                    context = context,
                    externalCanvasSize = canvasSize,
                    textMeasurer = textMeasurer
                )

            overlayEffects.add(effect)
        }
    }

    val overlayEffectsList = if (overlayEffects.isNotEmpty()) {
        listOf(
            OverlayEffect(
                overlayEffects.toList()
            )
        )
    } else {
        emptyList()
    }

    val editedMediaItem = EditedMediaItem.Builder(mediaItem)
        .setEffects(Effects(audioEffectList, modList + videoEditingState.effectList + overlayEffectsList))
        .build()

    val file = File(absolutePath)
    val originalUri = context.contentResolver.getUriFromAbsolutePath(absolutePath, MediaType.Video)

    val media = MediaStoreData(
        id = 0L,
        displayName = file.name,
        absolutePath = file.absolutePath,
        dateTaken = System.currentTimeMillis() / 1000,
        dateModified = System.currentTimeMillis() / 1000,
        type = MediaType.Video,
        mimeType = "video/mp4",
        uri = originalUri ?: uri,
        size = 0L
    )

    suspend fun fail(message: String? = null): Long {
        Log.e(TAG, "Video export failed: ${message ?: "unknown"}")
        percentage.floatValue = 1f
        LavenderSnackbarController.pushEvent(
            LavenderSnackbarEvents.MessageEvent(
                message = context.resources.getString(R.string.editing_failed),
                icon = R.drawable.broken_image,
                duration = SnackbarDuration.Short
            )
        )
        onFailure()
        return -1L
    }

    val tempFile = File(context.cacheDir, media.displayName)

    if (tempFile.exists()) tempFile.delete()
    if (tempFile.parentFile?.exists() != true) tempFile.parentFile?.mkdirs()
    withContext(Dispatchers.IO) {
        tempFile.createNewFile()
    }

    val resolvedBitrate = if (videoEditingState.bitrate <= 0) 1_200_000 else videoEditingState.bitrate
    fun buildTransformer(
        onDone: () -> Unit,
        onFail: (ExportException) -> Unit
    ): Transformer {
        return Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    super.onCompleted(composition, exportResult)
                    onDone()
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    super.onError(composition, exportResult, exportException)
                    Log.e(TAG, "Transformer error: ${exportException.message}")
                    exportException.printStackTrace()
                    onFail(exportException)
                }
            })
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(
                DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(resolvedBitrate)
                            .build()
                    )
                    .build()
            )
            .build()
    }

    var firstDone = false
    var firstError: ExportException? = null
    val firstTransformer = buildTransformer(
        onDone = { firstDone = true },
        onFail = { e -> firstError = e; firstDone = true }
    )

    val needsToneMap = overlayEffects.isNotEmpty()
    try {
        if (needsToneMap) {
            val sequence = EditedMediaItemSequence.withAudioAndVideoFrom(
                listOf(editedMediaItem)
            )
            val composition = Composition.Builder(sequence)
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                .build()
            firstTransformer.start(composition, tempFile.absolutePath)
        } else {
            firstTransformer.start(
                editedMediaItem,
                tempFile.absolutePath
            )
        }
    } catch (e: Throwable) {
        Log.e(TAG, "Failed to start video export", e)
        return@withContext fail(e.message)
    }

    while (!firstDone) {
        try {
            firstTransformer.getProgress(progressHolder)
        } catch (_: Throwable) {}
        percentage.floatValue = (progressHolder.progress / totalPercentage)

        body.value = context.resources.getString(R.string.editing_export_video_loading_body, 1, 3)

        delay(250)
    }
    delay(500)

    if (firstError != null) {
        tempFile.delete()
        return@withContext fail(firstError?.message)
    }

    modList.clear()

    val cropArea = modifications.lastOrNull {
        it is VideoModification.Crop
    } as? VideoModification.Crop

    val hasValidCrop = cropArea != null
        && !cropArea.left.isNaN() && !cropArea.right.isNaN() && !cropArea.top.isNaN() && !cropArea.bottom.isNaN()
        && containerDimens.width > 0f && containerDimens.height > 0f
        && cropArea.width > 0f && cropArea.height > 0f

    if (hasValidCrop) {
        val left = (cropArea.left / containerDimens.width).coerceIn(-1f, 1f)
        val right = (cropArea.right / containerDimens.width).coerceIn(-1f, 1f)
        val top = (cropArea.top / containerDimens.height).coerceIn(-1f, 1f)
        val bottom = (cropArea.bottom / containerDimens.height).coerceIn(-1f, 1f)

        if (right > left && bottom > top) {
            val normalizedLeft = (2f * left) - 1f
            val normalizedRight = (2f * right) - 1f
            val normalizedTop = -(2f * top) + 1f
            val normalizedBottom = -(2f * bottom) + 1f

            modList.add(
                Crop(
                    normalizedLeft,
                    normalizedRight,
                    normalizedBottom,
                    normalizedTop
                )
            )

            val widthPercent = right - left
            val heightPercent = bottom - top

            if (widthPercent > 0f && heightPercent > 0f && basicVideoData.width > 0 && basicVideoData.height > 0) {
                val newWidth = (basicVideoData.width * widthPercent).toInt()
                val newHeight = (basicVideoData.height * heightPercent).toInt()

                if (newWidth > 0 && newHeight > 0) {
                    modList.add(
                        Presentation.createForShortSide(if (newWidth > newHeight) newWidth else newHeight)
                    )
                }
            }
        }
    }

    if (!tempFile.exists() || tempFile.length() <= 0) {
        return@withContext fail("first pass produced no output")
    }

    val outputSourceFile: File
    if (modList.isEmpty()) {
        outputSourceFile = tempFile
        body.value = context.resources.getString(R.string.editing_export_video_loading_body, 2, 3)
        percentage.floatValue = 0.85f
    } else {
        val finalMediaItem = MediaItem.Builder()
            .setUri(tempFile.toUri())
            .build()

        val finalEditedMediaItem = EditedMediaItem.Builder(finalMediaItem)
            .setEffects(Effects(emptyList(), modList.toList()))
            .build()

        val tempFileCrop = File(context.cacheDir, "crop-${media.displayName}")
        if (tempFileCrop.exists()) tempFileCrop.delete()
        if (tempFileCrop.parentFile?.exists() != true) tempFileCrop.parentFile?.mkdirs()
        withContext(Dispatchers.IO) {
            tempFileCrop.createNewFile()
        }

        var secondDone = false
        var secondError: ExportException? = null
        val secondTransformer = buildTransformer(
            onDone = { secondDone = true },
            onFail = { e -> secondError = e; secondDone = true }
        )

        try {
            secondTransformer.start(
                finalEditedMediaItem,
                tempFileCrop.absolutePath
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start crop pass", e)
            return@withContext fail(e.message)
        }

        while (!secondDone) {
            try {
                secondTransformer.getProgress(progressHolder)
            } catch (_: Throwable) {}
            percentage.floatValue = (100f / 240f) + (progressHolder.progress / totalPercentage)

            if (percentage.floatValue >= 0.5f) {
                body.value = context.resources.getString(R.string.editing_export_video_loading_body, 2, 3)
            }

            delay(250)
        }
        delay(500)

        if (secondError != null) {
            tempFileCrop.delete()
            return@withContext fail(secondError?.message)
        }

        if (!tempFileCrop.exists() || tempFileCrop.length() <= 0) {
            return@withContext fail("crop pass produced no output")
        }

        tempFile.delete()
        outputSourceFile = tempFileCrop
    }

    if (overwrite && originalUri != null) {
        permanentlyDeletePhotoList(
            context = context,
            list = listOf(
                originalUri
            )
        )
    }

    val editedDisplayName = outputSourceFile.name.replaceFirst("crop-", "")
    val newUri = context.contentResolver.copyMedia(
        context = context,
        media = MediaStoreData(
            id = 0L,
            uri = outputSourceFile.toUri(),
            absolutePath = outputSourceFile.absolutePath,
            displayName = editedDisplayName,
            dateTaken = System.currentTimeMillis() / 1000,
            dateModified = System.currentTimeMillis() / 1000,
            mimeType = "video/mp4",
            type = MediaType.Video,
            size = outputSourceFile.length()
        ),
        basePath = absolutePath.toBasePath(),
        destination = absolutePath.getParentFromPath(),
        currentVolumes = MediaStore.getExternalVolumeNames(context),
        overwriteDate = false,
        overrideDisplayName = editedDisplayName
    )

    if (newUri == null) {
        return@withContext fail("copy to gallery failed")
    }

    try {
        if (outputSourceFile.exists()) outputSourceFile.delete()
        if (tempFile.exists() && tempFile != outputSourceFile) tempFile.delete()
        val leftoverCrop = File(context.cacheDir, "crop-${media.displayName}")
        if (leftoverCrop.exists() && leftoverCrop != outputSourceFile) leftoverCrop.delete()
    } catch (_: Throwable) {}

    body.value = context.resources.getString(R.string.editing_export_video_loading_body, 3, 3)
    percentage.floatValue = 1f

    return@withContext newUri.lastPathSegment?.toLongOrNull() ?: -1L
}

/** return the id of the newly created image, or -1 if an error occurs */
suspend fun saveImage(
    context: Context,
    image: ImageBitmap,
    absolutePath: String,
    containerDimens: Size,
    drawingPaintState: DrawingPaintState,
    imageEditingState: ImageEditingState,
    modifications: List<ImageModification>,
    textMeasurer: TextMeasurer,
    actualLeft: Float,
    actualTop: Float,
    overwrite: Boolean,
    isFromOpenWithView: Boolean
): Long {
    val isLoading = mutableStateOf(true)

    LavenderSnackbarController.pushEvent(
        LavenderSnackbarEvents.LoadingEvent(
            message = context.resources.getString(R.string.editing_saving),
            icon = R.drawable.image_arrow_up,
            isLoading = isLoading
        )
    )

    val images = drawingPaintState.modifications
        .fastMapNotNull { mod ->
            mod as? SharedModification.DrawingImage
        }
        .fastMap { mod ->
            context.contentResolver.openInputStream(mod.image.bitmapUri).use { inputStream ->
                Pair(mod.image.bitmapUri, BitmapFactory.decodeStream(inputStream).asImageBitmap())
            }
        }

    val bitmap = image.asAndroidBitmap()
        .copy(Bitmap.Config.ARGB_8888, true)
        .asImageBitmap()

    val adjustmentCanvas = Canvas(bitmap)
    val mods = modifications + drawingPaintState.modifications
    val sorted = mods.sortedBy { mod ->
        if (mod is ImageModification.Adjustment) {
            MediaAdjustments.entries.indexOf(mod.type)
        } else {
            MediaAdjustments.entries.size + 1
        }
    }

    val drawScope = CanvasDrawScope()
    sorted.forEach { mod ->
        drawScope.draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = adjustmentCanvas,
            size = Size(
                width = bitmap.width.toFloat(),
                height = bitmap.height.toFloat()
            )
        ) {
            if (mod is ImageModification.Filter) {
                drawImage(
                    image = bitmap,
                    colorFilter = ColorFilter.colorMatrix(mod.type.matrix)
                )
            } else if (mod is ImageModification.Adjustment) {
                drawImage(
                    image = bitmap,
                    colorFilter = ColorFilter.colorMatrix(ColorMatrix(mod.type.getMatrix(mod.value)))
                )
            }
        }
    }

    val canvas = Canvas(bitmap)

    val ratio =
        max(
            image.width.toFloat() / containerDimens.width,
            image.height.toFloat() / containerDimens.height
        )

    val translateX = -(actualLeft * ratio)
    val translateY = -(actualTop * ratio)

    drawScope.draw(
        density = Density(1f),
        layoutDirection = LayoutDirection.Ltr,
        canvas = canvas,
        size = Size(
            width = bitmap.width.toFloat(),
            height = bitmap.height.toFloat()
        )
    ) {
        translate(left = translateX, top = translateY) {
            scale(scale = ratio, pivot = Offset.Zero) {
                drawingPaintState.modifications.forEach { modification ->
                    when (modification) {
                        is SharedModification.DrawingPath -> {
                            val path = modification.path

                            drawPath(
                                path = path.path,
                                style = Stroke(
                                    width = path.paint.strokeWidth,
                                    cap = path.paint.strokeCap,
                                    join = path.paint.strokeJoin,
                                    miter = path.paint.strokeMiterLimit,
                                    pathEffect = path.paint.pathEffect
                                ),
                                blendMode = path.paint.blendMode,
                                color = path.paint.color,
                                alpha = path.paint.alpha
                            )
                        }

                        is SharedModification.DrawingText -> {
                            val text = modification.text

                            rotate(text.rotation, text.position + text.size.toOffset() / 2f) {
                                translate(text.position.x, text.position.y) {
                                    val textLayout = textMeasurer.measure(
                                        text = text.text,
                                        style = DrawableText.Styles.Default.copy(
                                            color = text.paint.color,
                                            fontSize = text.paint.strokeWidth.sp
                                        ),
                                        softWrap = false
                                    )

                                    drawText(
                                        textLayoutResult = textLayout,
                                        blendMode = text.paint.blendMode
                                    )
                                }
                            }
                        }

                        is SharedModification.DrawingImage -> {
                            val image = modification.image

                            rotate(image.rotation, image.position + image.size.toOffset() / 2f) {
                                translate(image.position.x, image.position.y) {
                                    drawImage(
                                        image = images.firstOrNull { it.first == image.bitmapUri }?.second ?: ImageBitmap(512, 512),
                                        dstSize = image.size,
                                        filterQuality = FilterQuality.Medium,
                                        blendMode = image.paint.blendMode
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val crop =
        imageEditingState.modificationList.lastOrNull {
            it is ImageModification.Crop
        } as? ImageModification.Crop ?: ImageModification.Crop(0f, 0f, 0f, 0f)

    val left = (crop.left / containerDimens.width)
    val top = (crop.top / containerDimens.height)
    val width = (crop.width / containerDimens.width)
    val height = (crop.height / containerDimens.height)

    val cropped = Bitmap
        .createBitmap(
            bitmap.asAndroidBitmap(),
            (left * bitmap.width).roundToInt(),
            (top * bitmap.height).roundToInt(),
            (width * bitmap.width).roundToInt(),
            (height * bitmap.height).roundToInt(),
            Matrix().apply {
                postRotate(imageEditingState.rotation)
            },
            true
        )
        .scale(
            if (imageEditingState.rotation % 180f == 0f) imageEditingState.resolution.width else imageEditingState.resolution.height,
            if (imageEditingState.rotation % 180f == 0f) imageEditingState.resolution.height else imageEditingState.resolution.width
        )

    Log.d(TAG, "Image crop left ${left * bitmap.width} and width ${width * bitmap.width}")

    val file = File(absolutePath)
    val uri = context.contentResolver.getUriFromAbsolutePath(absolutePath, MediaType.Image)

    if (uri == null) {
        isLoading.value = false

        LavenderSnackbarController.pushEvent(
            LavenderSnackbarEvents.MessageEvent(
                message = context.resources.getString(R.string.editing_failed),
                icon = R.drawable.broken_image,
                duration = SnackbarDuration.Short
            )
        )

        return -1L
    }

    val media = MediaStoreData(
        displayName = file.name,
        absolutePath = file.absolutePath,
        dateTaken = getDateTakenForMedia(absolutePath = absolutePath),
        dateModified = System.currentTimeMillis() / 1000,
        type = MediaType.Image,
        mimeType = "image/png",
        uri = uri,
        size = 0L,
        id = 0L
    )

    val newUri =
        if (!overwrite && !isFromOpenWithView) {
            // copies the original, edited bytes are written over it below via openOutputStream
            context.contentResolver.copyMedia(
                context = context,
                media = media,
                destination = absolutePath.getParentFromPath(),
                basePath = absolutePath.toBasePath(),
                currentVolumes = MediaStore.getExternalVolumeNames(context),
                overwriteDate = false,
                overrideDisplayName = file.name.removeSuffix(file.extension) + "png"
            )
        } else {
            uri
        }

    if (newUri == null) {
        isLoading.value = false

        LavenderSnackbarController.pushEvent(
            LavenderSnackbarEvents.MessageEvent(
                message = context.resources.getString(R.string.editing_failed),
                icon = R.drawable.broken_image,
                duration = SnackbarDuration.Short
            )
        )

        return -1L
    }

    val wroteData = context.contentResolver.openOutputStream(newUri)?.use { outputStream ->
        cropped.compress(
            Bitmap.CompressFormat.PNG,
            100,
            outputStream
        )
    } != null

    context.contentResolver.setDateForMedia(
        uri = newUri,
        type = media.type,
        dateTaken = if (overwrite) media.dateTaken * 1000 else System.currentTimeMillis(),
        overwriteLastModified = false
    )

    if (wroteData) {
        isLoading.value = false
    } else {
        LavenderSnackbarController.pushEvent(
            LavenderSnackbarEvents.MessageEvent(
                message = context.resources.getString(R.string.editing_failed),
                icon = R.drawable.broken_image,
                duration = SnackbarDuration.Short
            )
        )
    }

    return newUri.lastPathSegment?.toLongOrNull() ?: -1L
}

/** @param dateTaken in seconds since epoch */
private fun android.content.ContentResolver.setDateForMedia(
    uri: Uri,
    type: MediaType,
    dateTaken: Long,
    overwriteLastModified: Boolean = true
) {
    try {
        if (type == MediaType.Image) {
            getAbsolutePathFromUri(uri)?.let { path ->
                setDateTakenForMedia(path, dateTaken)
            }
        }

        if (overwriteLastModified) {
            getAbsolutePathFromUri(uri)?.let {
                File(it).setLastModified(dateTaken * 1000)
            }
        }

        update(
            uri,
            ContentValues().apply {
                put(MediaColumns.DATE_ADDED, dateTaken)
                put(MediaColumns.DATE_TAKEN, dateTaken * 1000)

                if (overwriteLastModified) put(MediaColumns.DATE_MODIFIED, dateTaken)
            },
            null
        )
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()
    }
}

private fun android.content.ContentResolver.getAbsolutePathFromUri(uri: Uri): String? {
    query(uri, arrayOf(MediaColumns.DATA), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            return cursor.getString(cursor.getColumnIndexOrThrow(MediaColumns.DATA))
        }
    }

    return null
}
