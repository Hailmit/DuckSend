package com.quickdrop.app.ui

import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.MotionEvent
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fast, 100% offline QR scanner powered by CameraX (720p) + ZXing Core.
 *
 * Scanning optimizations:
 *  - Targets 1280x720 frames (~15-25ms decode per frame vs 400ms at 12MP)
 *  - Crops the center reticle region first to eliminate background clutter
 *  - Enables TRY_HARDER + ALSO_INVERTED for glossy/glare phone screens
 *  - Alternates HybridBinarizer & GlobalHistogramBinarizer for tricky lighting
 *  - Auto-focuses center + supports Tap-to-Focus
 */
@Composable
fun QrScannerView(
    modifier: Modifier = Modifier,
    onQrScanned: (String) -> Boolean
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val scannedOnce = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }
    val cameraProviderRef = remember { java.util.concurrent.atomic.AtomicReference<ProcessCameraProvider?>(null) }

    val qrReader = remember {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.CHARACTER_SET to "UTF-8",
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.ALSO_INVERTED to true
                )
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            runCatching { cameraProviderRef.getAndSet(null)?.unbindAll() }
            executor.shutdown()
        }
    }

    Box(
        modifier = modifier.clip(RoundedCornerShape(24.dp)),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                var boundCamera: Camera? = null
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_UP) {
                            val point = meteringPointFactory.createPoint(event.x, event.y)
                            val action = FocusMeteringAction.Builder(point)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                            boundCamera?.cameraControl?.startFocusAndMetering(action)
                            v.performClick()
                        }
                        true
                    }
                }

                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    if (disposed.get()) return@addListener
                    val cameraProvider = cameraProviderFuture.get()
                    cameraProviderRef.set(cameraProvider)
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }

                    // 720p is the sweet spot for fast, razor-sharp ZXing QR decoding
                    val resolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1280, 720),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()

                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()

                    var reusableBuffer = ByteArray(0)
                    var frameCounter = 0

                    analysis.setAnalyzer(executor) { imageProxy ->
                        try {
                            if (!scannedOnce.get()) {
                                val plane = imageProxy.planes[0]
                                val buffer = plane.buffer
                                val size = buffer.remaining()
                                if (reusableBuffer.size < size) {
                                    reusableBuffer = ByteArray(size)
                                }
                                buffer.get(reusableBuffer, 0, size)

                                val imgW = imageProxy.width
                                val imgH = imageProxy.height
                                val rowStride = plane.rowStride

                                // Alternate between focused center crop (fast, clean) and full frame
                                val useCenterCrop = (frameCounter % 3 != 2)
                                val cropLeft: Int
                                val cropTop: Int
                                val cropW: Int
                                val cropH: Int
                                if (useCenterCrop) {
                                    val minSide = minOf(imgW, imgH)
                                    val box = (minSide * 0.78f).toInt().coerceAtLeast(160)
                                    cropW = box.coerceAtMost(imgW)
                                    cropH = box.coerceAtMost(imgH)
                                    cropLeft = ((imgW - cropW) / 2).coerceAtLeast(0)
                                    cropTop = ((imgH - cropH) / 2).coerceAtLeast(0)
                                } else {
                                    cropLeft = 0
                                    cropTop = 0
                                    cropW = imgW
                                    cropH = imgH
                                }

                                val source = PlanarYUVLuminanceSource(
                                    reusableBuffer,
                                    rowStride,
                                    imgH,
                                    cropLeft,
                                    cropTop,
                                    cropW,
                                    cropH,
                                    false
                                )

                                // Alternate HybridBinarizer & GlobalHistogramBinarizer for glare/low-contrast screens
                                val binarizer = if (frameCounter % 2 == 0) {
                                    HybridBinarizer(source)
                                } else {
                                    GlobalHistogramBinarizer(source)
                                }
                                frameCounter++

                                val result = runCatching {
                                    qrReader.decodeWithState(BinaryBitmap(binarizer))
                                }.getOrNull()

                                val text = result?.text
                                if (!text.isNullOrBlank() && !scannedOnce.get()) {
                                    // Validate on background thread; dispatch to main thread only for valid QuickDrop QR
                                    if (com.quickdrop.app.model.ConnectionPayload.fromJson(text) != null &&
                                        scannedOnce.compareAndSet(false, true)
                                    ) {
                                        mainHandler.post { onQrScanned(text) }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            qrReader.reset()
                            imageProxy.close()
                        }
                    }

                    try {
                        cameraProvider.unbindAll()
                        boundCamera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                        // Trigger initial center auto-focus so phone-to-phone close-up scans lock immediately
                        previewView.post {
                            val centerPoint = previewView.meteringPointFactory.createPoint(
                                previewView.width / 2f,
                                previewView.height / 2f
                            )
                            val action = FocusMeteringAction.Builder(centerPoint)
                                .setAutoCancelDuration(4, TimeUnit.SECONDS)
                                .build()
                            boundCamera?.cameraControl?.startFocusAndMetering(action)
                        }
                    } catch (_: Exception) {
                    }
                }, ContextCompat.getMainExecutor(ctx))

                previewView
            }
        )

        // Minimalist corner-bracket viewfinder
        Canvas(modifier = Modifier.size(200.dp)) {
            val stroke = 3.dp.toPx()
            val len = 26.dp.toPx()
            val color = Color.White.copy(alpha = 0.92f)
            val w = size.width
            val h = size.height

            // Top-left
            drawLine(color, Offset(0f, 0f), Offset(len, 0f), stroke, StrokeCap.Round)
            drawLine(color, Offset(0f, 0f), Offset(0f, len), stroke, StrokeCap.Round)
            // Top-right
            drawLine(color, Offset(w - len, 0f), Offset(w, 0f), stroke, StrokeCap.Round)
            drawLine(color, Offset(w, 0f), Offset(w, len), stroke, StrokeCap.Round)
            // Bottom-left
            drawLine(color, Offset(0f, h - len), Offset(0f, h), stroke, StrokeCap.Round)
            drawLine(color, Offset(0f, h), Offset(len, h), stroke, StrokeCap.Round)
            // Bottom-right
            drawLine(color, Offset(w, h - len), Offset(w, h), stroke, StrokeCap.Round)
            drawLine(color, Offset(w - len, h), Offset(w, h), stroke, StrokeCap.Round)
        }
    }
}
