package app.kinclude.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import dev.forgesworn.qr.Inversion
import dev.forgesworn.qr.decode
import dev.forgesworn.qr.encode
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera, reading a QR code: a guardian's pairing code, or a signer's
 * bunker link. Frames are read on the phone with the ForgeSworn QR library,
 * as KithMoot reads them; nothing leaves it. The first code [accept] takes
 * goes to [onCode]; codes it turns away are skipped, so the caller should
 * accept anything it can explain a refusal for.
 */
@Composable
fun QrScanner(accept: (String) -> Boolean, onCode: (String) -> Unit, modifier: Modifier = Modifier.fillMaxWidth()) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    if (!allowed) { Text("Kinclude needs the camera to read the code. You can paste it instead."); return }

    val owner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val done = remember { AtomicBoolean(false) }
    val view = remember { PreviewView(context) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var zoom by remember { mutableStateOf(1f) }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(ANALYSIS_RESOLUTION)
                .build()
            val frame = FrameReader()
            analysis.setAnalyzer(executor) { image ->
                try {
                    if (done.get()) return@setAnalyzer
                    val text = runCatching { frame.read(image) }.getOrNull()?.trim()
                    if (text != null && accept(text) && done.compareAndSet(false, true)) {
                        ContextCompat.getMainExecutor(context).execute { onCode(text) }
                    }
                } finally {
                    image.close()
                }
            }
            runCatching {
                provider.unbindAll()
                camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                zoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            runCatching { future.get().unbindAll() }
            executor.shutdown()
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))) { AndroidView({ view }, Modifier.fillMaxWidth().height(280.dp)) }
        // A dense code (a signer's link) can be too small to read from arm's length.
        val range = camera?.cameraInfo?.zoomState?.value
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton({ range?.let { zoom = (zoom / ZOOM_STEP).coerceIn(it.minZoomRatio, it.maxZoomRatio); camera?.cameraControl?.setZoomRatio(zoom) } },
                enabled = range != null && zoom > range.minZoomRatio) { Text("−") }
            Text("Zoom ${String.format(Locale.ROOT, "%.1f", zoom)}×")
            OutlinedButton({ range?.let { zoom = (zoom * ZOOM_STEP).coerceIn(it.minZoomRatio, it.maxZoomRatio); camera?.cameraControl?.setZoomRatio(zoom) } },
                enabled = range != null && zoom < range.maxZoomRatio) { Text("+") }
        }
    }
}

private const val ZOOM_STEP = 1.5f

private val ANALYSIS_RESOLUTION: ResolutionSelector = ResolutionSelector.Builder()
    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
    .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
    .build()

/** Reads one frame's luminance plane, reusing its buffer. Frames come one at a time. */
private class FrameReader {
    private var luma = ByteArray(0)

    fun read(image: ImageProxy): String? {
        val plane = image.planes.firstOrNull() ?: return null
        if (plane.pixelStride != 1) return null
        val needed = plane.rowStride * (image.height - 1) + image.width
        val buffer = plane.buffer.duplicate().apply { rewind() }
        if (buffer.remaining() < needed) return null
        if (luma.size < needed) luma = ByteArray(needed)
        buffer.get(luma, 0, needed)
        return decode(luma, image.width, image.height, plane.rowStride, Inversion.BOTH)?.text
    }
}

/** A QR code for [text], drawn with a quiet zone, one pixel per module scaled up. */
internal fun qr(text: String): Bitmap {
    val code = encode(text)
    val quiet = 4
    val scale = maxOf(1, 512 / (code.size + 2 * quiet))
    val side = (code.size + 2 * quiet) * scale
    val pixels = IntArray(side * side) { android.graphics.Color.WHITE }
    for (y in 0 until code.size) for (x in 0 until code.size) if (code.isDark(x, y)) {
        for (dy in 0 until scale) for (dx in 0 until scale) pixels[((y + quiet) * scale + dy) * side + (x + quiet) * scale + dx] = android.graphics.Color.BLACK
    }
    return Bitmap.createBitmap(pixels, side, side, Bitmap.Config.RGB_565)
}
