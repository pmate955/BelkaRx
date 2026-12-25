package hu.ha8mz.belkarx

import android.Manifest
import android.content.pm.PackageManager
import android.content.ContentValues
import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.content.res.Configuration
import android.util.Log
import android.view.Choreographer
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ToggleButton
import android.view.ViewGroup
import android.widget.Toast
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.content.res.ColorStateList
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider
import hu.ha8mz.belkarx.databinding.ActivityMainBinding
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityMainBinding
    private var audioRecord: AudioRecord? = null
    private val isRecording = AtomicBoolean(false)
    private var recordingThread: Thread? = null
    @Volatile private var surface: Surface? = null
    // The waterfall is drawn on its own thread with its own Choreographer, so UI work
    // (layout, slider drags, GC pauses on the main thread) cannot delay a frame.
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    @Volatile private var useVsyncRenderLoop = false
    private lateinit var gestureDetector: GestureDetector
    private lateinit var prefs: android.content.SharedPreferences
    private var suppressZoomToggleCallback = false
    private val demodModeLabels = arrayOf("AM", "USB", "LSB")
    private var demodModeIndex = 0
    private val longPressHandler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private var longPressDownX = 0f
    private var longPressDownY = 0f
    private val markerLongPressTimeoutMs = 1000L

    // Decoded text of the CW and RTTY decoders (log for saving, tail shown in the strip).
    private lateinit var cwOutput: DecoderText
    private lateinit var rttyOutput: DecoderText
    private var pendingSaveOutput: DecoderText? = null
    private val cwStatus = FloatArray(6)
    private val rttyStatus = FloatArray(3)
    private var rttyBaudIndex = DEFAULT_RTTY_BAUD_INDEX
    private var rttyShiftIndex = DEFAULT_RTTY_SHIFT_INDEX
    private val rttyBaudSegments = mutableListOf<TextView>()
    private val rttyShiftSegments = mutableListOf<TextView>()
    private val wefaxStatus = IntArray(9)
    private var wefaxStopTones = -1       // stop tone count last seen (-1: not polled yet)
    private var wefaxAutoSavePending = false
    private var wefaxAutoSaveLines = -1   // line count at the previous poll while waiting to save
    /** Audio lost by the recorder since Start (overruns), estimated by [AudioGapMonitor]. */
    @Volatile private var audioLostMs = 0.0
    private var wefaxLpmIndex = DEFAULT_WEFAX_LPM_INDEX
    private var wefaxIocIndex = DEFAULT_WEFAX_IOC_INDEX
    private val wefaxLpmSegments = mutableListOf<TextView>()
    private val wefaxIocSegments = mutableListOf<TextView>()
    private var wefaxGeneration = -1     // rendering shown in the image view
    // Until then a redraw comes from a settings change (not a new image): keep zoom and scroll.
    private var wefaxKeepViewUntilMs = 0L
    private var wefaxRowBuffer = ByteArray(0)
    private lateinit var hfdlOutput: DecoderText
    private val hfdlStatus = FloatArray(7)
    /** Aircraft and ground stations heard on HFDL, shown on the map (kept while the app runs). */
    private val hfdlTraffic = HfdlTraffic()
    private var hfdlMapVersion = -1
    private var hfdlMapRedrawMs = 0L
    private val hfdlMapBackCallback = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showHfdlMap(false)
    }
    private var colorScaleIndex = 0
    private val colorScaleSwatches = mutableListOf<View>()
    private val cwPollHandler = Handler(Looper.getMainLooper())
    private val cwPollRunnable = object : Runnable {
        override fun run() {
            pollCwDecoder()
            cwPollHandler.postDelayed(this, CW_POLL_INTERVAL_MS)
        }
    }
    private val rttyPollRunnable = object : Runnable {
        override fun run() {
            pollRttyDecoder()
            cwPollHandler.postDelayed(this, CW_POLL_INTERVAL_MS)
        }
    }
    private val wefaxPollRunnable = object : Runnable {
        override fun run() {
            pollWefaxDecoder()
            cwPollHandler.postDelayed(this, CW_POLL_INTERVAL_MS)
        }
    }
    private val hfdlPollRunnable = object : Runnable {
        override fun run() {
            pollHfdlDecoder()
            cwPollHandler.postDelayed(this, CW_POLL_INTERVAL_MS)
        }
    }
    private var pendingWefaxPng: ((java.io.OutputStream) -> Unit)? = null
    private val saveWefaxLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
            val writer = pendingWefaxPng
            pendingWefaxPng = null
            if (uri != null && writer != null) writeWefaxPng(uri, writer)
        }
    private val saveLogLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val output = pendingSaveOutput
            pendingSaveOutput = null
            if (uri != null && output != null) writeLog(uri, output)
        }
    private val markerLongPressMoveToleranceMultiplier = 3f
    private val markerLongPressRunnable = Runnable {
        // In CW / RTTY mode the decoder needs the marker: a long press (easy to do by accident
        // while tuning) must not turn it off, which would also stop the decoder. The press simply
        // keeps acting as a marker drag, and the marker still snaps to the signal on release.
        if (decoderOn()) {
            Log.d("BelkaRx", "Waterfall long-press ignored in decoder mode")
            return@Runnable
        }
        longPressTriggered = true
        val newState = !binding.markerToggle.isChecked
        binding.markerToggle.isChecked = newState
        if (newState) {
            setAdjustableMarkerTouchX(longPressDownX)
        }
        Log.d("BelkaRx", "Waterfall long-press: marker toggled to $newState at x=$longPressDownX")
    }
    private var lastRenderFrameNanos = 0L
    private val renderFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            // Runs on the render thread; Choreographer.getInstance() is that thread's instance.
            if (!useVsyncRenderLoop) return
            // At most ~60 frames per second: on a 120 Hz display every second vsync. The
            // waterfall moves ~94 rows per second, smooth at 60 frames; 120 only doubled the cost.
            if (isRecording.get() && surface != null &&
                frameTimeNanos - lastRenderFrameNanos >= MIN_RENDER_INTERVAL_NS
            ) {
                lastRenderFrameNanos = frameTimeNanos
                renderFrame(frameTimeNanos)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Asks for 60 Hz on the waterfall surface, so the display need not run at 120 Hz for it. */
    private fun requestWaterfallFrameRate(surface: Surface) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            surface.setFrameRate(TARGET_FRAME_RATE, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        } catch (e: Exception) {
            Log.w("BelkaRx", "Could not set the waterfall frame rate: ${e.message}")
        }
    }

    private fun startVsyncRenderLoop() {
        if (useVsyncRenderLoop) return
        useVsyncRenderLoop = true
        val handler = renderHandler ?: HandlerThread("BelkaRx-Render", Process.THREAD_PRIORITY_DISPLAY).let { thread ->
            thread.start()
            renderThread = thread
            Handler(thread.looper).also { renderHandler = it }
        }
        handler.post {
            Choreographer.getInstance().removeFrameCallback(renderFrameCallback)
            Choreographer.getInstance().postFrameCallback(renderFrameCallback)
        }
    }

    private fun stopVsyncRenderLoop() {
        if (!useVsyncRenderLoop) return
        useVsyncRenderLoop = false
        renderHandler?.post { Choreographer.getInstance().removeFrameCallback(renderFrameCallback) }
    }

    override fun onDestroy() {
        cwPollHandler.removeCallbacks(cwPollRunnable)
        cwPollHandler.removeCallbacks(rttyPollRunnable)
        cwPollHandler.removeCallbacks(wefaxPollRunnable)
        cwPollHandler.removeCallbacks(hfdlPollRunnable)
        stopVsyncRenderLoop()
        renderHandler?.post { releaseRenderer() }
        renderThread?.quitSafely()
        renderThread = null
        renderHandler = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        
        // Initialize SharedPreferences
        prefs = getSharedPreferences("BelkaRxSettings", Context.MODE_PRIVATE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cwOutput = DecoderText("CW", binding.cwText, binding.cwTextScroll) {
            if (cwStatus[0] > 0f) String.format(Locale.US, "Last speed: %.0f WPM\n", cwStatus[0]) else ""
        }
        rttyOutput = DecoderText("RTTY", binding.rttyText, binding.rttyTextScroll) {
            String.format(
                Locale.US, "Settings: %s Bd, %d Hz shift%s\n",
                RTTY_BAUD_LABELS[rttyBaudIndex], RTTY_SHIFTS[rttyShiftIndex],
                if (binding.rttyInvertToggle.isChecked) ", inverted" else "",
            )
        }
        // The decoder stamps every message with the UTC time itself.
        hfdlOutput = DecoderText("HFDL", binding.hfdlText, binding.hfdlTextScroll, stampPauses = false) {
            String.format(
                Locale.US, "Frames: %d decoded, %d failed; aircraft: %d (%d with position); times in UTC\n",
                hfdlStatus[0].toInt(), hfdlStatus[1].toInt(), hfdlTraffic.aircraft.size, hfdlTraffic.withPosition,
            )
        }
        
        // Hide the action bar to save space
        supportActionBar?.hide()

        // Setup gesture detector for surface double-tap
        gestureDetector = GestureDetector(this, GestureListener())

        // Set initial fullscreen mode based on orientation
        updateFullscreenMode(resources.configuration.orientation)

        binding.waterfallSurface.holder.addCallback(this)
        binding.waterfallSurface.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)

            val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
            val longPressMoveTolerance = touchSlop * markerLongPressMoveToleranceMultiplier
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    longPressDownX = event.x
                    longPressDownY = event.y
                    longPressTriggered = false
                    longPressHandler.removeCallbacks(markerLongPressRunnable)
                    longPressHandler.postDelayed(markerLongPressRunnable, markerLongPressTimeoutMs)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.x - longPressDownX) > longPressMoveTolerance ||
                        kotlin.math.abs(event.y - longPressDownY) > longPressMoveTolerance) {
                        longPressHandler.removeCallbacks(markerLongPressRunnable)
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(markerLongPressRunnable)
                    // With CW or RTTY on, releasing the marker snaps it onto the nearest signal
                    // (in RTTY mode: the center of the nearest mark/space pair). Not for WEFAX:
                    // its spectrum follows the picture, there is no steady carrier to snap to.
                    if (event.actionMasked == MotionEvent.ACTION_UP && !longPressTriggered &&
                        binding.markerToggle.isChecked &&
                        (binding.cwToggle.isChecked || binding.rttyToggle.isChecked)) {
                        snapMarkerToPeak()
                    }
                }
            }

            if (binding.markerToggle.isChecked) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_MOVE -> {
                        if (!longPressTriggered) {
                            setAdjustableMarkerTouchX(event.x)
                        }
                    }
                }
            }
            true
        }
        
        setupColorScaleSwatches()

        binding.toggleControlsButton.setOnClickListener {
            val button = binding.toggleControlsButton
            val controlsContainer = binding.controlsContainer
            if (controlsContainer.visibility == View.VISIBLE) {
                controlsContainer.visibility = View.GONE
                button.setImageResource(R.drawable.ic_chevron_down)
                button.contentDescription = "Show controls"
            } else {
                controlsContainer.visibility = View.VISIBLE
                button.setImageResource(R.drawable.ic_chevron_up)
                button.contentDescription = "Hide controls"
            }
        }

        binding.startStopButton.setOnClickListener {
            if (isRecording.get()) {
                stopRecording()
            } else {
                if (checkPermission()) {
                    startRecording()
                } else {
                    requestPermission()
                }
            }
        }

        binding.sensitivitySeekBar.addOnChangeListener { _: Slider, value: Float, fromUser: Boolean ->
            setSensitivity(value.toInt())
            if (fromUser) saveSettings()
        }

        binding.contrastSeekBar.addOnChangeListener { _: Slider, value: Float, fromUser: Boolean ->
            setContrast(value.toInt())
            if (fromUser) saveSettings()
        }

        binding.swapIQToggle.setOnCheckedChangeListener { _, isChecked ->
            setSwapIQ(isChecked)
            saveSettings()
            Log.d("BelkaRx", "Swap I/Q checkbox changed: $isChecked")
        }

        binding.zoomToggle.setOnCheckedChangeListener { _, isChecked ->
            if (suppressZoomToggleCallback) {
                return@setOnCheckedChangeListener
            }
            setZoom(isChecked)
            saveSettings()
            Log.d("BelkaRx", "Zoom checkbox changed: $isChecked")
        }

        binding.showSpectrumToggle.setOnCheckedChangeListener { _, isChecked ->
            setShowSpectrum(isChecked)
            updateSpectrumOptionControlsEnabled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "Show spectrum checkbox changed: $isChecked")
        }

        binding.markerToggle.setOnCheckedChangeListener { _, isChecked ->
            setAdjustableMarkerEnabled(isChecked)
            // The decoders listen at the marker, so they cannot run without one.
            if (!isChecked && binding.cwToggle.isChecked) {
                binding.cwToggle.isChecked = false
            }
            if (!isChecked && binding.rttyToggle.isChecked) {
                binding.rttyToggle.isChecked = false
            }
            if (!isChecked && binding.wefaxToggle.isChecked) {
                binding.wefaxToggle.isChecked = false
            }
            if (!isChecked && binding.hfdlToggle.isChecked) {
                binding.hfdlToggle.isChecked = false
            }
            saveSettings()
            Log.d("BelkaRx", "Marker checkbox changed: $isChecked")
        }

        binding.cwToggle.setOnCheckedChangeListener { _, isChecked ->
            applyCwEnabled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "CW decoder changed: $isChecked")
        }

        binding.rttyToggle.setOnCheckedChangeListener { _, isChecked ->
            applyRttyEnabled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "RTTY decoder changed: $isChecked")
        }

        binding.wefaxToggle.setOnCheckedChangeListener { _, isChecked ->
            applyWefaxEnabled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "WEFAX decoder changed: $isChecked")
        }

        binding.hfdlToggle.setOnCheckedChangeListener { _, isChecked ->
            applyHfdlEnabled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "HFDL decoder changed: $isChecked")
        }

        // The panels sit on the waterfall: touches on their background must not reach it (and
        // move the marker). Their own controls still get the touches first.
        for (panel in listOf(binding.cwPanel, binding.rttyPanel, binding.wefaxPanel, binding.hfdlPanel)) {
            panel.setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                true
            }
        }
        binding.cwPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateOverlayInset() }
        binding.rttyPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateOverlayInset() }
        binding.wefaxPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateOverlayInset() }
        binding.hfdlPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateOverlayInset() }
        setupResizeHandles()
        // The waterfall's height (controls shown or hidden, rotation) caps the WEFAX panel.
        binding.waterfallSurface.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) binding.waterfallSurface.post {
                updateWefaxPanelHeight()
                applyTextStripHeights()
            }
        }

        binding.cwScope.source = { levels, total -> cwGetScope(levels, total) }
        binding.cwScope.onAutoChanged = { enabled ->
            setCwAutoThreshold(enabled)
            // Switching Auto off keeps the line where it was: that becomes the manual value.
            if (!enabled) setCwThresholdDb(binding.cwScope.thresholdDb)
            prefs.edit()
                .putBoolean("cwThresholdAuto", enabled)
                .putFloat("cwThresholdDb", binding.cwScope.thresholdDb)
                .apply()
        }
        binding.cwScope.onThresholdChanged = { db, finished ->
            setCwThresholdDb(db)
            if (finished) prefs.edit().putFloat("cwThresholdDb", db).apply()
        }

        binding.cwClearButton.setOnClickListener {
            cwPollText()  // drop anything not shown yet
            cwOutput.clear()
        }
        binding.cwSaveButton.setOnClickListener { saveLog(cwOutput) }

        setupRttyControls()
        setupWefaxControls()
        setupHfdlControls()

        // AM / USB / LSB in the bottom bar: one is always selected (tapping it again keeps it).
        demodItems().forEachIndexed { index, item ->
            item.setOnClickListener {
                demodModeIndex = index
                updateDemodModeButtonText()
                setDemodMode(demodModeIndex)
                saveSettings()
                Log.d("BelkaRx", "Demod mode changed: ${demodModeLabels[demodModeIndex]}")
            }
        }

        binding.spectrumFilledToggle.setOnCheckedChangeListener { _, isChecked ->
            setSpectrumFilled(isChecked)
            saveSettings()
            Log.d("BelkaRx", "Spectrum filled checkbox changed: $isChecked")
        }

        binding.spectrumConstantColorToggle.setOnCheckedChangeListener { _, isChecked ->
            setSpectrumConstantColor(isChecked)
            saveSettings()
            Log.d("BelkaRx", "Spectrum constant color checkbox changed: $isChecked")
        }


        // Load saved settings
        loadSettings()

        setSensitivity(binding.sensitivitySeekBar.value.toInt())
        setContrast(binding.contrastSeekBar.value.toInt())
        setSwapIQ(binding.swapIQToggle.isChecked)
        setZoom(binding.zoomToggle.isChecked)
        setFixedWindowEnabled(true)
        setShowSpectrum(binding.showSpectrumToggle.isChecked)
        setAdjustableMarkerEnabled(binding.markerToggle.isChecked)
        setDemodMode(demodModeIndex)
        setSpectrumFilled(binding.spectrumFilledToggle.isChecked)
        setSpectrumConstantColor(binding.spectrumConstantColorToggle.isChecked)
        setColorScale(colorScaleIndex)
        updateSpectrumOptionControlsEnabled(binding.showSpectrumToggle.isChecked)
        applyCwEnabled(binding.cwToggle.isChecked)
        applyRttyEnabled(binding.rttyToggle.isChecked)
        applyWefaxEnabled(binding.wefaxToggle.isChecked)
        applyHfdlEnabled(binding.hfdlToggle.isChecked)
        Log.d("BelkaRx", "Initial UI setup: Swap I/Q=${binding.swapIQToggle.isChecked}")


    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateFullscreenMode(newConfig.orientation)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    private fun decoderOn() =
        binding.cwToggle.isChecked || binding.rttyToggle.isChecked || binding.wefaxToggle.isChecked ||
            binding.hfdlToggle.isChecked

    /** The decoders listen at the marker: while one is on, the Marker button cannot turn it off. */
    private fun updateMarkerToggleEnabled() {
        binding.markerToggle.isEnabled = !decoderOn()
    }

    /** The waterfall overlay keeps the marker above the visible decoder strip. */
    private fun updateOverlayInset() {
        val panel = listOf(binding.cwPanel, binding.rttyPanel, binding.wefaxPanel, binding.hfdlPanel)
            .firstOrNull { it.visibility == View.VISIBLE }
        setOverlayBottomInset(panel?.height ?: 0)  // a panel just shown updates again after layout
    }

    /** One decoder at a time: they share the marker and the strip at the bottom. */
    private fun turnOffOtherDecoders(keep: ToggleButton) {
        for (toggle in listOf(binding.cwToggle, binding.rttyToggle, binding.wefaxToggle, binding.hfdlToggle)) {
            if (toggle !== keep && toggle.isChecked) toggle.isChecked = false
        }
    }

    private fun applyCwEnabled(enabled: Boolean) {
        if (enabled) turnOffOtherDecoders(binding.cwToggle)
        // The decoder listens at the marker, so turning CW on also turns the marker on.
        if (enabled && !binding.markerToggle.isChecked) {
            binding.markerToggle.isChecked = true
        }
        setCwEnabled(enabled)
        updateMarkerToggleEnabled()
        binding.cwPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        // Once laid out, keep the panel within the waterfall.
        if (enabled) binding.cwPanel.post { applyTextStripHeights() }
        binding.cwScope.running = enabled
        updateOverlayInset()
        cwPollHandler.removeCallbacks(cwPollRunnable)
        if (enabled) {
            cwPollHandler.post(cwPollRunnable)
        } else {
            setIndicatorColor(binding.cwKeyIndicator, CW_COLOR_IDLE)
        }
    }

    private fun pollCwDecoder() {
        val text = cwPollText()
        if (text.isNotEmpty()) cwOutput.append(text)

        cwGetStatus(cwStatus)
        binding.cwScope.cutDb = cwStatus[4]
        binding.cwScope.autoThresholdDb = cwStatus[5]
        val wpm = cwStatus[0]
        binding.cwWpmText.text = if (wpm > 0f) String.format(Locale.US, "%.0f WPM", wpm) else "-- WPM"
        val color = when {
            cwStatus[2] > 0.5f -> CW_COLOR_KEY_DOWN
            cwStatus[3] > 0.5f -> CW_COLOR_SIGNAL
            else -> CW_COLOR_IDLE
        }
        setIndicatorColor(binding.cwKeyIndicator, color)
    }

    private fun applyRttyEnabled(enabled: Boolean) {
        if (enabled) turnOffOtherDecoders(binding.rttyToggle)
        // The decoder is centered on the marker, so turning RTTY on also turns the marker on.
        if (enabled && !binding.markerToggle.isChecked) {
            binding.markerToggle.isChecked = true
        }
        setRttyEnabled(enabled)
        updateMarkerToggleEnabled()
        binding.rttyPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) binding.rttyPanel.post { applyTextStripHeights() }
        binding.rttyScope.running = enabled
        updateOverlayInset()
        cwPollHandler.removeCallbacks(rttyPollRunnable)
        if (enabled) {
            cwPollHandler.post(rttyPollRunnable)
        } else {
            setIndicatorColor(binding.rttySignalIndicator, CW_COLOR_IDLE)
        }
    }

    /** Baud rate and shift choices, Invert, the tuning scope source, Clear and Save. */
    private fun setupRttyControls() {
        buildSegments(binding.rttyBaudRow, RTTY_BAUD_LABELS, RTTY_BAUD_LABELS.map { "$it baud" }, rttyBaudSegments) {
            rttyBaudIndex = it
            applyRttyParams()
            saveSettings()
        }
        buildSegments(
            binding.rttyShiftRow, RTTY_SHIFTS.map { it.toString() }.toTypedArray(),
            RTTY_SHIFTS.map { "$it hertz shift" }, rttyShiftSegments,
        ) {
            rttyShiftIndex = it
            applyRttyParams()
            saveSettings()
        }
        binding.rttyInvertToggle.setOnCheckedChangeListener { _, _ ->
            applyRttyParams()
            saveSettings()
        }
        binding.rttyScope.source = { xy -> rttyGetScope(xy) }
        binding.rttyClearButton.setOnClickListener {
            rttyPollText()  // drop anything not shown yet
            rttyOutput.clear()
        }
        binding.rttySaveButton.setOnClickListener { saveLog(rttyOutput) }
        applyRttyParams()
    }

    private fun applyRttyParams() {
        showSelectedSegment(rttyBaudSegments, rttyBaudIndex)
        showSelectedSegment(rttyShiftSegments, rttyShiftIndex)
        setRttyParams(RTTY_BAUDS[rttyBaudIndex], RTTY_SHIFTS[rttyShiftIndex].toFloat(), binding.rttyInvertToggle.isChecked)
    }

    private fun pollRttyDecoder() {
        val text = rttyPollText()
        if (text.isNotEmpty()) rttyOutput.append(text)

        rttyGetStatus(rttyStatus)
        val signal = rttyStatus[1] > 0.5f
        binding.rttyScope.signal = signal
        binding.rttySnrText.text =
            if (isRecording.get()) String.format(Locale.US, "%.0f dB", rttyStatus[0]) else "-- dB"
        // Squelch open: the dot shows the current bit (green mark, orange space).
        val color = when {
            !signal -> CW_COLOR_IDLE
            rttyStatus[2] > 0.5f -> RttyScopeView.MARK_COLOR
            else -> RttyScopeView.SPACE_COLOR
        }
        setIndicatorColor(binding.rttySignalIndicator, color)
    }

    private fun applyWefaxEnabled(enabled: Boolean) {
        if (enabled) turnOffOtherDecoders(binding.wefaxToggle)
        // The decoder is centered on the marker, so turning WEFAX on also turns the marker on.
        if (enabled && !binding.markerToggle.isChecked) {
            binding.markerToggle.isChecked = true
        }
        // Turning the decoder off ends a recording; the image stays until a new one starts.
        if (!enabled) wefaxStop()
        setWefaxEnabled(enabled)
        updateMarkerToggleEnabled()
        binding.wefaxPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        // The landscape height depends on the measured controls: set it again after layout.
        if (enabled) binding.wefaxPanel.post { updateWefaxPanelHeight() }
        updateOverlayInset()
        cwPollHandler.removeCallbacks(wefaxPollRunnable)
        if (enabled) {
            cwPollHandler.post(wefaxPollRunnable)
        } else {
            setIndicatorColor(binding.wefaxStateIndicator, CW_COLOR_IDLE)
        }
    }

    private fun applyHfdlEnabled(enabled: Boolean) {
        if (enabled) turnOffOtherDecoders(binding.hfdlToggle)
        // The decoder is centered on the marker, so turning HFDL on also turns the marker on.
        if (enabled && !binding.markerToggle.isChecked) {
            binding.markerToggle.isChecked = true
        }
        setHfdlEnabled(enabled)
        updateMarkerToggleEnabled()
        binding.hfdlPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) binding.hfdlPanel.post { applyTextStripHeights() }
        if (!enabled) showHfdlMap(false)
        updateOverlayInset()
        cwPollHandler.removeCallbacks(hfdlPollRunnable)
        if (enabled) {
            cwPollHandler.post(hfdlPollRunnable)
        } else {
            setIndicatorColor(binding.hfdlStateIndicator, CW_COLOR_IDLE)
        }
    }

    /** Clear, Save, the map and its buttons. */
    private fun setupHfdlControls() {
        hfdlTraffic.loadStations(hfdlGroundStations())
        binding.hfdlMap.traffic = hfdlTraffic
        binding.hfdlMap.onSelectionChanged = { showHfdlAircraft(it) }
        binding.hfdlClearButton.setOnClickListener {
            hfdlPollText()  // drop anything not shown yet
            hfdlOutput.clear()
        }
        binding.hfdlSaveButton.setOnClickListener { saveLog(hfdlOutput) }
        binding.hfdlMapButton.setOnClickListener { showHfdlMap(true) }
        binding.hfdlInfoButton.setOnClickListener { showFrequencyInfo("HFDL frequencies", HFDL_FREQUENCY_INFO) }
        binding.hfdlMapCloseButton.setOnClickListener { showHfdlMap(false) }
        binding.hfdlMapFitButton.setOnClickListener { binding.hfdlMap.fitAll() }
        binding.hfdlMapClearButton.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Clear the map?")
                .setMessage("Every aircraft heard so far is forgotten.")
                .setPositiveButton("Clear") { _, _ ->
                    hfdlTraffic.clear()
                    hfdlClearAircraft()
                    binding.hfdlMap.select(null)
                    updateHfdlMap(force = true)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        onBackPressedDispatcher.addCallback(this, hfdlMapBackCallback)
    }

    private fun showHfdlMap(show: Boolean) {
        val overlay = binding.hfdlMapOverlay
        if (show == (overlay.visibility == View.VISIBLE)) return
        overlay.visibility = if (show) View.VISIBLE else View.GONE
        hfdlMapBackCallback.isEnabled = show
        if (show) {
            updateHfdlMap(force = true)
            binding.hfdlMap.fitAll()
        }
    }

    /** Title counts, the selected aircraft's card, and a redraw when the traffic changed. */
    private fun updateHfdlMap(force: Boolean = false) {
        if (binding.hfdlMapOverlay.visibility != View.VISIBLE) return
        val now = System.currentTimeMillis()
        if (!force && hfdlTraffic.version == hfdlMapVersion && now - hfdlMapRedrawMs < HFDL_MAP_REFRESH_MS) return
        hfdlMapVersion = hfdlTraffic.version
        hfdlMapRedrawMs = now
        val heard = hfdlTraffic.stations.values.count {
            it.heardMs > 0 && now - it.heardMs < HfdlMapView.STATION_HEARD_MS
        }
        setTextIfChanged(
            binding.hfdlMapTitle,
            "HFDL · ${hfdlTraffic.withPosition} on map, ${hfdlTraffic.aircraft.size} heard · " +
                "$heard ground station" + (if (heard == 1) "" else "s") + " active",
        )
        val selected = binding.hfdlMap.selectedKey?.let { hfdlTraffic.aircraft[it] }
        if (binding.hfdlMap.selectedKey != null && selected == null) binding.hfdlMap.select(null)
        showHfdlAircraft(selected)
        binding.hfdlMap.invalidate()
    }

    private fun showHfdlAircraft(ac: HfdlTraffic.Aircraft?) {
        val info = binding.hfdlMapInfo
        if (ac == null) {
            info.visibility = View.GONE
            return
        }
        val now = System.currentTimeMillis()
        val utc = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        fun ago(ms: Long): String {
            val minutes = (now - ms) / 60_000
            return if (minutes < 1) "just now" else if (minutes < 120) "$minutes min ago" else "${minutes / 60} h ago"
        }
        val text = buildString {
            append(ac.flight.ifEmpty { "Flight ?" })
            if (ac.reg.isNotEmpty()) append(" · ").append(ac.reg)
            if (ac.icao.isNotEmpty()) append(" · ICAO ").append(ac.icao)
            ac.lastPosition?.let { p ->
                append('\n').append(
                    String.format(
                        Locale.US, "%.3f%c %.3f%c · %s UTC (%s) · %s",
                        kotlin.math.abs(p.lat), if (p.lat >= 0) 'N' else 'S',
                        kotlin.math.abs(p.lon), if (p.lon >= 0) 'E' else 'W',
                        utc.format(Date(p.timeMs)), ago(p.timeMs), p.source,
                    ),
                )
                ac.heading()?.let { append(String.format(Locale.US, " · course %03.0f°", (it + 360f) % 360f)) }
            }
            append('\n').append("${ac.track.size} positions, ${ac.messages} messages, last heard ${ago(ac.lastSeenMs)}")
            hfdlTraffic.stations[ac.gsId]?.let { append(" via ").append(it.shortName) }
        }
        setTextIfChanged(info, text)
        info.visibility = View.VISIBLE
    }

    private fun pollHfdlDecoder() {
        val text = hfdlPollText()
        if (text.isNotEmpty()) hfdlOutput.append(text)
        val events = hfdlPollEvents()
        if (events.isNotEmpty()) hfdlTraffic.apply(events, System.currentTimeMillis())
        updateHfdlMap()

        val previousOk = hfdlStatus[0]
        val previousBad = hfdlStatus[1]
        hfdlGetStatus(hfdlStatus)
        val now = System.currentTimeMillis()
        if (hfdlStatus[0] > previousOk) hfdlLastResult = HFDL_COLOR_DECODED to now
        if (hfdlStatus[1] > previousBad) hfdlLastResult = HFDL_COLOR_FAILED to now
        val ok = hfdlStatus[0].toInt()
        val bad = hfdlStatus[1].toInt()
        val status = buildString {
            if (!isRecording.get()) append("Audio off · ")
            append(String.format(Locale.US, "%d decoded, %d failed", ok, bad))
            if (ok > 0) {
                append(String.format(Locale.US, " · last %.0f bps, %.0f dB", hfdlStatus[2], hfdlStatus[3]))
            }
            if (hfdlStatus[5] > 0.5f) {
                append(String.format(Locale.US, " · receiving (%+.0f Hz)", hfdlStatus[4]))
            }
            append(" · ${hfdlTraffic.withPosition}/${hfdlTraffic.aircraft.size} aircraft on map")
        }
        setTextIfChanged(binding.hfdlStatusText, status)
        val (flashColor, flashMs) = hfdlLastResult
        val color = when {
            now - flashMs < HFDL_FLASH_MS -> flashColor
            hfdlStatus[5] > 0.5f -> HFDL_COLOR_FRAME
            else -> CW_COLOR_IDLE
        }
        setIndicatorColor(binding.hfdlStateIndicator, color)
    }

    /** Color and time of the last frame result, for the status dot. */
    private var hfdlLastResult = CW_COLOR_IDLE to 0L

    /** LPM and IOC choices, slant, Auto, Invert, Start/Stop, Save, Clear and the image gestures. */
    private fun setupWefaxControls() {
        buildSegments(
            binding.wefaxLpmRow, WEFAX_LPMS.map { it.toString() }.toTypedArray(),
            WEFAX_LPMS.map { "$it lines per minute" }, wefaxLpmSegments,
        ) {
            wefaxLpmIndex = it
            applyWefaxParams()
            saveSettings()
        }
        buildSegments(
            binding.wefaxIocRow, WEFAX_IOCS.map { it.toString() }.toTypedArray(),
            WEFAX_IOCS.map { "index of cooperation $it" }, wefaxIocSegments,
        ) {
            wefaxIocIndex = it
            applyWefaxParams()
            saveSettings()
        }
        binding.wefaxInvertToggle.setOnCheckedChangeListener { _, _ ->
            applyWefaxParams()
            saveSettings()
        }
        binding.wefaxAutoToggle.setOnCheckedChangeListener { _, _ ->
            applyWefaxParams()
            saveSettings()
        }
        bindWefaxRedrawSlider(binding.wefaxSlantSlider)
        bindWefaxRedrawSlider(binding.wefaxShiftSlider)
        binding.wefaxStartButton.setOnClickListener {
            val state = wefaxStatus[0]
            if (state == WEFAX_STATE_START_TONE || state == WEFAX_STATE_RECEIVING) {
                wefaxStop()
            } else {
                confirmDropWefaxImage("Start a new image?") {
                    wefaxKeepViewUntilMs = 0L
                    wefaxStart()
                }
            }
            pollWefaxDecoder()
        }
        binding.wefaxClearButton.setOnClickListener {
            confirmDropWefaxImage("Clear the image?") {
                wefaxKeepViewUntilMs = 0L
                wefaxClear()
                pollWefaxDecoder()
            }
        }
        binding.wefaxSaveButton.setOnClickListener { saveWefaxImage() }
        binding.wefaxInfoButton.setOnClickListener { showFrequencyInfo("WEFAX stations", WEFAX_FREQUENCY_INFO) }
        binding.wefaxImage.onLineStartPicked = { line, fraction ->
            keepWefaxViewOnRedraw()
            wefaxSetLineStart(wefaxGeneration, line, fraction)
            Toast.makeText(this, "Left edge of the image set", Toast.LENGTH_SHORT).show()
        }
        showWefaxSlant()
        applyWefaxParams()
    }

    /**
     * Slant and Shift: the label follows the thumb; the image is rendered again (whole image)
     * only when the thumb is let go, or at once for a change not made by dragging.
     */
    private fun bindWefaxRedrawSlider(slider: Slider) {
        var dragging = false
        slider.addOnChangeListener { _: Slider, _: Float, fromUser: Boolean ->
            showWefaxSlant()
            if (!fromUser || !dragging) {
                applyWefaxParams()
                if (fromUser) saveSettings()
            }
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                dragging = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                dragging = false
                applyWefaxParams()
                saveSettings()
            }
        })
    }

    private fun showWefaxSlant() {
        binding.wefaxSlantText.text =
            String.format(Locale.US, "Slant %+d", binding.wefaxSlantSlider.value.toInt())
        binding.wefaxShiftText.text =
            String.format(Locale.US, "Shift %+.1f%%", binding.wefaxShiftSlider.value)
    }

    private fun keepWefaxViewOnRedraw() {
        wefaxKeepViewUntilMs = System.currentTimeMillis() + 1500L
    }

    private fun applyWefaxParams() {
        keepWefaxViewOnRedraw()
        showSelectedSegment(wefaxLpmSegments, wefaxLpmIndex)
        showSelectedSegment(wefaxIocSegments, wefaxIocIndex)
        setWefaxParams(
            WEFAX_LPMS[wefaxLpmIndex], WEFAX_IOCS[wefaxIocIndex], binding.wefaxInvertToggle.isChecked,
            binding.wefaxSlantSlider.value, binding.wefaxShiftSlider.value / 100f,
            binding.wefaxAutoToggle.isChecked,
        )
    }

    /** Runs [action] at once if there is no image, otherwise after the user confirms. */
    private fun confirmDropWefaxImage(title: String, action: () -> Unit) {
        if (binding.wefaxImage.lineCount == 0) {
            action()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("The current image is dropped. Save it first if you want to keep it.")
            .setPositiveButton("OK") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pollWefaxDecoder() {
        wefaxGetStatus(wefaxStatus)
        val state = wefaxStatus[0]
        val phasing = wefaxStatus[1]
        val lines = wefaxStatus[2]
        val width = wefaxStatus[3]
        val generation = wefaxStatus[4]
        val aptTone = wefaxStatus[5]
        val ioc = wefaxStatus[6]
        val seconds = wefaxStatus[7] / 10
        val stopTones = wefaxStatus[8]

        // New lines; the whole image again when it was rendered again (settings changed).
        val image = binding.wefaxImage
        if (generation != wefaxGeneration || width != image.imageWidth) {
            // A redraw asked for here (settings, left edge) keeps the zoom and scroll position.
            image.reset(width, keepView = System.currentTimeMillis() < wefaxKeepViewUntilMs)
            wefaxGeneration = generation
        }
        if (wefaxRowBuffer.size < width * WEFAX_COPY_LINES) wefaxRowBuffer = ByteArray(width * WEFAX_COPY_LINES)
        var chunks = 0
        while (image.lineCount < lines && chunks++ < 32) {
            val count = wefaxCopyRows(generation, image.lineCount, width, wefaxRowBuffer)
            if (count < 0) {
                wefaxGeneration = -1  // rendered again meanwhile: start over at the next poll
                break
            }
            if (count == 0) break
            image.appendLines(wefaxRowBuffer, count)
        }

        // The APT stop tone ended a recording: save the image once it is complete (rendered again
        // without the tone, all lines in the view, and no new lines since the previous poll).
        if (wefaxStopTones >= 0 && stopTones != wefaxStopTones) {
            wefaxAutoSavePending = true
            wefaxAutoSaveLines = -1
        }
        wefaxStopTones = stopTones
        if (wefaxAutoSavePending) {
            when {
                state != WEFAX_STATE_STOPPED -> wefaxAutoSavePending = false  // a new image started
                lines > 0 && image.lineCount >= lines && lines == wefaxAutoSaveLines -> {
                    wefaxAutoSavePending = false
                    saveWefaxImage(automatic = true)
                }
                else -> wefaxAutoSaveLines = lines
            }
        }

        // An APT start tone selects the IOC.
        val iocIndex = WEFAX_IOCS.indexOf(ioc)
        if (iocIndex >= 0 && iocIndex != wefaxIocIndex) {
            wefaxIocIndex = iocIndex
            showSelectedSegment(wefaxIocSegments, wefaxIocIndex)
            saveSettings()
        }

        val recording = state == WEFAX_STATE_START_TONE || state == WEFAX_STATE_RECEIVING
        setTextIfChanged(binding.wefaxStartButton, if (recording) "Stop" else "Start")
        val duration = String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
        val phasingText = when (phasing) {
            1 -> " · phasing"
            2 -> " · phasing, aligned"
            else -> ""
        }
        val statusText = when (state) {
            WEFAX_STATE_START_TONE -> "Start tone (IOC $ioc), waiting for phasing"
            WEFAX_STATE_RECEIVING ->
                "Receiving $duration · $lines lines$phasingText" + if (aptTone == 450) " · stop tone" else ""
            WEFAX_STATE_STOPPED -> "Stopped · $lines lines ($duration)"
            else -> if (binding.wefaxAutoToggle.isChecked) "Waiting for a start tone" else "Idle"
        } + (if (!isRecording.get() && recording) " · audio off" else "") +
            // Lost audio shifts the lines: worth knowing while receiving. Below ~20 ms the
            // estimate is only the timestamps' jitter.
            (if (recording && audioLostMs >= 20.0) String.format(Locale.US, " · %.0f ms audio lost", audioLostMs) else "")
        setTextIfChanged(binding.wefaxStatusText, statusText)
        image.hint = if (binding.wefaxAutoToggle.isChecked) {
            "Auto: the image starts on the APT start tone"
        } else {
            "Tune the marker to the signal center, then Start"
        }
        val color = when (state) {
            WEFAX_STATE_START_TONE -> WEFAX_COLOR_TONE
            WEFAX_STATE_RECEIVING -> if (phasing == 1 || phasing == 2) WEFAX_COLOR_TONE else CW_COLOR_KEY_DOWN
            WEFAX_STATE_STOPPED -> WEFAX_COLOR_STOPPED
            else -> CW_COLOR_IDLE
        }
        setIndicatorColor(binding.wefaxStateIndicator, color)
    }

    /** Stations and frequencies worth trying (the decoder panels' info button), in a fixed-width font. */
    private fun showFrequencyInfo(title: String, text: String) {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("OK", null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
    }

    /** Status dots: polled 10 times a second, and each new tint redraws the whole panel. */
    private fun setIndicatorColor(view: View, color: Int) {
        if (view.backgroundTintList?.defaultColor != color) view.backgroundTintList = ColorStateList.valueOf(color)
    }

    /** Polled labels: setting the same text again would still lay the panel out again. */
    private fun setTextIfChanged(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    /** [automatic]: saved on the APT stop tone (no file picker on Android 9, only a hint). */
    private fun saveWefaxImage(automatic: Boolean = false) {
        if (binding.wefaxImage.lineCount == 0) {
            if (!automatic) Toast.makeText(this, "No image yet", Toast.LENGTH_SHORT).show()
            return
        }
        val writer = binding.wefaxImage.pngWriter()
        val name = saveFileName("FAX", "png")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToPublicFolder(name, "image/png", Environment.DIRECTORY_PICTURES, "FAX image", writer)
        } else if (automatic) {
            Toast.makeText(this, "Image complete: tap Save to keep it", Toast.LENGTH_LONG).show()
        } else {
            // Android 9 has no app folder without a storage permission: let the user pick the place.
            pendingWefaxPng = writer
            saveWefaxLauncher.launch(name)
        }
    }

    /** File name of a saved image or log: app, mode (FAX / CW / RTTY), date and time. */
    private fun saveFileName(mode: String, extension: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "BelkaRx-$mode-$stamp.$extension"
    }

    /**
     * Saves without asking into the shared "<directory>/BelkaRx" folder (Pictures for images,
     * Documents for logs), where file managers and the gallery find it. Writes off the UI thread;
     * a toast tells where the file went.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToPublicFolder(
        name: String, mimeType: String, directory: String, what: String,
        write: (java.io.OutputStream) -> Unit,
    ) {
        val folder = "$directory/$SAVE_FOLDER"
        val resolver = contentResolver
        Thread {
            val collection = if (mimeType.startsWith("image/")) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)  // hidden from other apps until written
            }
            var uri: Uri? = null
            val ok = try {
                val inserted = resolver.insert(collection, values)
                    ?: throw java.io.IOException("MediaStore refused $name")
                uri = inserted
                resolver.openOutputStream(inserted)?.use { write(it) }
                    ?: throw java.io.IOException("No output stream for $name")
                resolver.update(inserted, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
                true
            } catch (e: Exception) {
                Log.e("BelkaRx", "Saving $name failed: ${e.message}")
                uri?.let { runCatching { resolver.delete(it, null, null) } }
                false
            }
            runOnUiThread {
                Toast.makeText(
                    this, if (ok) "$what saved to $folder" else "Could not save the $what",
                    if (ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    private fun writeWefaxPng(uri: Uri, writer: (java.io.OutputStream) -> Unit) {
        // Compressing a 20-minute chart takes a moment: off the UI thread.
        Thread {
            val ok = try {
                contentResolver.openOutputStream(uri)?.use { writer(it) } != null
            } catch (e: Exception) {
                Log.e("BelkaRx", "Saving WEFAX image failed: ${e.message}")
                false
            }
            runOnUiThread {
                Toast.makeText(
                    this, if (ok) "WEFAX image saved" else "Could not save the WEFAX image",
                    if (ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    /**
     * A row of connected choices (one selected), like a segmented button: the row's outline color
     * shows through the 2dp gaps between the segments. [onSelect] gets the index of the tapped one.
     */
    private fun buildSegments(
        row: LinearLayout,
        labels: Array<String>,
        descriptions: List<String>,
        out: MutableList<TextView>,
        onSelect: (Int) -> Unit,
    ) {
        row.removeAllViews()
        out.clear()
        row.background = GradientDrawable().apply {
            cornerRadius = dp(7).toFloat()
            setColor(ContextCompat.getColor(this@MainActivity, R.color.control_outline))
        }
        row.setPadding(dp(2), dp(2), dp(2), dp(2))
        labels.forEachIndexed { index, label ->
            val segment = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                contentDescription = descriptions[index]
                isClickable = true
                isFocusable = true
                setOnClickListener { onSelect(index) }
            }
            row.addView(segment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = if (index == 0) 0 else dp(2)
            })
            out.add(segment)
        }
    }

    private fun showSelectedSegment(segments: List<TextView>, selected: Int) {
        val primary = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorPrimary)
        val onPrimary = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnPrimary)
        val fill = ContextCompat.getColor(this, R.color.control_fill)
        // Rounder on the outer ends of the group, nearly square between the segments.
        val outer = dp(5).toFloat()
        val inner = dp(2).toFloat()
        segments.forEachIndexed { index, segment ->
            val isSelected = index == selected
            segment.isSelected = isSelected  // TalkBack reads "selected"
            val start = if (index == 0) outer else inner
            val end = if (index == segments.lastIndex) outer else inner
            segment.background = GradientDrawable().apply {
                // top-left, top-right, bottom-right, bottom-left (x, y pairs)
                cornerRadii = floatArrayOf(start, start, end, end, end, end, start, start)
                setColor(if (isSelected) primary else fill)
            }
            segment.setTextColor(if (isSelected) onPrimary else Color.WHITE)
        }
    }

    private fun saveLog(output: DecoderText) {
        if (output.isEmpty()) {
            Toast.makeText(this, "Nothing decoded yet", Toast.LENGTH_SHORT).show()
            return
        }
        val name = saveFileName(output.mode, "txt")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val content = logContent(output).toByteArray(Charsets.UTF_8)
            saveToPublicFolder(name, "text/plain", Environment.DIRECTORY_DOCUMENTS, "${output.mode} log") {
                it.write(content)
            }
        } else {
            pendingSaveOutput = output
            saveLogLauncher.launch(name)
        }
    }

    private fun logContent(output: DecoderText) = buildString {
        append("BelkaRx ${output.mode} log\n")
        append("Saved: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
        append(output.details())
        append('\n')
        append(output.log)
        append('\n')
    }

    private fun writeLog(uri: Uri, output: DecoderText) {
        val content = logContent(output)
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "${output.mode} log saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e("BelkaRx", "Saving ${output.mode} log failed: ${e.message}")
            Toast.makeText(this, "Could not save the ${output.mode} log", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Estimates the audio the recorder dropped (overruns): the recorder's own frame counter
     * ([AudioRecord.getTimestamp], extrapolated to now) minus the frames read is what waits in
     * the buffer plus what was lost. Its smallest value in each second (when the buffer is
     * nearly empty) is compared with the first seconds; growth is lost audio. Logged every
     * minute, and shown in the WEFAX status line above 20 ms. Recording thread only.
     */
    private inner class AudioGapMonitor(private val recorder: AudioRecord, private val sampleRate: Int) {
        private val timestamp = AudioTimestamp()
        private var framesRead = 0L
        private var reads = 0
        private var windowMin = Double.MAX_VALUE
        private var windowStartNs = System.nanoTime()
        private var windows = 0
        private var baseline = Double.MAX_VALUE
        private var lastLogNs = System.nanoTime()

        fun onRead(frames: Int) {
            framesRead += frames
            if (++reads % 16 != 0 || sampleRate <= 0) return  // a few checks per second are enough
            if (recorder.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return
            val now = System.nanoTime()
            val captured = timestamp.framePosition + (now - timestamp.nanoTime) * sampleRate / 1e9
            windowMin = minOf(windowMin, captured - framesRead)
            if (now - windowStartNs < 1_000_000_000L) return
            // One second done. The first 3 set the baseline (the timestamp's own offset).
            windows++
            if (windows <= 3) {
                baseline = minOf(baseline, windowMin)
            } else {
                val lost = maxOf(0.0, windowMin - baseline) * 1000.0 / sampleRate
                audioLostMs = lost
                if (now - lastLogNs >= 60_000_000_000L) {
                    lastLogNs = now
                    val seconds = framesRead.toDouble() / sampleRate
                    Log.i(
                        "BelkaRx",
                        String.format(
                            Locale.US, "Audio check: %.1f ms lost in %.0f s (%.0f ppm)",
                            lost, seconds, lost / 1000.0 / seconds * 1e6,
                        ),
                    )
                }
            }
            windowMin = Double.MAX_VALUE
            windowStartNs = now
        }
    }

    /**
     * Decoded text of one decoder: the full log for saving (each transmission starts on a new
     * line with a timestamp, after a pause of at least [DECODER_NEW_LINE_PAUSE_MS]) and the tail
     * shown in the strip, which can be scrolled back. The strip follows the newest text while
     * scrolled to the bottom; scrolled up, it stays put so the text can be read.
     */
    private inner class DecoderText(
        val mode: String,
        private val view: TextView,
        private val scroll: ScrollView,
        private val stampPauses: Boolean = true,
        val details: () -> String,
    ) {
        val log = StringBuilder()
        private val display = StringBuilder()
        private var lastTextMs = 0L
        private var following = true

        init {
            // Scroll in the layout pass (before the frame is drawn), so new lines never jump.
            val keepAtBottom = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (following) scroll.scrollTo(0, maxOf(0, view.height - scroll.height))
            }
            view.addOnLayoutChangeListener(keepAtBottom)
            scroll.addOnLayoutChangeListener(keepAtBottom)
            scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                following = scrollY >= view.height - scroll.height - dp(8)
            }
        }

        fun isEmpty() = log.isEmpty()

        fun append(text: String) {
            val now = System.currentTimeMillis()
            if (stampPauses && (log.isEmpty() || now - lastTextMs > DECODER_NEW_LINE_PAUSE_MS)) {
                if (log.isNotEmpty() && log.last() != '\n') log.append('\n')
                log.append('[')
                    .append(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(now)))
                    .append("] ")
                if (display.isNotEmpty() && display.last() != ' ' && display.last() != '\n') display.append(' ')
            }
            log.append(text)
            display.append(text)
            if (display.length > DECODER_DISPLAY_CHARS) {
                // Drop a big chunk at once, so the wrapped lines reflow only rarely.
                display.delete(0, display.length - DECODER_DISPLAY_CHARS / 2)
            }
            lastTextMs = now
            show()
        }

        fun clear() {
            log.setLength(0)
            display.setLength(0)
            following = true
            show()
        }

        // The text view wraps the text; the scroll view shows the visible window.
        fun show() {
            view.text = display
        }
    }

    private fun updateSpectrumOptionControlsEnabled(isSpectrumEnabled: Boolean) {
        binding.spectrumFilledToggle.isEnabled = isSpectrumEnabled
        binding.spectrumConstantColorToggle.isEnabled = isSpectrumEnabled
    }

    private fun applyImmersiveFullscreen() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )
        supportActionBar?.hide()
    }

    private fun updateFullscreenMode(orientation: Int) {
        applyImmersiveFullscreen()
        updateLayoutForOrientation(orientation)
    }

    private fun updateLayoutForOrientation(orientation: Int) {
        val landscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        // Decoder text strips: the height set with the drag bar, or a few lines by default.
        applyTextStripHeights()
        binding.cwScope.layoutParams = binding.cwScope.layoutParams.apply {
            height = dp(if (landscape) 88 else 140)
        }
        binding.rttyScope.layoutParams = binding.rttyScope.layoutParams.apply {
            height = dp(if (landscape) 88 else 140)
        }
        arrangeDecoderBar(landscape)
        updateWefaxPanelHeight()
        arrangeWefaxSliderRows(landscape)
        // RTTY settings: captions above the choices in portrait, beside them in landscape.
        for (group in listOf(binding.rttyBaudGroup, binding.rttyShiftGroup)) {
            group.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            val caption = group.getChildAt(0)
            caption.layoutParams = LinearLayout.LayoutParams(
                if (landscape) dp(72) else ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = if (landscape) 0 else dp(2) }
            val choices = group.getChildAt(1)
            choices.layoutParams = LinearLayout.LayoutParams(
                if (landscape) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                dp(32),
                if (landscape) 1f else 0f,
            )
        }

        val topContainer = binding.topBarCenterContainer
        val dropdownContainer = binding.dropdownDynamicArea
        val controlsContainer = binding.controlsContainer
        val mainToggleContainer = binding.mainToggleContainer
        
        // Remove views from their current parents safely
        val viewsToMove = listOf(
            binding.spinnerContainer,
            binding.sensitivityView,
            binding.contrastView,
            binding.showSpectrumToggle,
            binding.spectrumOptionsContainer
        )
        for (v in viewsToMove) {
            (v.parent as? ViewGroup)?.removeView(v)
        }
        
        // Helper function for layout params
        // Spinners and sliders sit 8dp in, so with their own 8dp padding they line up with the 16dp button rows.
        fun getDropParams() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(8), dp(8), dp(8), 0)
        }
        
        fun getTopParams(marginStart: Int = 0) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(marginStart, 0, 0, 0)
        }

        fun getSpectrumOptionsParams() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(dp(16), dp(8), dp(16), 0)
        }

        fun getSpectrumOptionsInlineParams() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            // In Landscape: Sensitivity & Contrast on top, Color Scale in dropdown,
            // spectrum option toggles continue inline on the main toggle row.
            binding.sensitivityView.layoutParams = getTopParams()
            binding.contrastView.layoutParams = getTopParams(dp(16))
            topContainer.addView(binding.sensitivityView)
            topContainer.addView(binding.contrastView)
            
            binding.spinnerContainer.layoutParams = getDropParams()
            dropdownContainer.addView(binding.spinnerContainer)

            binding.showSpectrumToggle.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(4, 0, 0, 0)
            }
            mainToggleContainer.addView(binding.showSpectrumToggle)

            binding.spectrumOptionsContainer.layoutParams = getSpectrumOptionsInlineParams()
            mainToggleContainer.addView(binding.spectrumOptionsContainer)
        } else {
            // In Portrait: place Spectrum + Fill + Mono on the same row.
            binding.sensitivityView.layoutParams = getTopParams()
            topContainer.addView(binding.sensitivityView)
            
            binding.spinnerContainer.layoutParams = getDropParams()
            binding.contrastView.layoutParams = getDropParams()
            dropdownContainer.addView(binding.spinnerContainer)
            dropdownContainer.addView(binding.contrastView)

            binding.showSpectrumToggle.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            binding.spectrumOptionsContainer.addView(binding.showSpectrumToggle, 0)

            binding.spectrumOptionsContainer.layoutParams = getSpectrumOptionsParams()
            controlsContainer.addView(binding.spectrumOptionsContainer)
        }

        distributeEvenly(mainToggleContainer)
        distributeEvenly(binding.spectrumOptionsContainer)
    }

    /**
     * WEFAX Slant and Shift: one above the other in portrait; side by side in landscape, where the
     * waterfall is short, with Auto and Invert moved to the end of the line.
     */
    private fun arrangeWefaxSliderRows(landscape: Boolean) {
        val rows = binding.wefaxSliderRows
        val slantRow = binding.wefaxSlantRow
        val shiftRow = binding.wefaxShiftRow
        rows.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        slantRow.layoutParams = if (landscape) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        shiftRow.layoutParams = if (landscape) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val target = if (landscape) shiftRow else slantRow
        for (toggle in listOf(binding.wefaxAutoToggle, binding.wefaxInvertToggle)) {
            if (toggle.parent === target) continue
            (toggle.parent as? ViewGroup)?.removeView(toggle)
            target.addView(toggle)
        }
    }

    /** AM, USB, LSB items of the bottom bar, in [demodModeLabels] order. */
    private fun demodItems() = listOf(binding.demodAmItem, binding.demodUsbItem, binding.demodLsbItem)

    /**
     * Bottom bar (demodulation | decoders): a tool bar under the waterfall in portrait, a rail on
     * its right in landscape. The items share the length; thin lines separate the items, a
     * longer one the two groups. The decoder panels sit on the waterfall, against the bar.
     */
    private fun arrangeDecoderBar(landscape: Boolean) {
        val bar = binding.decoderBar
        bar.orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        bar.setBackgroundResource(if (landscape) R.drawable.bg_decoder_bar_side else R.drawable.bg_decoder_bar_bottom)
        bar.setPadding(if (landscape) dp(1) else 0, if (landscape) 0 else dp(1), 0, 0)
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            child.layoutParams = when (child.tag) {
                // Separators: 1 dp across the bar; between items short, between the groups longer.
                "item", "group" -> {
                    val length = dp(if (child.tag == "group") 40 else 24)
                    (if (landscape) {
                        LinearLayout.LayoutParams(length, dp(1))
                    } else {
                        LinearLayout.LayoutParams(dp(1), length)
                    }).apply { gravity = Gravity.CENTER }
                }
                // Items share the length; in landscape they shrink to fit the height.
                else -> if (landscape) {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                } else {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            }
            if (child is ToggleButton) {
                // The selection line sits on the edge next to the waterfall.
                child.setBackgroundResource(if (landscape) R.drawable.bg_nav_item_side else R.drawable.bg_nav_item)
                // Landscape rail: less padding, so seven items fit beside a short waterfall.
                val vertical = dp(if (landscape) 2 else 10)
                child.setPadding(0, vertical, 0, vertical)
                child.compoundDrawablePadding = dp(if (landscape) 1 else 4)
                child.minHeight = dp(if (landscape) 40 else 56)
                child.minimumHeight = child.minHeight
            }
        }

        val root = binding.root
        val set = ConstraintSet()
        set.clone(root)
        val parent = ConstraintSet.PARENT_ID
        val surface = binding.waterfallSurface.id
        val panels = listOf(binding.cwPanel.id, binding.rttyPanel.id, binding.wefaxPanel.id, binding.hfdlPanel.id)
        set.clear(bar.id)
        if (landscape) {
            set.constrainWidth(bar.id, dp(76))
            set.constrainHeight(bar.id, 0)
            set.connect(bar.id, ConstraintSet.TOP, surface, ConstraintSet.TOP)
            set.connect(bar.id, ConstraintSet.BOTTOM, parent, ConstraintSet.BOTTOM)
            set.connect(bar.id, ConstraintSet.END, parent, ConstraintSet.END)
            for (id in listOf(surface) + panels) {
                set.connect(id, ConstraintSet.BOTTOM, parent, ConstraintSet.BOTTOM)
                set.connect(id, ConstraintSet.END, bar.id, ConstraintSet.START)
            }
        } else {
            set.constrainWidth(bar.id, 0)
            set.constrainHeight(bar.id, ConstraintSet.WRAP_CONTENT)
            set.connect(bar.id, ConstraintSet.START, parent, ConstraintSet.START)
            set.connect(bar.id, ConstraintSet.END, parent, ConstraintSet.END)
            set.connect(bar.id, ConstraintSet.BOTTOM, parent, ConstraintSet.BOTTOM)
            for (id in listOf(surface) + panels) {
                set.connect(id, ConstraintSet.BOTTOM, bar.id, ConstraintSet.TOP)
                set.connect(id, ConstraintSet.END, parent, ConstraintSet.END)
            }
        }
        set.applyTo(root)
    }

    /**
     * The bars at the top of the decoder panels. WEFAX: dragging sets the panel's height, kept as
     * a share of the waterfall. CW and RTTY: dragging sets the height of the text, kept in dp.
     * Each is remembered separately for portrait and landscape.
     */
    private fun setupResizeHandles() {
        setupResizeHandle(
            binding.wefaxResizeHandle,
            startHeight = { binding.wefaxPanel.height },
            resize = { setWefaxPanelHeight(clampWefaxPanelHeight(it)) },
        ) {
            val available = binding.waterfallSurface.height
            if (available > 0) {
                val share = binding.wefaxPanel.layoutParams.height.toFloat() / available
                prefs.edit().putFloat(orientationKey("wefaxPanelShare"), share).apply()
            }
        }
        for ((handle, panel, scroll, key) in textStrips()) {
            setupResizeHandle(
                handle,
                startHeight = { scroll.height },
                resize = { setTextStripHeight(panel, scroll, it) },
            ) {
                val heightDp = scroll.layoutParams.height / resources.displayMetrics.density
                prefs.edit().putFloat(orientationKey(key), heightDp).apply()
            }
        }
    }

    /** Dragging [handle] up by some amount asks [resize] for that much more height; [done] on release. */
    private fun setupResizeHandle(
        handle: View, startHeight: () -> Int, resize: (Int) -> Unit, done: () -> Unit,
    ) {
        var startRawY = 0f
        var start = 0
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    start = startHeight()
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // The panels grow from the decoder bar upwards: dragging up makes them taller.
                    resize(start - (event.rawY - startRawY).toInt())
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        done()
                        view.performClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** Preference key of a per-orientation size. */
    private fun orientationKey(name: String): String {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return name + if (landscape) "Landscape" else "Portrait"
    }

    private data class TextStrip(val handle: View, val panel: View, val scroll: ScrollView, val key: String)

    private fun textStrips() = listOf(
        TextStrip(binding.cwResizeHandle, binding.cwPanel, binding.cwTextScroll, "cwTextHeightDp"),
        TextStrip(binding.rttyResizeHandle, binding.rttyPanel, binding.rttyTextScroll, "rttyTextHeightDp"),
        TextStrip(binding.hfdlResizeHandle, binding.hfdlPanel, binding.hfdlTextScroll, "hfdlTextHeightDp"),
    )

    /**
     * CW and RTTY text heights: as set with the drag bar, or by default 3 (CW) / 6 (RTTY) lines in
     * portrait and 2 in landscape, where height is short.
     */
    private fun applyTextStripHeights() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        for ((_, panel, scroll, key) in textStrips()) {
            val savedDp = prefs.getFloat(orientationKey(key), 0f)
            val lines = when {
                landscape -> 2
                scroll === binding.rttyTextScroll || scroll === binding.hfdlTextScroll -> 6
                else -> 3
            }
            val height = if (savedDp > 0f) dp(savedDp.toInt()) else stripLineHeight(scroll) * lines
            setTextStripHeight(panel, scroll, height)
        }
    }

    private fun stripLineHeight(scroll: ScrollView) = (scroll.getChildAt(0) as TextView).lineHeight

    /**
     * At least one line of text; the panel at most as tall as the waterfall it covers (known only
     * while the panel is shown).
     */
    private fun setTextStripHeight(panel: View, scroll: ScrollView, height: Int) {
        val line = stripLineHeight(scroll)
        var h = maxOf(height, line)
        val available = binding.waterfallSurface.height
        if (available > 0 && panel.height > 0 && scroll.height > 0) {
            val rest = panel.height - scroll.height
            h = minOf(h, maxOf(line, available - rest))
        }
        val params = scroll.layoutParams
        if (params.height != h) {
            params.height = h
            scroll.layoutParams = params
        }
    }

    /** Between the controls with a strip of the image and the whole waterfall. */
    private fun clampWefaxPanelHeight(height: Int): Int {
        val available = binding.waterfallSurface.height
        val min = wefaxControlsHeight() + dp(32)
        return if (available > 0) height.coerceIn(minOf(min, available), available) else maxOf(height, min)
    }

    private fun setWefaxPanelHeight(height: Int) {
        val params = binding.wefaxPanel.layoutParams
        if (params.height != height) {
            params.height = height
            binding.wefaxPanel.layoutParams = params
        }
    }

    /**
     * WEFAX panel: the height set with its drag bar, as a share of the waterfall. Until it has
     * been set: half the screen in portrait; in landscape, where the waterfall is short, at most
     * 60% of it unless the controls and a strip of the image need more. Never taller than the
     * waterfall it covers (between the top controls and the decoder bar).
     */
    private fun updateWefaxPanelHeight() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val available = binding.waterfallSurface.height
        val share = prefs.getFloat(orientationKey("wefaxPanelShare"), 0f)
        if (share > 0f && available > 0) {
            setWefaxPanelHeight(clampWefaxPanelHeight((available * share).toInt()))
            return
        }
        var height = if (landscape && available > 0) {
            maxOf((available * 0.6f).toInt(), wefaxControlsHeight() + dp(56))
        } else {
            (resources.displayMetrics.heightPixels * 0.5f).toInt()
        }
        if (available > 0) height = minOf(height, available)
        val params = binding.wefaxPanel.layoutParams
        if (params.height != height) {
            params.height = height
            binding.wefaxPanel.layoutParams = params
        }
    }

    /** Height of the WEFAX panel without the image: padding and the rows of controls. */
    private fun wefaxControlsHeight(): Int {
        val panel = binding.wefaxPanel
        var height = panel.paddingTop + panel.paddingBottom
        for (i in 0 until panel.childCount) {
            val child = panel.getChildAt(i)
            if (child === binding.wefaxImage || child.visibility == View.GONE) continue
            val params = child.layoutParams as? ViewGroup.MarginLayoutParams
            height += child.measuredHeight + (params?.topMargin ?: 0) + (params?.bottomMargin ?: 0)
        }
        return height
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Spreads the buttons of a row across its full width: each keeps its natural width and
     * gets an equal share of the leftover space, with the same gap between neighbours.
     * A nested row (the inline spectrum options in landscape) counts as one button per child.
     */
    private fun distributeEvenly(row: LinearLayout) {
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            val params = child.layoutParams as LinearLayout.LayoutParams
            params.width = ViewGroup.LayoutParams.WRAP_CONTENT
            params.weight = if (child is LinearLayout) child.childCount.toFloat() else 1f
            params.setMargins(if (i == 0) 0 else dp(6), 0, 0, 0)
            child.layoutParams = params
        }
    }

    /**
     * Waterfall color scale picker: one small swatch per scale showing its gradient (sampled
     * from the native color scale, weak signals on the left). The selected one has a white
     * frame around it, with a small gap so the gradient stays visible; long-press shows the name.
     */
    private fun setupColorScaleSwatches() {
        val row = binding.colorScaleRow
        row.removeAllViews()
        colorScaleSwatches.clear()
        val preview = IntArray(16)
        COLOR_SCALE_NAMES.forEachIndexed { index, name ->
            getColorScalePreview(index, preview)
            val frame = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Color.TRANSPARENT)
            }
            val gradient = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, preview.copyOf()).apply {
                cornerRadius = dp(3).toFloat()
                setStroke(dp(1), 0x2EFFFFFF)
            }
            val swatch = View(this).apply {
                background = LayerDrawable(arrayOf(frame, gradient)).apply {
                    val gap = dp(4)
                    setLayerInset(1, gap, gap, gap, gap)
                }
                contentDescription = "$name color scale"
                tooltipText = name
                isClickable = true
                isFocusable = true
                setOnClickListener { selectColorScale(index, fromUser = true) }
            }
            // 4dp of each side is the frame's room, so 34dp tall shows a 26dp gradient.
            row.addView(swatch, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginStart = if (index == 0) 0 else dp(-2)
            })
            colorScaleSwatches.add(swatch)
        }
        selectColorScale(colorScaleIndex, fromUser = false)
    }

    private fun selectColorScale(index: Int, fromUser: Boolean) {
        colorScaleIndex = index.coerceIn(0, COLOR_SCALE_NAMES.lastIndex)
        colorScaleSwatches.forEachIndexed { i, swatch ->
            val selected = i == colorScaleIndex
            swatch.isSelected = selected  // TalkBack reads "selected"
            val frame = (swatch.background as? LayerDrawable)?.getDrawable(0) as? GradientDrawable
            frame?.setStroke(dp(2), if (selected) Color.WHITE else Color.TRANSPARENT)
        }
        setColorScale(colorScaleIndex)
        if (fromUser) {
            saveSettings()
            Log.d("BelkaRx", "Color scale selected: ${COLOR_SCALE_NAMES[colorScaleIndex]}")
        }
    }

    private fun checkPermission(): Boolean {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermission() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1001)
    }

    private fun startRecording() {
        Log.i("BelkaRx", "startRecording() called")
        // Capture always uses the input Android routes to: a connected USB sound card, otherwise
        // the built-in microphone. (There used to be a device list, but it never changed the route.)
        if (!checkPermission()) return

        try {
            if (!tryAudioRecordUnprocessed()) {
                Toast.makeText(this, "Could not start the audio capture", Toast.LENGTH_LONG).show()
                Log.e("BelkaRx", "Failed to start AudioRecord UNPROCESSED")
                return
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start the audio capture: ${e.message}", Toast.LENGTH_LONG).show()
            Log.e("BelkaRx", "startRecording crash: ${e.message}", e)
        }
    }

    /**
     * Try to capture stereo audio using AudioRecord with UNPROCESSED source (API 24+)
     */
    private fun tryAudioRecordUnprocessed(): Boolean {
        return try {
            // 48 kHz: the Belka's I/Q band, and the native rate of common USB sound cards. A
            // higher rate is only resampled by Android and costs 4x the processing; the waterfall
            // looks the same (fftSizeFor keeps the bin width and the line rate).
            val sampleRate = 48000
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            
            // Calculate buffer size
            val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            if (bufferSize <= 0) {
                Log.w("BelkaRx", "Invalid buffer size: $bufferSize")
                return false
            }

            // Half a second of room, so a late read (a slow frame, garbage collection) never
            // overruns the recorder: lost samples shift the WEFAX lines and break the decoders.
            val fftWindowBytes = fftSizeFor(sampleRate) * 2 /* channels */ * 2 /* bytes */
            val halfSecondBytes = sampleRate / 2 * 2 /* channels */ * 2 /* bytes */
            val recordBufferBytes = maxOf(bufferSize * 2, fftWindowBytes * 4, halfSecondBytes)
            Log.i("BelkaRx", "Attempting AudioRecord with UNPROCESSED source: minBufferSize=$bufferSize, using $recordBufferBytes")

            // Try to create AudioRecord with UNPROCESSED source (API 24+)
            audioRecord = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Use AudioRecordingConfiguration for unprocessed audio (if available)
                try {
                    val audioRecordBuilder = AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(audioFormat)
                                .setSampleRate(sampleRate)
                                .setChannelMask(channelConfig)
                                .build()
                        )
                        .setBufferSizeInBytes(recordBufferBytes)

                    // Note: setAudioDevice is not available in AudioRecord.Builder
                    // The UNPROCESSED source should handle device selection

                    audioRecordBuilder.build()
                } catch (e: Exception) {
                    Log.w("BelkaRx", "AudioRecord.Builder failed: ${e.message}, using fallback")
                    AudioRecord(
                        MediaRecorder.AudioSource.UNPROCESSED,
                        sampleRate,
                        channelConfig,
                        audioFormat,
                        recordBufferBytes
                    )
                }
            } else {
                AudioRecord(
                    MediaRecorder.AudioSource.UNPROCESSED,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    recordBufferBytes
                )
            }

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.w("BelkaRx", "AudioRecord failed to initialize with UNPROCESSED")
                audioRecord?.release()
                audioRecord = null
                return false
            }

            setNativeSampleRate(sampleRate)
            audioRecord?.startRecording()
            
            isRecording.set(true)
            binding.startStopButton.isChecked = true

            // Wait a bit for surface to be initialized
            var surfaceReady = false
            for (i in 0..49) {
                if (surface != null) {
                    surfaceReady = true
                    break
                }
                try {
                    Thread.sleep(20)
                } catch (e: Exception) {
                    // Ignore
                }
            }
            
            if (!surfaceReady) {
                Log.w("BelkaRx", "Surface not ready after 1 second wait")
            }

            startVsyncRenderLoop()
            recordingThread = Thread {
                processAudioViaAudioRecord(audioRecord!!, bufferSize)
            }
            recordingThread?.start()

            // Without UNPROCESSED support Android may hand over a processed (AGC-ed) signal,
            // which makes the noise floor rise whenever a strong signal stops.
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val rawInputSupported =
                audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            Log.i("BelkaRx", "UNPROCESSED audio source supported: $rawInputSupported")
            if (!rawInputSupported) {
                Toast.makeText(this, "Raw input not supported, AGC may apply", Toast.LENGTH_LONG).show()
            }
            Log.i("BelkaRx", "AudioRecord started successfully with UNPROCESSED source at $sampleRate Hz")
            true
        } catch (e: Exception) {
            Log.e("BelkaRx", "AudioRecord UNPROCESSED failed: ${e.message}")
            audioRecord?.release()
            audioRecord = null
            false
        }
    }

    /**
     * Process audio data from AudioRecord using the optimized pattern from 
     * https://github.com/hardcodedjoy/android-lib-audioinput
     * Aggressively reads and processes stereo audio with maximum buffer size
     */
    private fun processAudioViaAudioRecord(recorder: AudioRecord, minBufferSize: Int) {
        Log.i("BelkaRx", "AudioRecord processing thread started (minBufferSize=$minBufferSize bytes)")
        // Audio priority: the reads must keep up, or the recorder drops samples.
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (e: Exception) {
            Log.w("BelkaRx", "Could not raise the audio thread priority: ${e.message}")
        }
        val sampleRate = recorder.sampleRate
        val gapMonitor = AudioGapMonitor(recorder, sampleRate)
        audioLostMs = 0.0

        // Small reads (~5 ms) keep data flowing steadily instead of blocking for a whole FFT
        // window at a time.
        val readChunkShorts = maxOf(64, sampleRate / 187) * 2
        val shortBuf = ShortArray(readChunkShorts)
        Log.i("BelkaRx", "AudioRecord read chunk: $readChunkShorts shorts (${readChunkShorts * 2} bytes)")

        // Sliding FFT window with 50% overlap: a line is processed every half window (10.7 ms).
        val fftSize = fftSizeFor(sampleRate)
        val windowShorts = fftSize * 2
        val keepShorts = (fftSize - fftSize / 2) * 2
        val outputBuf = ShortArray(windowShorts)
        var outputIdx = 0
        var read: Int
        var processCount = 0
        var readCount = 0
        
        // Statistics for detecting mono vs stereo
        var monoCount = 0
        var stereoCount = 0
        var lastStereoCheck = 0

        while (isRecording.get()) {
            try {
                read = recorder.read(shortBuf, 0, shortBuf.size)
                readCount++
                
                if (read == 0) {
                    // No data available yet - brief sleep
                    if (readCount % 100 == 0) {
                        Log.d("BelkaRx", "AudioRecord: no data (${readCount} reads)")
                    }
                    try {
                        Thread.sleep(0, 250)  // 0.25 ms sleep
                    } catch (e: Exception) {
                        // Ignore
                    }
                    continue
                }

                if (read < 0) {
                    Log.e("BelkaRx", "AudioRecord read error: $read")
                    break
                }

                if (readCount == 1) {
                    Log.i("BelkaRx", "First read from AudioRecord: $read shorts")
                }
                gapMonitor.onRead(read / 2)

                if (surface == null) {
                    Log.w("BelkaRx", "Surface is null, skipping processing")
                    continue
                }

                // Detect if we're getting stereo or mono data
                if (readCount - lastStereoCheck > 50) {
                    lastStereoCheck = readCount
                    // Check first 4 samples - if L != R consistently, it's stereo
                    var isDifferent = false
                    if (read >= 4) {
                        // Compare L and R channels
                        if (shortBuf[0] != shortBuf[1] || shortBuf[2] != shortBuf[3]) {
                            isDifferent = true
                            stereoCount++
                        } else {
                            monoCount++
                        }
                    }
                    if (readCount == 51) {
                        Log.i("BelkaRx", "Audio type check: isDifferent=$isDifferent, stereo=$stereoCount, mono=$monoCount")
                    }
                }

                // Copy data into output buffer for processing
                try {
                    var srcIdx = 0
                    while (srcIdx < read) {
                        val n = minOf(read - srcIdx, windowShorts - outputIdx)
                        System.arraycopy(shortBuf, srcIdx, outputBuf, outputIdx, n)
                        srcIdx += n
                        outputIdx += n

                        // When the window is full, process it and keep its second half for the next one.
                        if (outputIdx >= windowShorts) {
                            processCount++
                            if (processCount % 100 == 0) {
                                Log.d("BelkaRx", "Calling processAudioData (count=$processCount, stereo=$stereoCount, mono=$monoCount)")
                            }

                            processAudioData(outputBuf, outputBuf.size)
                            System.arraycopy(outputBuf, windowShorts - keepShorts, outputBuf, 0, keepShorts)
                            outputIdx = keepShorts
                        }
                    }
                } catch (e: Exception) {
                    Log.e("BelkaRx", "Audio processing error: ${e.message}")
                    e.printStackTrace()
                    break
                }
            } catch (e: Exception) {
                Log.e("BelkaRx", "AudioRecord read exception: ${e.message}")
                e.printStackTrace()
                break
            }
        }

        try {
            recorder.stop()
        } catch (e: Exception) {
            Log.w("BelkaRx", "Error stopping recorder: ${e.message}")
        }
        
        Log.i("BelkaRx", "AudioRecord processing thread stopped (reads=$readCount, processes=$processCount, stereo=$stereoCount, mono=$monoCount)")
    }



    override fun onPause() {
        super.onPause()
        saveSettings()
    }

    private fun updateDemodModeButtonText() {
        demodItems().forEachIndexed { index, item -> item.isChecked = index == demodModeIndex }
    }

    private fun saveSettings() {
        val editor = prefs.edit()
        editor.putInt("sensitivity", binding.sensitivitySeekBar.value.toInt())
        editor.putInt("contrast", binding.contrastSeekBar.value.toInt())
        editor.putBoolean("swapIQ", binding.swapIQToggle.isChecked)
        editor.putBoolean("zoom", binding.zoomToggle.isChecked)
        editor.putBoolean("showSpectrum", binding.showSpectrumToggle.isChecked)
        editor.putBoolean("marker", binding.markerToggle.isChecked)
        editor.putBoolean("cw", binding.cwToggle.isChecked)
        editor.putBoolean("rtty", binding.rttyToggle.isChecked)
        editor.putInt("rttyBaud", rttyBaudIndex)
        editor.putInt("rttyShift", rttyShiftIndex)
        editor.putBoolean("rttyInvert", binding.rttyInvertToggle.isChecked)
        editor.putBoolean("wefax", binding.wefaxToggle.isChecked)
        editor.putInt("wefaxLpm", wefaxLpmIndex)
        editor.putInt("wefaxIoc", wefaxIocIndex)
        editor.putBoolean("wefaxInvert", binding.wefaxInvertToggle.isChecked)
        editor.putBoolean("wefaxAuto", binding.wefaxAutoToggle.isChecked)
        editor.putFloat("wefaxSlant", binding.wefaxSlantSlider.value)
        editor.putFloat("wefaxShift", binding.wefaxShiftSlider.value)
        editor.putBoolean("hfdl", binding.hfdlToggle.isChecked)
        editor.putInt("demodMode", demodModeIndex)
        editor.putBoolean("spectrumFilled", binding.spectrumFilledToggle.isChecked)
        editor.putBoolean("spectrumConstantColor", binding.spectrumConstantColorToggle.isChecked)
        editor.putInt("colorScale", colorScaleIndex)
        editor.remove("deviceSelection")  // left over from the removed device list
        editor.apply()
        Log.d("BelkaRx", "Settings saved")
    }

    private fun loadSettings() {
        val sensitivity = prefs.getInt("sensitivity", 100)
        val contrast = prefs.getInt("contrast", 100)
        val swapIQ = prefs.getBoolean("swapIQ", false)
        val zoom = prefs.getBoolean("zoom", false)
        val showSpectrum = prefs.getBoolean("showSpectrum", false)
        val marker = prefs.getBoolean("marker", false)
        val cw = prefs.getBoolean("cw", false)
        // Read before any toggle below is set: their listeners save the settings.
        val rtty = prefs.getBoolean("rtty", false)
        val rttyBaud = prefs.getInt("rttyBaud", DEFAULT_RTTY_BAUD_INDEX)
        val rttyShift = prefs.getInt("rttyShift", DEFAULT_RTTY_SHIFT_INDEX)
        val rttyInvert = prefs.getBoolean("rttyInvert", false)
        val wefax = prefs.getBoolean("wefax", false)
        val wefaxLpm = prefs.getInt("wefaxLpm", DEFAULT_WEFAX_LPM_INDEX)
        val wefaxIoc = prefs.getInt("wefaxIoc", DEFAULT_WEFAX_IOC_INDEX)
        val wefaxInvert = prefs.getBoolean("wefaxInvert", false)
        val wefaxAuto = prefs.getBoolean("wefaxAuto", true)
        val wefaxSlant = prefs.getFloat("wefaxSlant", 0f)
        val wefaxShift = prefs.getFloat("wefaxShift", 0f)
        val hfdl = prefs.getBoolean("hfdl", false)
        val demodMode = prefs.getInt("demodMode", 0)
        val spectrumFilled = prefs.getBoolean("spectrumFilled", false)
        val spectrumConstantColor = prefs.getBoolean("spectrumConstantColor", false)
        val colorScale = prefs.getInt("colorScale", 0)
        
        binding.sensitivitySeekBar.value = sensitivity.toFloat()
        binding.contrastSeekBar.value = contrast.toFloat()
        binding.swapIQToggle.isChecked = swapIQ
        binding.zoomToggle.isChecked = zoom
        binding.showSpectrumToggle.isChecked = showSpectrum
        binding.markerToggle.isChecked = marker
        binding.cwToggle.isChecked = cw && marker
        rttyBaudIndex = rttyBaud.coerceIn(0, RTTY_BAUDS.lastIndex)
        rttyShiftIndex = rttyShift.coerceIn(0, RTTY_SHIFTS.lastIndex)
        binding.rttyInvertToggle.isChecked = rttyInvert
        applyRttyParams()
        binding.rttyToggle.isChecked = rtty && marker && !cw
        wefaxLpmIndex = wefaxLpm.coerceIn(0, WEFAX_LPMS.lastIndex)
        wefaxIocIndex = wefaxIoc.coerceIn(0, WEFAX_IOCS.lastIndex)
        binding.wefaxInvertToggle.isChecked = wefaxInvert
        binding.wefaxAutoToggle.isChecked = wefaxAuto
        binding.wefaxSlantSlider.value = wefaxSlant.coerceIn(
            binding.wefaxSlantSlider.valueFrom, binding.wefaxSlantSlider.valueTo,
        ).let { kotlin.math.round(it) }
        // Shift: whole tenths of a percent (the slider's step).
        binding.wefaxShiftSlider.value = (kotlin.math.round(wefaxShift * 10f) / 10f).coerceIn(
            binding.wefaxShiftSlider.valueFrom, binding.wefaxShiftSlider.valueTo,
        )
        applyWefaxParams()
        binding.wefaxToggle.isChecked = wefax && marker && !cw && !rtty
        binding.hfdlToggle.isChecked = hfdl && marker && !cw && !rtty && !wefax
        binding.cwScope.thresholdDb = prefs.getFloat("cwThresholdDb", CwScopeView.DEFAULT_THRESHOLD_DB)
        setCwThresholdDb(binding.cwScope.thresholdDb)
        binding.cwScope.autoMode = prefs.getBoolean("cwThresholdAuto", true)
        setCwAutoThreshold(binding.cwScope.autoMode)
        demodModeIndex = demodMode.coerceIn(0, demodModeLabels.lastIndex)
        updateDemodModeButtonText()
        binding.spectrumFilledToggle.isChecked = spectrumFilled
        binding.spectrumConstantColorToggle.isChecked = spectrumConstantColor
        selectColorScale(colorScale, fromUser = false)


        Log.d("BelkaRx", "Settings loaded: sensitivity=$sensitivity, contrast=$contrast, swapIQ=$swapIQ, zoom=$zoom, colorScale=$colorScale")
    }

    private fun stopRecording() {
        isRecording.set(false)
        stopVsyncRenderLoop()
        recordingThread?.join()
        try {
            audioRecord?.stop()
        } catch (e: Exception) {}
        audioRecord?.release()
        audioRecord = null
        // stopService(Intent(this, SdrService::class.java))
        binding.startStopButton.isChecked = false
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        holder.setFormat(PixelFormat.RGBA_8888)
        surface = holder.surface
        // Pass surface to native renderer.
        val s = surface
        if (s != null) {
            requestWaterfallFrameRate(s)
            setNativeSurface(s)
            if (isRecording.get() && audioRecord != null) {
                startVsyncRenderLoop()
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surface = holder.surface
        val s = surface
        if (s != null) {
            requestWaterfallFrameRate(s)
            setNativeSurface(s)
            if (isRecording.get() && audioRecord != null) {
                startVsyncRenderLoop()
            }
        }
        setSurfaceSize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        stopVsyncRenderLoop()
        // The EGL surface lives on the render thread; it must be gone before this returns.
        runOnRenderThreadAndWait { releaseRenderSurface() }
        setNativeSurface(null)
    }

    private fun runOnRenderThreadAndWait(block: () -> Unit) {
        val handler = renderHandler ?: return
        val done = CountDownLatch(1)
        if (handler.post { try { block() } finally { done.countDown() } }) {
            done.await(500, TimeUnit.MILLISECONDS)
        }
    }

    private external fun processAudioData(data: ShortArray, size: Int)
    private external fun renderFrame(frameTimeNanos: Long)
    private external fun releaseRenderSurface()
    private external fun releaseRenderer()
    private external fun setCwEnabled(enabled: Boolean)
    private external fun setOverlayBottomInset(pixels: Int)
    private external fun snapMarkerToPeak(): Boolean
    private external fun cwPollText(): String
    private external fun cwGetStatus(out: FloatArray)
    private external fun setCwThresholdDb(db: Float)
    private external fun setCwAutoThreshold(enabled: Boolean)
    private external fun getColorScalePreview(scale: Int, out: IntArray)
    private external fun cwGetScope(out: FloatArray, total: LongArray): Int
    private external fun setRttyEnabled(enabled: Boolean)
    private external fun setRttyParams(baud: Float, shiftHz: Float, invert: Boolean)
    private external fun rttyPollText(): String
    private external fun rttyGetStatus(out: FloatArray)
    private external fun rttyGetScope(out: FloatArray): Int
    private external fun setWefaxEnabled(enabled: Boolean)
    private external fun setWefaxParams(
        lpm: Int, ioc: Int, invert: Boolean, slantPpm: Float, shift: Float, autoApt: Boolean,
    )
    private external fun wefaxStart()
    private external fun wefaxStop()
    private external fun wefaxClear()
    private external fun wefaxSetLineStart(generation: Int, line: Int, fraction: Float)
    private external fun wefaxGetStatus(out: IntArray)
    private external fun wefaxCopyRows(generation: Int, firstLine: Int, width: Int, out: ByteArray): Int
    private external fun setHfdlEnabled(enabled: Boolean)
    private external fun hfdlPollText(): String
    private external fun hfdlPollEvents(): String
    private external fun hfdlGetStatus(out: FloatArray)
    private external fun hfdlGroundStations(): String
    private external fun hfdlClearAircraft()
    private external fun setSurfaceSize(width: Int, height: Int)
    private external fun setSensitivity(value: Int)
    private external fun setContrast(value: Int)
    private external fun setNativeSampleRate(rate: Int)
    private external fun setSwapIQ(swap: Boolean)
    private external fun setZoom(enabled: Boolean)
    private external fun setZoomFromTouch(enabled: Boolean, touchX: Float)
    private external fun setFixedWindowEnabled(enabled: Boolean)
    private external fun setShowSpectrum(enabled: Boolean)
    private external fun setAdjustableMarkerEnabled(enabled: Boolean)
    private external fun setAdjustableMarkerTouchX(touchX: Float)
    private external fun setDemodMode(mode: Int)
    private external fun setColorScale(scale: Int)
    private external fun setSpectrumFilled(filled: Boolean)
    private external fun setSpectrumConstantColor(constant: Boolean)
    private external fun setNativeSurface(surface: Surface?)

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val newZoomState = !binding.zoomToggle.isChecked
            setZoomFromTouch(newZoomState, e.x)

            suppressZoomToggleCallback = true
            binding.zoomToggle.isChecked = newZoomState
            suppressZoomToggleCallback = false

            saveSettings()
            Log.d("BelkaRx", "Surface double-tap: toggled Zoom to $newZoomState at x=${e.x}")
            return true
        }
    }

    companion object {
        /** Waterfall frame rate: plenty for ~94 rows per second, half the work of 120 Hz. */
        private const val TARGET_FRAME_RATE = 60f
        /** A little under 1/60 s, so a 60 Hz display renders every vsync and 120 Hz every second. */
        private const val MIN_RENDER_INTERVAL_NS = 14_000_000L
        /** Folder inside Pictures (FAX images) and Documents (CW / RTTY logs) for saved files. */
        private const val SAVE_FOLDER = "BelkaRx"
        /**
         * Stereo frames per FFT window: the same bin width (46.875 Hz) and line rate at 48, 96 and
         * 192 kHz. Must match fftSizeForRate in DspHelpers.cpp.
         */
        private fun fftSizeFor(sampleRate: Int) = when {
            sampleRate >= 176400 -> 4096
            sampleRate >= 88200 -> 2048
            else -> 1024
        }

        private val COLOR_SCALE_NAMES = arrayOf(
            "Classic Rainbow", "Light Blue", "Grayscale", "Cool-Hot", "Green Phosphor", "LCD",
        )
        private const val CW_POLL_INTERVAL_MS = 100L  // text and status; the graph pulls its own data
        private const val DECODER_NEW_LINE_PAUSE_MS = 10_000L  // a pause this long starts a new log line
        private const val DECODER_DISPLAY_CHARS = 10_000  // kept in the strip to scroll back through
        private const val CW_COLOR_KEY_DOWN = 0xFF4CE06A.toInt()
        private const val CW_COLOR_SIGNAL = 0xFF2E6B3A.toInt()
        private const val CW_COLOR_IDLE = 0xFF555555.toInt()

        // RTTY: 45.45 Bd (amateur), 50 Bd (DWD weather and most utility stations), 75 Bd.
        private val RTTY_BAUDS = floatArrayOf(45.45f, 50f, 75f)
        private val RTTY_BAUD_LABELS = arrayOf("45", "50", "75")
        private const val DEFAULT_RTTY_BAUD_INDEX = 1
        // Shifts in Hz: 85 (narrow utility), 170 (amateur), 425 / 450 (DWD), 850 (wide utility).
        private val RTTY_SHIFTS = intArrayOf(85, 170, 425, 450, 850)
        private const val DEFAULT_RTTY_SHIFT_INDEX = 3

        // WEFAX: DWD and most stations send 120 LPM, IOC 576.
        private val WEFAX_LPMS = intArrayOf(60, 90, 120, 240)
        private const val DEFAULT_WEFAX_LPM_INDEX = 2
        private val WEFAX_IOCS = intArrayOf(288, 576)
        private const val DEFAULT_WEFAX_IOC_INDEX = 1
        private const val WEFAX_COPY_LINES = 64  // lines per copy from the decoder
        // Decoder states (WefaxState in WefaxDecoder.h).
        private const val WEFAX_STATE_START_TONE = 1
        private const val WEFAX_STATE_RECEIVING = 2
        private const val WEFAX_STATE_STOPPED = 3
        private const val WEFAX_COLOR_TONE = 0xFFFFB300.toInt()
        private const val WEFAX_COLOR_STOPPED = 0xFF4A90D9.toInt()
        private const val HFDL_COLOR_FRAME = 0xFF4FC3F7.toInt()   // a frame is coming in
        private const val HFDL_COLOR_DECODED = 0xFF4CE06A.toInt() // a frame decoded just now
        private const val HFDL_COLOR_FAILED = 0xFFCF6679.toInt()  // a frame failed just now
        private const val HFDL_FLASH_MS = 1500L

        /** Ground stations heard well from Europe (kHz, HFDL system table version 52). */
        private val HFDL_FREQUENCY_INFO = """
            USB, dial on the listed frequency: the bursts are
            1440 Hz higher. Put the marker on their middle.
            Frequencies in kHz.

            Shannon, Ireland
              11384  10081  8942  8843
              6532   5547   3455  2998
            Reykjavik, Iceland
              17985  15025  11184  8977
              6712   5720   3900
            Canarias, Spain
              21955  17928  13303  11348
              8948   6529
            Al Muharraq, Bahrain
              21982  17967  13312  10030
              8885   6646   5544   2986
            Krasnoyarsk, Russia
              21990  17912  13321  10087
              8886   6596   5622
            Riverhead, New York
              21931  17919  13276  11387
              8912   6661   5652
            Johannesburg, South Africa
              21949  17922  13321  11321
              8834   5529   4681   3016

            Daytime: 8-18 MHz; at night: 3-6.6 MHz.
            Not every listed frequency is on the air at
            once. Each active one carries a squitter from
            its station every 32 s: a quick check.
        """.trimIndent()

        /** Weather fax stations heard well from Europe (kHz). */
        private val WEFAX_FREQUENCY_INFO = """
            USB, dial 1.9 kHz below the listed frequency
            (the signal center is then at 1900 Hz).
            Put the marker on the center of the signal.
            Most stations: 120 LPM, IOC 576.

            DWD Hamburg-Pinneberg, Germany
              3855 (DDH3)  7880 (DDK3)
              13882.5 (DDK6)
              around the clock, best start in Europe
            Athens, Greece (SVJ4)
              4481  8105
              mainly mornings, about 08:45-10:45 UTC
            Northwood, UK (GYA)
              2618.5 (night)  4610  8040
              11086.5 (day)
              reported off the air lately

            Farther away, at good conditions:
            Boston, USA (NMF)
              4235  6340.5  9110  12750

            Schedules change: check the station's
            current program (e.g. on the DWD website).
        """.trimIndent()
        /** The map redraws at least this often, so old positions fade. */
        private const val HFDL_MAP_REFRESH_MS = 30_000L

        init {
            System.loadLibrary("belkarx")
        }
    }
}
