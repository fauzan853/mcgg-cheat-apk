package com.mcgg.predictor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.example.R
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.roundToInt

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "RESULT_CODE"
        const val EXTRA_RESULT_DATA = "RESULT_DATA"
        const val ACTION_STOP = "com.mcgg.predictor.ACTION_STOP"

        private const val NOTIFICATION_CHANNEL_ID = "mcgg_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val OCR_INTERVAL_MS = 1600L
        private const val MAX_CONSECUTIVE_FAILURES = 3

        private val JUNK_WORDS = setOf(
            "hp", "lv", "lvl", "win", "lose", "pvp", "ghost", "mirror", "100", "free", "def"
        )

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }

    private lateinit var windowManager: WindowManager
    private lateinit var layoutParams: WindowManager.LayoutParams
    private var overlayRoot: LinearLayout? = null
    private var webView: WebView? = null
    private var statusText: TextView? = null
    private var scanToggleButton: TextView? = null
    private var minimizeButton: TextView? = null

    private var mediaProjectionManager: MediaProjectionManager? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var textRecognizer: TextRecognizer? = null

    private var resultCode: Int = 0
    private var resultData: Intent? = null

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var screenDensity = DisplayMetrics.DENSITY_HIGH

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isScanning = false
    private var isOcrInFlight = false
    private var isMinimized = false
    private var currentScanSlot = 1
    private var pendingScannedOpponent = ""
    private var consecutiveFailures = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopOcrLoop()
                stopSelf()
            }
        }
    }

    private val ocrRunnable = object : Runnable {
        override fun run() {
            if (!isScanning) return
            captureAndRecognize()
            mainHandler.postDelayed(this, OCR_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        updateScreenMetrics()
        createNotificationChannel()
        startForegroundCompat()
        buildOverlayWindow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (code != 0 && data != null) {
            resultCode = code
            resultData = data
            setupMediaProjection(code, data)
        }

        return START_STICKY
    }

    private fun updateScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(720)
            screenHeight = bounds.height().coerceAtLeast(720)
            screenDensity = resources.displayMetrics.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels.coerceAtLeast(720)
            screenHeight = dm.heightPixels.coerceAtLeast(720)
            screenDensity = dm.densityDpi
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.overlay_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.overlay_notification_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, OverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.overlay_notification_running))
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.btn_stop_overlay_short), stopPending)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupMediaProjection(code: Int, data: Intent) {
        releaseProjectionResources()
        try {
            val projection = mediaProjectionManager?.getMediaProjection(code, data)
            if (projection == null) {
                statusText?.text = "Gagal Screen Capture"
                return
            }
            mediaProjection = projection
            projection.registerCallback(projectionCallback, mainHandler)
            createVirtualDisplay()
        } catch (e: Exception) {
            statusText?.text = "Error Capture: ${e.message ?: "Unknown"}"
        }
    }

    @SuppressLint("WrongConstant")
    private fun createVirtualDisplay() {
        try {
            virtualDisplay?.release()
            imageReader?.close()
            updateScreenMetrics()

            val reader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "MCGG_Overlay_Capture",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )
            consecutiveFailures = 0
        } catch (e: Exception) {
            consecutiveFailures++
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun buildOverlayWindow() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2070B14"))
                cornerRadius = dpToPx(14).toFloat()
                setStroke(dpToPx(1), Color.parseColor("#66F59E0B"))
            }
            clipToOutline = true
        }

        // Header bar (draggable + OCR status + SCAN/JEDA + Minimize [-]/[+])
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(10), dpToPx(6), dpToPx(8), dpToPx(6))
            setBackgroundColor(Color.parseColor("#FF0E1628"))
        }

        val statusTv = TextView(this).apply {
            text = "Siap P1"
            setTextColor(Color.parseColor("#22D3EE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(6)
            }
        }
        statusText = statusTv

        val scanBtn = TextView(this).apply {
            text = "SCAN P1"
            setTextColor(Color.parseColor("#070B14"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F59E0B"))
                cornerRadius = dpToPx(8).toFloat()
            }
            setOnClickListener { onScanToggleClicked() }
        }
        scanToggleButton = scanBtn

        val minBtn = TextView(this).apply {
            text = "[-]"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dpToPx(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(6)
            }
            setOnClickListener { toggleMinimize() }
        }
        minimizeButton = minBtn

        header.addView(statusTv)
        header.addView(scanBtn)
        header.addView(minBtn)

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070B14"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    applyCompactClassIfNeeded()
                }
            }
            loadUrl("file:///android_asset/index.html")
        }
        webView = wv

        val expandedHeight = dpToPx(430).coerceAtMost((screenHeight * 0.65f).roundToInt())
        val overlayWidth = dpToPx(360).coerceAtMost((screenWidth * 0.94f).roundToInt())

        root.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            wv,
            LinearLayout.LayoutParams(overlayWidth, expandedHeight)
        )
        overlayRoot = root

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            overlayWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(12)
            y = dpToPx(64)
        }

        // Drag support via header bar
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        header.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    layoutParams.x = initialX + (event.rawX - initialTouchX).roundToInt()
                    layoutParams.y = initialY + (event.rawY - initialTouchY).roundToInt()
                    overlayRoot?.let { windowManager.updateViewLayout(it, layoutParams) }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(root, layoutParams)
    }

    private fun onScanToggleClicked() {
        if (!isScanning) {
            if (currentScanSlot > 7) {
                currentScanSlot = 1
            }
            pendingScannedOpponent = ""
            isScanning = true
            scanToggleButton?.apply {
                text = "JEDA"
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#10B981"))
                    cornerRadius = dpToPx(8).toFloat()
                }
            }
            statusText?.text = "Scanning P$currentScanSlot..."
            mainHandler.removeCallbacks(ocrRunnable)
            mainHandler.post(ocrRunnable)
        } else {
            // JEDA pressed: stop OCR loop and save pendingScannedOpponent to WebView slot
            stopOcrLoop()
            val captured = pendingScannedOpponent.trim()
            if (captured.isNotEmpty()) {
                val safeName = escapeJsString(captured)
                val slotToSave = currentScanSlot
                webView?.evaluateJavascript(
                    "if(window.onOcrSlotSaved){window.onOcrSlotSaved($slotToSave, '$safeName');}",
                    null
                )
                currentScanSlot += 1
                if (currentScanSlot <= 7) {
                    statusText?.text = "Siap P$currentScanSlot"
                    updateScanButtonToReady("SCAN P$currentScanSlot")
                } else {
                    statusText?.text = "P7 Lengkap! Prediksi Aktif"
                    updateScanButtonToReady("SCAN P1")
                }
            } else {
                statusText?.text = "Siap P$currentScanSlot (Belum terbaca)"
                updateScanButtonToReady("SCAN P$currentScanSlot")
            }
        }
    }

    private fun updateScanButtonToReady(label: String) {
        scanToggleButton?.apply {
            text = label
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F59E0B"))
                cornerRadius = dpToPx(8).toFloat()
            }
        }
    }

    private fun stopOcrLoop() {
        isScanning = false
        mainHandler.removeCallbacks(ocrRunnable)
    }

    private fun toggleMinimize() {
        isMinimized = !isMinimized
        val wv = webView ?: return
        val overlayWidth = dpToPx(360).coerceAtMost((screenWidth * 0.94f).roundToInt())
        val targetHeight = if (isMinimized) {
            dpToPx(128)
        } else {
            dpToPx(430).coerceAtMost((screenHeight * 0.65f).roundToInt())
        }

        wv.layoutParams = LinearLayout.LayoutParams(overlayWidth, targetHeight)
        minimizeButton?.text = if (isMinimized) "[+]" else "[-]"
        applyCompactClassIfNeeded()
        overlayRoot?.let { windowManager.updateViewLayout(it, layoutParams) }
    }

    private fun applyCompactClassIfNeeded() {
        val js = if (isMinimized) {
            "document.body && document.body.classList.add('mcgg-compact-two');"
        } else {
            "document.body && document.body.classList.remove('mcgg-compact-two');"
        }
        webView?.evaluateJavascript(js, null)
    }

    private fun captureAndRecognize() {
        if (!isScanning || isOcrInFlight) return
        val reader = imageReader
        val recognizer = textRecognizer
        if (reader == null || recognizer == null) {
            handleCaptureFailure()
            return
        }

        var image: Image? = null
        var fullBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null

        try {
            image = reader.acquireLatestImage()
            if (image == null) {
                handleCaptureFailure()
                return
            }

            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * image.width

            fullBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)

            // Crop MCGG right scoreboard area: top 2 players (x: 78%-97%, y: 6%-31%)
            val cropX = (image.width * 0.78f).roundToInt().coerceIn(0, image.width - 2)
            val cropY = (image.height * 0.06f).roundToInt().coerceIn(0, image.height - 2)
            val cropW = (image.width * 0.19f).roundToInt().coerceAtLeast(1)
                .coerceAtMost(image.width - cropX)
            val cropH = (image.height * 0.25f).roundToInt().coerceAtLeast(1)
                .coerceAtMost(image.height - cropY)

            croppedBitmap = Bitmap.createBitmap(fullBitmap, cropX, cropY, cropW, cropH)
            fullBitmap.recycle()
            fullBitmap = null

            val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
            isOcrInFlight = true
            val bitmapToRecycle = croppedBitmap
            croppedBitmap = null

            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    isOcrInFlight = false
                    bitmapToRecycle.recycle()
                    consecutiveFailures = 0

                    if (!isScanning) return@addOnSuccessListener

                    val sortedLines = visionText.textBlocks
                        .flatMap { it.lines }
                        .sortedBy { it.boundingBox?.top ?: Int.MAX_VALUE }
                        .mapNotNull { line -> filterScoreboardLine(line.text) }

                    // Line 1 is own player, Line 2 is current opponent
                    val opponentName = sortedLines.getOrNull(1)
                    if (!opponentName.isNullOrBlank()) {
                        pendingScannedOpponent = opponentName
                        statusText?.text = "P$currentScanSlot: $opponentName (JEDA utk save)"
                    } else if (pendingScannedOpponent.isBlank()) {
                        statusText?.text = "Scanning P$currentScanSlot..."
                    }
                }
                .addOnFailureListener {
                    isOcrInFlight = false
                    bitmapToRecycle.recycle()
                    handleCaptureFailure()
                }
        } catch (e: Exception) {
            isOcrInFlight = false
            handleCaptureFailure()
        } finally {
            image?.close()
            fullBitmap?.recycle()
            croppedBitmap?.recycle()
        }
    }

    private fun handleCaptureFailure() {
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            consecutiveFailures = 0
            if (mediaProjection != null) {
                createVirtualDisplay()
            } else if (resultCode != 0 && resultData != null) {
                setupMediaProjection(resultCode, resultData!!)
            }
        }
    }

    private fun filterScoreboardLine(raw: String): String? {
        val cleaned = raw.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        if (cleaned.length < 2) return null

        // Pure numbers (HP / gold / rank)
        if (cleaned.matches(Regex("^[0-9.,%+-]+$"))) return null

        val tokens = cleaned.split(Regex("\\s+"))
            .filter { token ->
                val lower = token.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
                lower.isNotEmpty() &&
                    lower !in JUNK_WORDS &&
                    !lower.matches(Regex("^\\d+$")) &&
                    !lower.matches(Regex("^lv\\d+$")) &&
                    !lower.matches(Regex("^lvl\\d+$"))
            }

        val joined = tokens.joinToString(" ").trim()
        return if (joined.length >= 2) joined.take(24) else null
    }

    private fun escapeJsString(input: String): String {
        return input
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).roundToInt()
    }

    private fun releaseProjectionResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        _isRunning.value = false
        stopOcrLoop()
        mainHandler.removeCallbacksAndMessages(null)
        releaseProjectionResources()

        try {
            textRecognizer?.close()
        } catch (_: Exception) {
        }
        textRecognizer = null

        try {
            webView?.stopLoading()
            webView?.destroy()
        } catch (_: Exception) {
        }
        webView = null

        try {
            overlayRoot?.let { windowManager.removeView(it) }
        } catch (_: Exception) {
        }
        overlayRoot = null

        super.onDestroy()
    }
}
