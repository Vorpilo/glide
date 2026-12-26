package io.github.vorpilo.glide

import android.util.Size
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import kotlinx.coroutines.awaitCancellation

/** Shows the camera and calls [found] for codes from Glide. [failed] means there is no camera to use. */
@Composable
fun Scanner(found: (Code) -> Unit, failed: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentFound by rememberUpdatedState(found)
    val currentFailed by rememberUpdatedState(failed)
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }

    LaunchedEffect(owner) {
        val provider = ProcessCameraProvider.awaitInstance(context)
        val camera = listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA)
            .firstOrNull(provider::hasCamera)
        if (camera == null) {
            currentFailed()
            return@LaunchedEffect
        }
        val worker = Executors.newSingleThreadExecutor()
        val preview = Preview.Builder().build().apply { setSurfaceProvider { request = it } }
        val analysis = ImageAnalysis.Builder().setResolutionSelector(sharp).build()
        analysis.setAnalyzer(worker) { image ->
            image.use(::readCode)?.let { code -> context.mainExecutor.execute { currentFound(code) } }
        }
        try {
            provider.bindToLifecycle(owner, camera, preview, analysis)
            awaitCancellation()
        } finally {
            provider.unbind(preview, analysis)
            worker.shutdown()
        }
    }
    request?.let { CameraXViewfinder(it, modifier) }
}

// The usual 640 by 480 is too coarse for the small squares of a code on a screen an arm's length away.
private val sharp = ResolutionSelector.Builder()
    .setResolutionStrategy(
        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
    )
    .build()

private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

private fun readCode(image: ImageProxy): Code? {
    val plane = image.planes[0]
    val brightness = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return readCode(brightness, plane.rowStride, image.width, image.height)
}

/** Reads a code from Glide in a picture given as one byte of brightness per pixel. */
fun readCode(brightness: ByteArray, rowStride: Int, width: Int, height: Int): Code? {
    // The last row may end before its padding does.
    val rows = brightness.copyOf(rowStride * height)
    val source = PlanarYUVLuminanceSource(rows, rowStride, height, 0, 0, width, height, false)
    return try {
        Code.read(QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text)
    } catch (_: ReaderException) {
        null // no code in this picture
    }
}
