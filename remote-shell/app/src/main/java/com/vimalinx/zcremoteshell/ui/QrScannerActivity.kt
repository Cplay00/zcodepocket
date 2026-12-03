package com.vimalinx.zcremoteshell.ui

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.vimalinx.zcremoteshell.R
import com.vimalinx.zcremoteshell.databinding.ActivityQrScannerBinding
import com.vimalinx.zcremoteshell.security.OfficialLinkParser
import java.util.EnumMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScannerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityQrScannerBinding
    private lateinit var cameraExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var previewUseCase: Preview? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var torchEnabled = false
    private val handledResult = AtomicBoolean(false)
    private var lastInvalidHintAt = 0L

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            binding.tvScannerHint.text = getString(R.string.scanner_camera_denied)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityQrScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyDarkSystemBars()

        torchEnabled = savedInstanceState?.getBoolean(KEY_TORCH_ENABLED, false) == true
        cameraExecutor = Executors.newSingleThreadExecutor()

        ViewCompat.setOnApplyWindowInsetsListener(binding.scannerRoot) { _, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.scannerTopBar.setPadding(
                binding.scannerTopBar.paddingLeft,
                bars.top + dp(10),
                binding.scannerTopBar.paddingRight,
                dp(10),
            )
            binding.scannerBottomBar.setPadding(
                dp(20),
                dp(16),
                dp(20),
                bars.bottom + dp(20),
            )
            windowInsets
        }

        binding.btnScannerClose.setOnClickListener { finish() }
        binding.btnToggleTorch.setOnClickListener {
            val activeCamera = camera ?: return@setOnClickListener
            if (activeCamera.cameraInfo.hasFlashUnit()) {
                torchEnabled = !torchEnabled
                activeCamera.cameraControl.enableTorch(torchEnabled)
                updateTorchLabel()
            }
        }
        binding.btnScannerPaste.setOnClickListener {
            val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                ?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                ?.trim()
            if (clip.isNullOrEmpty()) {
                Toast.makeText(this, R.string.msg_clipboard_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (OfficialLinkParser.parseOrNull(clip) == null) {
                Toast.makeText(this, R.string.msg_invalid_link, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (handledResult.compareAndSet(false, true)) {
                deliverSuccess(clip)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        if (camera == null &&
            !isFinishing &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
    }

    override fun onResume() {
        super.onResume()
        applyDarkSystemBars()
    }

    override fun onStop() {
        releaseCamera()
        super.onStop()
    }

    override fun finish() {
        // Release CameraX before the window/SurfaceView tears down to avoid BufferQueue abandonment logs
        releaseCamera()
        super.finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_TORCH_ENABLED, torchEnabled)
    }

    private fun applyDarkSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    private fun releaseCamera() {
        // Clear Preview.surfaceProvider first so CameraX's cached UseCaseConfig cannot retain PreviewView/Activity
        runCatching { previewUseCase?.surfaceProvider = null }
        runCatching { imageAnalysis?.clearAnalyzer() }
        runCatching { cameraProvider?.unbindAll() }
        previewUseCase = null
        imageAnalysis = null
        camera = null
    }

    override fun onDestroy() {
        releaseCamera()
        cameraProvider = null
        cameraExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            if (isFinishing || isDestroyed || cameraExecutor.isShutdown ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                return@addListener
            }

            val provider = try {
                providerFuture.get()
            } catch (_: Throwable) {
                binding.tvScannerHint.text = "当前设备无法初始化相机，请使用下方「粘贴链接」"
                return@addListener
            }
            cameraProvider = provider

            val selector = when {
                runCatching { provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false) ->
                    CameraSelector.DEFAULT_BACK_CAMERA
                runCatching { provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false) ->
                    CameraSelector.DEFAULT_FRONT_CAMERA
                else -> {
                    binding.tvScannerHint.text = "未检测到可用摄像头，请使用下方「粘贴链接」"
                    binding.btnToggleTorch.visibility = View.INVISIBLE
                    return@addListener
                }
            }

            val preview = Preview.Builder().build().apply {
                surfaceProvider = binding.cameraPreview.surfaceProvider
            }
            previewUseCase = preview

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .apply {
                    setAnalyzer(cameraExecutor, QrFrameAnalyzer())
                }
            imageAnalysis = analysis

            try {
                provider.unbindAll()
                val bound = provider.bindToLifecycle(this, selector, preview, analysis)
                camera = bound
                val hasFlash = bound.cameraInfo.hasFlashUnit()
                binding.btnToggleTorch.visibility = if (hasFlash) View.VISIBLE else View.INVISIBLE
                if (hasFlash && torchEnabled) {
                    bound.cameraControl.enableTorch(true)
                }
                updateTorchLabel()
            } catch (_: Throwable) {
                binding.tvScannerHint.text = "无法打开摄像头，请改用粘贴配对链接"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateTorchLabel() {
        binding.btnToggleTorch.text = if (torchEnabled) "关闭补光" else getString(R.string.scanner_torch)
    }

    private inner class QrFrameAnalyzer : ImageAnalysis.Analyzer {
        private val reader = MultiFormatReader().apply {
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
            hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
            hints[DecodeHintType.TRY_HARDER] = true
            setHints(hints)
        }
        private var reusableBuffer = ByteArray(0)
        private var lastAnalyzedAtMs = 0L
        private var frameCounter = 0

        override fun analyze(image: ImageProxy) {
            if (handledResult.get()) {
                image.close()
                return
            }
            try {
                // Throttle decode to ~10 FPS to keep CPU cool while scanning
                val now = SystemClock.elapsedRealtime()
                if (now - lastAnalyzedAtMs < ANALYZE_INTERVAL_MS) return
                lastAnalyzedAtMs = now
                frameCounter++

                val yPlane = image.planes.firstOrNull() ?: return
                val buffer = yPlane.buffer
                val size = buffer.remaining()
                if (size <= 0) return
                if (reusableBuffer.size < size) {
                    reusableBuffer = ByteArray(size)
                }
                buffer.get(reusableBuffer, 0, size)

                val rowStride = yPlane.rowStride
                val width = image.width
                val height = image.height
                if (width <= 0 || height <= 0 || rowStride < width || size < rowStride * (height - 1) + width) {
                    return
                }

                // Crop to central 75% ROI matching the on-screen viewfinder for faster decoding
                val cropW = (width * 3) / 4
                val cropH = (height * 3) / 4
                val left = (width - cropW) / 2
                val top = (height - cropH) / 2

                val source = PlanarYUVLuminanceSource(
                    reusableBuffer,
                    rowStride,
                    height,
                    left,
                    top,
                    cropW,
                    cropH,
                    false,
                )

                // Alternate normal and inverted dark-mode QR decode across consecutive frames
                val candidateSource = if (frameCounter % 2 == 0) source.invert() else source
                val decoded = decodeSafe(BinaryBitmap(HybridBinarizer(candidateSource)))

                if (decoded != null) {
                    if (OfficialLinkParser.parseOrNull(decoded) != null) {
                        if (handledResult.compareAndSet(false, true)) {
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) deliverSuccess(decoded)
                            }
                        }
                    } else if (now - lastInvalidHintAt > 2000L) {
                        lastInvalidHintAt = now
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                binding.tvScannerHint.text = getString(R.string.scanner_invalid_qr)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Skip unreadable frame
            } finally {
                reader.reset()
                image.close()
            }
        }

        private fun decodeSafe(bitmap: BinaryBitmap): String? {
            return try {
                reader.decodeWithState(bitmap).text
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun deliverSuccess(rawUrl: String) {
        val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        binding.root.performHapticFeedback(feedback)
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_URL, rawUrl))
        finish()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_QR_URL = "extra_qr_url"
        private const val KEY_TORCH_ENABLED = "torch_enabled"
        private const val ANALYZE_INTERVAL_MS = 100L
    }
}
