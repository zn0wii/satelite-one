package com.interstellar.proxy.ui.scan

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.interstellar.proxy.R
import com.interstellar.proxy.ktx.hasPermission
import com.interstellar.proxy.ktx.wrapAppLocale
import com.interstellar.proxy.ui.theme.Accents
import com.interstellar.proxy.ui.theme.LocalInterstellarColors
import com.interstellar.proxy.ui.theme.interstellarColors
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val EXTRA_TEXT = "scan_text"
private const val EXTRA_ERROR = "scan_error"

/** Outcome of a scan: a payload, a failure the caller should surface, or a plain cancel. */
sealed class ScanOutcome {
    data class Scanned(val text: String) : ScanOutcome()

    /** [message] is already localized — show it where the user triggered the scan. */
    data class Failed(val message: String) : ScanOutcome()

    data object Cancelled : ScanOutcome()
}

/** Launches [ScanActivity]; yields a [ScanOutcome]. */
class ScanQrContract : ActivityResultContract<Unit, ScanOutcome>() {
    override fun createIntent(context: Context, input: Unit): Intent =
        Intent(context, ScanActivity::class.java)

    override fun parseResult(resultCode: Int, intent: Intent?): ScanOutcome {
        val text = intent?.getStringExtra(EXTRA_TEXT)
        if (resultCode == Activity.RESULT_OK && !text.isNullOrBlank()) return ScanOutcome.Scanned(text)
        return intent?.getStringExtra(EXTRA_ERROR)?.let { ScanOutcome.Failed(it) } ?: ScanOutcome.Cancelled
    }
}

/**
 * Where the scan frame sits in the preview. Written from the layout on the
 * main thread, read per frame on the analysis thread.
 */
internal class FrameGeometry {
    private class Placed(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float,
        val viewWidth: Float,
        val viewHeight: Float,
    )

    @Volatile
    private var placed: Placed? = null

    fun update(left: Float, top: Float, width: Float, height: Float, viewWidth: Float, viewHeight: Float) {
        placed = Placed(left, top, width, height, viewWidth, viewHeight)
    }

    fun crop(planeWidth: Int, planeHeight: Int, rotationDegrees: Int): QrDecoder.Crop? {
        val p = placed ?: return null
        return QrDecoder.frameCrop(
            p.left, p.top, p.width, p.height, p.viewWidth, p.viewHeight, planeWidth, planeHeight, rotationDegrees,
        )
    }
}

/** Packs the camera's Y plane and decodes the frame region. Runs on the analysis executor. */
private class QrAnalyzer(
    private val frame: FrameGeometry,
    private val onDecoded: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    private val delivered = AtomicBoolean(false)

    override fun analyze(image: ImageProxy) {
        try {
            if (delivered.get()) return
            val text = decode(image) ?: return
            // KEEP_ONLY_LATEST serialises frames, so the first hit is the only one
            if (delivered.compareAndSet(false, true)) onDecoded(text)
        } finally {
            image.close()
        }
    }

    private fun decode(image: ImageProxy): String? = runCatching {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val data = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(data, 0, minOf(data.size, buffer.remaining()))
        } else {
            // rows carry padding — or, on a few sensors, interleaved pixels
            for (row in 0 until height) {
                val rowStart = row * rowStride
                if (pixelStride == 1) {
                    val count = minOf(width, buffer.limit() - rowStart)
                    if (count <= 0) break
                    buffer.position(rowStart)
                    buffer.get(data, row * width, count)
                } else {
                    for (col in 0 until width) {
                        val index = rowStart + col * pixelStride
                        if (index >= buffer.limit()) break
                        data[row * width + col] = buffer.get(index)
                    }
                }
            }
        }
        QrDecoder.decode(data, width, height, frame.crop(width, height, image.imageInfo.rotationDegrees))
    }.getOrNull()
}

/**
 * Full-screen QR scanner for the add-subscription dialog. Always dark (the
 * camera fills the screen); hands the payload back through [ScanQrContract].
 */
class ScanActivity : ComponentActivity() {

    private val frame = FrameGeometry()

    private var permissionGranted by mutableStateOf(false)
    private var canAskAgain by mutableStateOf(false)
    private var finished = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPermission() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.wrapAppLocale())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        runCatching {
            // camera edge-to-edge behind see-through bars on every API level,
            // not only 35+ where the platform enforces it
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
        }
        refreshPermission()
        // ask once per entry; a recreated instance waits for the pending
        // result instead of prompting twice
        if (!permissionGranted && savedInstanceState == null) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        val colors = interstellarColors(dark = true, accentId = Accents.selectedId)
        setContent {
            CompositionLocalProvider(LocalInterstellarColors provides colors) {
                ScannerScreen(
                    permissionGranted = permissionGranted,
                    canAskAgain = canAskAgain,
                    frame = frame,
                    onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    onOpenSettings = ::openAppSettings,
                    onCancel = { finish() },
                    // arrives on the analysis thread
                    onDecoded = { text -> runOnUiThread { deliver(text) } },
                    onCameraError = ::deliverError,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // granted in system settings while we sat in the background
        refreshPermission()
    }

    private fun refreshPermission() {
        permissionGranted = hasPermission(Manifest.permission.CAMERA)
        canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
    }

    private fun deliver(text: String) {
        if (finished) return
        finished = true
        // the user is looking at the code, not the screen — confirm by touch
        window.decorView.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.LONG_PRESS
            },
        )
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
        finish()
    }

    private fun deliverError() {
        if (finished) return
        finished = true
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, getString(R.string.scan_camera_error)))
        finish()
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        }
    }
}

/** CameraX preview bound to this screen's lifecycle, feeding frames to [QrDecoder]. */
@Composable
internal fun QrCamera(
    frame: FrameGeometry,
    onDecoded: (String) -> Unit,
    onError: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }

    AndroidView(
        factory = { previewView },
        modifier = Modifier.fillMaxSize(),
    )

    DisposableEffect(lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        var provider: ProcessCameraProvider? = null
        var disposed = false
        val pending = ProcessCameraProvider.getInstance(context)
        pending.addListener(
            {
                val resolved = runCatching { pending.get() }.getOrNull()
                if (resolved == null || disposed) {
                    resolved?.unbindAll()
                    if (!disposed) onError()
                    return@addListener
                }
                provider = resolved
                val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1280, 720),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    // analyse one frame at a time, always the freshest
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(executor, QrAnalyzer(frame, onDecoded)) }
                try {
                    resolved.unbindAll()
                    resolved.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } catch (e: Exception) {
                    // no back camera, camera held by another app, or the
                    // lifecycle is already down — nothing to scan with
                    resolved.unbindAll()
                    if (!disposed) onError()
                }
            },
            ContextCompat.getMainExecutor(context),
        )
        onDispose {
            disposed = true
            runCatching { provider?.unbindAll() }
            executor.shutdown()
        }
    }
}
