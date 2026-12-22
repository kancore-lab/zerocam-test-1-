package com.example.rawcamera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LensMode(val label: String, val targetZoom: Float, val isFront: Boolean = false) {
    ULTRA("0.6X", 0.6f),
    WIDE("1X", 1.0f),
    TELE("2X", 2.0f),
    FRONT("FRONT", 1.0f, isFront = true)
}

private enum class FrameFormat(val label: String, val ratio: Float, val exifTag: String) {
    R_4_3("4/3", 4f / 3f, "4_3"),
    R_16_9("16/9", 16f / 9f, "16_9"),
    R_3_2("3/2", 3f / 2f, "3_2"),
    R_1_1("1/1", 1f, "1_1")
}

private val BgDark = Color(0xFF101112)
private val PanelDark = Color(0xFF1A1B1C)
private val BorderSubtle = Color(0xFF2E3032)
private val TextPrimary = Color(0xFFE6E7E8)
private val TextMuted = Color(0xFF8C9094)

class MainActivity : ComponentActivity() {

    private var hasPermission by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasPermission = granted
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        hasPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(BgDark)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                if (hasPermission) {
                    ReferenceCameraScreen()
                } else {
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier.align(Alignment.Center)
                    ) {
                        Text("Разрешить камеру")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalCamera2Interop::class)
private fun findPhysicalCameraSelector(
    provider: ProcessCameraProvider,
    mode: LensMode
): CameraSelector {
    if (mode.isFront) return CameraSelector.DEFAULT_FRONT_CAMERA

    val backInfos = provider.availableCameraInfos.filter {
        it.lensFacing == CameraSelector.LENS_FACING_BACK
    }
    if (backInfos.isEmpty()) return CameraSelector.DEFAULT_BACK_CAMERA

    val matchedId = backInfos.firstOrNull { info ->
        val c2 = Camera2CameraInfo.from(info)
        val focals = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?: return@firstOrNull false
        val minFocal = focals.minOrNull() ?: return@firstOrNull false
        val maxFocal = focals.maxOrNull() ?: return@firstOrNull false
        when (mode) {
            LensMode.ULTRA -> minFocal < 2.2f
            LensMode.TELE -> maxFocal > 6.0f
            else -> false
        }
    }?.let { Camera2CameraInfo.from(it).cameraId }

    return if (matchedId != null) {
        CameraSelector.Builder()
            .addCameraFilter { infos ->
                infos.filter { Camera2CameraInfo.from(it).cameraId == matchedId }
            }
            .build()
    } else {
        CameraSelector.DEFAULT_BACK_CAMERA
    }
}

@OptIn(ExperimentalCamera2Interop::class)
@Composable
private fun ReferenceCameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val formats = remember { FrameFormat.entries }
    val lensCycle = remember { LensMode.entries }

    var formatIndex by remember { mutableIntStateOf(0) }
    var lensIndex by remember { mutableIntStateOf(1) }
    var evStep by remember { mutableIntStateOf(0) }
    var shutterFlash by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }

    val currentFormat = formats[formatIndex]
    val currentLens = lensCycle[lensIndex]

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }

    var camera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }

    LaunchedEffect(lifecycleOwner, currentLens, currentFormat) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val selector = findPhysicalCameraSelector(provider, currentLens)

            val previewBuilder = Preview.Builder()
            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setJpegQuality(95)

            fun applyZeroProc(ext: Camera2Interop.Extender<*>) {
                ext.setCaptureRequestOption(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    CaptureRequest.CONTROL_SCENE_MODE_DISABLED
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_OFF
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_OFF
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ext.setCaptureRequestOption(
                        CaptureRequest.DISTORTION_CORRECTION_MODE,
                        CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                    )
                }
            }

            applyZeroProc(Camera2Interop.Extender(previewBuilder))
            applyZeroProc(Camera2Interop.Extender(captureBuilder))

            val preview = previewBuilder.build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val capture = captureBuilder.build()

            provider.unbindAll()
            val bound = provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)

            val zoomState = bound.cameraInfo.zoomState.value
            val desiredZoom = if (currentLens.isFront) 1f else currentLens.targetZoom
            if (zoomState != null) {
                val clamped = desiredZoom.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
                bound.cameraControl.setZoomRatio(clamped)
            }

            val range = bound.cameraInfo.exposureState.exposureCompensationRange
            val targetEv = evStep.coerceIn(range.lower, range.upper)
            bound.cameraControl.setExposureCompensationIndex(targetEv)

            camera = bound
            imageCapture = capture
        }, ContextCompat.getMainExecutor(context))
    }

    LaunchedEffect(evStep, camera) {
        val state = camera?.cameraInfo?.exposureState ?: return@LaunchedEffect
        val clamped = evStep.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        camera?.cameraControl?.setExposureCompensationIndex(clamped)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = "ZERO PROCESS CAMERA  ·  NO POST-PROCESSING  ·  COMPRESSED < 4 MB  ·  YUV 100%",
            color = TextMuted,
            fontSize = 10.sp,
            letterSpacing = 1.4.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 8.dp)
        )

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(0.67f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(32.dp))
                    .background(Color(0xFF1C2023))
                    .border(
                        width = if (shutterFlash) 3.dp else 1.dp,
                        color = if (shutterFlash) TextPrimary else BorderSubtle,
                        shape = RoundedCornerShape(32.dp)
                    )
                    .pointerInput(currentLens, currentFormat, imageCapture, isCapturing) {
                        detectTapGestures(
                            onTap = {
                                val capture = imageCapture ?: return@detectTapGestures
                                if (isCapturing) return@detectTapGestures
                                isCapturing = true
                                shutterFlash = true

                                val formatAtShot = currentFormat
                                val mirrorAtShot = currentLens.isFront

                                capture.takePicture(
                                    ContextCompat.getMainExecutor(context),
                                    object : ImageCapture.OnImageCapturedCallback() {
                                        override fun onCaptureSuccess(image: ImageProxy) {
                                            CoroutineScope(Dispatchers.IO).launch {
                                                val ok = try {
                                                    saveCroppedUnderLimit(
                                                        context = context,
                                                        image = image,
                                                        format = formatAtShot,
                                                        mirror = mirrorAtShot
                                                    )
                                                } finally {
                                                    image.close()
                                                }
                                                withContext(Dispatchers.Main) {
                                                    isCapturing = false
                                                    shutterFlash = false
                                                    val msg = if (ok) "Сохранено (< 4 МБ)" else "Ошибка сохранения"
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }

                                        override fun onError(exception: ImageCaptureException) {
                                            isCapturing = false
                                            shutterFlash = false
                                            Toast.makeText(context, "Ошибка: ${exception.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                            },
                            onLongPress = {
                                lensIndex = (lensIndex + 1) % lensCycle.size
                                Toast.makeText(
                                    context,
                                    "Камера: ${lensCycle[lensIndex].label}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        )
                    }
            ) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxSize()
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 22.dp, top = 20.dp)
                ) {
                    Text(
                        text = "${currentLens.label}  ·  ZERO PROCESS",
                        color = TextPrimary.copy(alpha = 0.88f),
                        fontSize = 14.sp,
                        letterSpacing = 1.6.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "TAP TO CAPTURE  ·  HOLD TO SWITCH (0.6X / 1X / 2X / FRONT)",
                        color = TextPrimary.copy(alpha = 0.58f),
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(TextPrimary.copy(alpha = 0.82f))
                )
            }

            Column(
                modifier = Modifier
                    .weight(0.33f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(30.dp))
                        .background(PanelDark)
                        .border(1.dp, BorderSubtle, RoundedCornerShape(30.dp))
                        .pointerInput(Unit) {
                            var acc = 0f
                            detectHorizontalDragGestures { _, dragAmount ->
                                acc += dragAmount
                                if (acc > 36f) {
                                    evStep = (evStep + 1).coerceAtMost(6)
                                    acc = 0f
                                } else if (acc < -36f) {
                                    evStep = (evStep - 1).coerceAtLeast(-6)
                                    acc = 0f
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { evStep = 0 })
                        }
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val tickColor = Color(0xFF42464A)
                        val rows = listOf(0.24f, 0.40f, 0.62f, 0.78f)
                        val shortW = size.width * 0.14f
                        val longW = size.width * 0.22f
                        rows.forEachIndexed { idx, frac ->
                            val y = size.height * frac
                            val w = if (idx == 0 || idx == 3) shortW else longW
                            drawLine(tickColor, Offset(10f, y), Offset(10f + w, y), 2f)
                            drawLine(tickColor, Offset(size.width - 10f - w, y), Offset(size.width - 10f, y), 2f)
                        }
                    }

                    Text(
                        text = "EXPOSURE",
                        color = TextMuted,
                        fontSize = 12.sp,
                        letterSpacing = 2.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.align(Alignment.TopCenter)
                    )

                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "-",
                            color = TextMuted,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        val evFormatted = if (evStep > 0) "+$evStep" else "$evStep"
                        Text(
                            text = "EV $evFormatted",
                            color = TextPrimary,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Light,
                            letterSpacing = 3.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "+",
                            color = TextMuted,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(30.dp))
                        .background(PanelDark)
                        .border(1.dp, BorderSubtle, RoundedCornerShape(30.dp))
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = {
                                    formatIndex = (formatIndex + 1) % formats.size
                                }
                            )
                        }
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                ) {
                    Column(
                        modifier = Modifier.align(Alignment.TopCenter),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "FORMAT",
                            color = TextMuted,
                            fontSize = 12.sp,
                            letterSpacing = 2.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        val secondaryFormats = formats
                            .filterIndexed { i, _ -> i != formatIndex }
                            .joinToString("  ·  ") { it.label }
                        Text(
                            text = secondaryFormats,
                            color = TextMuted.copy(alpha = 0.85f),
                            fontSize = 11.sp,
                            letterSpacing = 1.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Text(
                        text = currentFormat.label,
                        color = TextPrimary,
                        fontSize = 54.sp,
                        fontWeight = FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp)
                    )
                }
            }
        }
    }
}

private fun saveCroppedUnderLimit(
    context: Context,
    image: ImageProxy,
    format: FrameFormat,
    mirror: Boolean,
    maxBytes: Int = 4 * 1024 * 1024
): Boolean {
    val buffer = image.planes[0].buffer
    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

    var sampleSize = 1
    while (maxOf(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > 6000) {
        sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return false

    val rotated = Matrix().apply {
        postRotate(image.imageInfo.rotationDegrees.toFloat())
        if (mirror) preScale(-1f, 1f)
    }.let { m ->
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
    }
    if (rotated !== decoded) decoded.recycle()

    val srcRatio = rotated.width.toFloat() / rotated.height.toFloat()
    val targetRatio = format.ratio
    val (cropW, cropH) = if (srcRatio > targetRatio) {
        (rotated.height * targetRatio).toInt() to rotated.height
    } else {
        rotated.width to (rotated.width / targetRatio).toInt()
    }
    val left = ((rotated.width - cropW) / 2).coerceAtLeast(0)
    val top = ((rotated.height - cropH) / 2).coerceAtLeast(0)
    val cropped = Bitmap.createBitmap(
        rotated,
        left,
        top,
        min(cropW, rotated.width - left),
        min(cropH, rotated.height - top)
    )
    if (cropped !== rotated) rotated.recycle()

    var working = cropped
    var quality = 95
    var encoded = compressJpeg(working, quality)

    while (encoded.size > maxBytes && quality > 72) {
        quality -= 5
        encoded = compressJpeg(working, quality)
    }

    while (encoded.size > maxBytes && maxOf(working.width, working.height) > 1200) {
        val nextW = (working.width * 0.85f).toInt().coerceAtLeast(1)
        val nextH = (working.height * 0.85f).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(working, nextW, nextH, true)
        if (scaled !== working) working.recycle()
        working = scaled
        encoded = compressJpeg(working, 85)
    }

    if (encoded.size > maxBytes) {
        encoded = compressJpeg(working, 72)
    }
    working.recycle()

    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        .format(System.currentTimeMillis())
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "ZP_${format.exifTag}_$stamp")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ZeroProcCamera")
    }

    val uri = context.contentResolver.insert(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        values
    ) ?: return false

    context.contentResolver.openOutputStream(uri)?.use { out ->
        out.write(encoded)
    } ?: return false

    return true
}

private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
    return ByteArrayOutputStream().use { stream ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        stream.toByteArray()
    }
}
