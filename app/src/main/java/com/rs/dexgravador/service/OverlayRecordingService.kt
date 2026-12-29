package com.rs.dexgravador.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rs.dexgravador.R
import com.rs.dexgravador.RsDexApplication
import com.rs.dexgravador.model.AudioSourceOption
import com.rs.dexgravador.model.DrawingTool
import com.rs.dexgravador.model.RecordingPhase
import com.rs.dexgravador.model.ToolbarOrientation
import com.rs.dexgravador.model.VideoConfig
import com.rs.dexgravador.overlay.DrawingOverlayView
import com.rs.dexgravador.recording.ScreenRecorder
import com.rs.dexgravador.ui.MainActivity
import com.rs.dexgravador.ui.ProjectionPermissionActivity
import com.rs.dexgravador.util.DisplayHelper
import com.rs.dexgravador.util.FormatUtils
import com.rs.dexgravador.util.PreferencesManager
import com.rs.dexgravador.util.ServiceStateHolder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Foreground service hosting the Samsung DeX-aware drawing canvas overlay,
 * draggable/collapsible floating control toolbar, popovers, countdown, and ScreenRecorder.
 */
class OverlayRecordingService : Service(), ScreenRecorder.Listener {

    private lateinit var prefs: PreferencesManager
    private lateinit var screenRecorder: ScreenRecorder
    private lateinit var displayManager: DisplayManager

    private val handler = Handler(Looper.getMainLooper())

    // Display-bound context and WindowManager (points to Samsung DeX monitor when active)
    private var targetDisplayId: Int = Display.DEFAULT_DISPLAY
    private var displayContext: Context? = null
    private var windowManager: WindowManager? = null
    private var displayWidth = 1080
    private var displayHeight = 1920
    private var displayDensityDpi = 420

    // Overlay views
    private var canvasView: DrawingOverlayView? = null
    private var canvasParams: WindowManager.LayoutParams? = null

    private var toolbarView: View? = null
    private var toolbarParams: WindowManager.LayoutParams? = null

    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private var stylePopoverView: View? = null
    private var textInputView: View? = null
    private var countdownView: View? = null

    // Toolbar UI refs
    private var activeTool: DrawingTool = DrawingTool.POINTER
    private var orientation: ToolbarOrientation = ToolbarOrientation.VERTICAL
    private var isCollapsed = false
    private val toolButtons = mutableMapOf<DrawingTool, ImageButton>()

    // Recording timer state
    private var phase: RecordingPhase = RecordingPhase.IDLE
    private var recordStartUptimeMs = 0L
    private var pausedAtUptimeMs = 0L
    private var accumulatedPausedMs = 0L
    private var currentElapsedMs = 0L
    private var countdownLeft = 0
    private var pulseVisible = true

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (phase == RecordingPhase.RECORDING) {
                currentElapsedMs = (SystemClock.uptimeMillis() - recordStartUptimeMs - accumulatedPausedMs)
                    .coerceAtLeast(0L)
                pulseVisible = !pulseVisible
                updateRecordingIndicators()
                ServiceStateHolder.update { it.copy(elapsedMs = currentElapsedMs, phase = phase) }
                updateNotification()
                handler.postDelayed(this, 500L)
            }
        }
    }

    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (phase != RecordingPhase.COUNTDOWN) return
            if (countdownLeft <= 0) {
                removeCountdownOverlay()
                val token = pendingResultData
                val code = pendingResultCode
                pendingResultData = null
                pendingResultCode = 0
                if (token != null) {
                    beginRecordingInternal(code, token)
                } else {
                    phase = RecordingPhase.IDLE
                    updateRecordingIndicators()
                }
                return
            }
            countdownView?.findViewById<TextView>(R.id.tvCountdownNumber)?.text = countdownLeft.toString()
            ServiceStateHolder.update {
                it.copy(phase = RecordingPhase.COUNTDOWN, countdownRemaining = countdownLeft)
            }
            countdownLeft--
            handler.postDelayed(this, 1000L)
        }
    }

    private var pendingResultCode: Int = 0
    private var pendingResultData: Intent? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (prefs.isAutoDisplay() && displayId != Display.DEFAULT_DISPLAY) {
                handler.post { rebindOverlayToBestDisplay() }
            }
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == targetDisplayId) {
                handler.post { rebindOverlayToBestDisplay() }
            }
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == targetDisplayId) {
                val disp = displayManager.getDisplay(displayId) ?: return
                val (w, h, dpi) = DisplayHelper.getRealDisplaySize(this@OverlayRecordingService, disp)
                displayWidth = w
                displayHeight = h
                displayDensityDpi = dpi
                clampFloatingPositions()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PreferencesManager(this)
        screenRecorder = ScreenRecorder(this, this)
        displayManager = getSystemService(DisplayManager::class.java)
        orientation = prefs.toolbarOrientation
        displayManager.registerDisplayListener(displayListener, handler)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_overlay_permission_needed, Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val action = intent?.action ?: ACTION_SHOW_OVERLAY
        val requestedDisplayId = intent?.getIntExtra(EXTRA_DISPLAY_ID, prefs.preferredDisplayId)
            ?: prefs.preferredDisplayId

        when (action) {
            ACTION_SHOW_OVERLAY -> {
                startForegroundSafe(useMediaProjection = false, includeMic = false)
                ensureOverlaysAttached(requestedDisplayId)
            }

            ACTION_SWITCH_DISPLAY -> {
                startForegroundSafe(
                    useMediaProjection = phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED,
                    includeMic = shouldIncludeMicFgs()
                )
                rebindOverlayToDisplay(requestedDisplayId)
            }

            ACTION_REQUEST_RECORD -> {
                startForegroundSafe(useMediaProjection = false, includeMic = false)
                ensureOverlaysAttached(requestedDisplayId)
                launchProjectionPermissionPrompt()
            }

            ACTION_START_RECORDING_WITH_TOKEN -> {
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
                val data = getParcelableIntentCompat(intent, EXTRA_RESULT_DATA)
                if (data != null) {
                    ensureOverlaysAttached(requestedDisplayId)
                    // Start FGS with mediaProjection BEFORE calling getMediaProjection() (Android 14+ rule)
                    startForegroundSafe(
                        useMediaProjection = true,
                        includeMic = shouldIncludeMicFgs()
                    )
                    scheduleRecordingWithCountdown(resultCode, data)
                } else {
                    startForegroundSafe(useMediaProjection = false, includeMic = false)
                }
            }

            ACTION_TOGGLE_PAUSE -> {
                if (phase == RecordingPhase.RECORDING) {
                    pauseRecording()
                } else if (phase == RecordingPhase.PAUSED) {
                    resumeRecording()
                }
            }

            ACTION_STOP_RECORDING -> {
                stopRecording()
            }

            ACTION_STOP_SERVICE -> {
                stopRecording()
                removeAllOverlays()
                ServiceStateHolder.update {
                    it.copy(isServiceRunning = false, phase = RecordingPhase.IDLE, elapsedMs = 0L)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        ServiceStateHolder.update {
            it.copy(
                isServiceRunning = true,
                phase = phase,
                elapsedMs = currentElapsedMs,
                activeDisplayId = targetDisplayId,
                activeDisplayLabel = resolveDisplayLabel()
            )
        }
        updateNotification()
        return START_STICKY
    }

    private fun startForegroundSafe(useMediaProjection: Boolean, includeMic: Boolean) {
        val notification = buildServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgsType = when {
                    useMediaProjection -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    else -> 0
                }
                if (useMediaProjection && includeMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (fgsType != 0) {
                    startForeground(NOTIF_ID_SERVICE, notification, fgsType)
                } else {
                    startForeground(NOTIF_ID_SERVICE, notification)
                }
            } else {
                startForeground(NOTIF_ID_SERVICE, notification)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed with typed FGS, attempting fallback", e)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && useMediaProjection) {
                    startForeground(
                        NOTIF_ID_SERVICE,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIF_ID_SERVICE, notification)
                }
            } catch (e2: Throwable) {
                Log.e(TAG, "Fallback startForeground failed", e2)
            }
        }
    }

    private fun shouldIncludeMicFgs(): Boolean {
        val source = prefs.audioSource
        if (!source.needsMicPermission) return false
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureOverlaysAttached(preferredDisplayId: Int) {
        val display = DisplayHelper.resolveTargetDisplay(this, preferredDisplayId)
        if (canvasView != null && toolbarView != null && targetDisplayId == display.displayId) {
            return
        }
        rebindOverlayToDisplay(preferredDisplayId)
    }

    private fun rebindOverlayToBestDisplay() {
        if (phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED) {
            // Avoid interrupting active recording unless its display vanished
            if (displayManager.getDisplay(targetDisplayId) != null) return
            stopRecording()
        }
        rebindOverlayToDisplay(prefs.preferredDisplayId)
    }

    private fun rebindOverlayToDisplay(preferredDisplayId: Int) {
        removeAllOverlays()

        val display = DisplayHelper.resolveTargetDisplay(this, preferredDisplayId)
        targetDisplayId = display.displayId
        val (w, h, dpi) = DisplayHelper.getRealDisplaySize(this, display)
        displayWidth = w
        displayHeight = h
        displayDensityDpi = dpi

        val dCtx = DisplayHelper.createDisplayContextSafe(this, display)
        displayContext = ContextThemeWrapper(dCtx, R.style.Theme_RsDexGravador)
        windowManager = dCtx.getSystemService(WindowManager::class.java)

        attachCanvasOverlay()
        attachToolbarOverlay()
        applyToolState(activeTool)
        updateRecordingIndicators()

        ServiceStateHolder.update {
            it.copy(
                activeDisplayId = targetDisplayId,
                activeDisplayLabel = resolveDisplayLabel()
            )
        }
    }

    private fun resolveDisplayLabel(): String {
        val d = displayManager.getDisplay(targetDisplayId)
        return if (targetDisplayId != Display.DEFAULT_DISPLAY) {
            "Samsung DeX (${displayWidth}×${displayHeight})"
        } else {
            val name = d?.name ?: "Tela principal"
            "$name (${displayWidth}×${displayHeight})"
        }
    }

    private fun attachCanvasOverlay() {
        val wm = windowManager ?: return
        val ctx = displayContext ?: return

        val view = DrawingOverlayView(ctx).apply {
            brushColor = prefs.brushColor
            strokeWidthPx = prefs.strokeWidthPx
            fillShapes = prefs.fillShapes
            activeTool = this@OverlayRecordingService.activeTool
            onHistoryChanged = { canUndo, canRedo, _ ->
                updateHistoryButtons(canUndo, canRedo)
            }
            onRequestTextInput = { x, y ->
                showTextInputPopover(x, y)
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            canvasFlagsFor(activeTool),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            wm.addView(view, params)
            canvasView = view
            canvasParams = params
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to add canvas overlay", e)
            Toast.makeText(this, "Erro ao criar camada de desenho.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun canvasFlagsFor(tool: DrawingTool): Int {
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        return if (tool == DrawingTool.POINTER) {
            base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            base
        }
    }

    @SuppressLint("InflateParams")
    private fun attachToolbarOverlay() {
        val wm = windowManager ?: return
        val ctx = displayContext ?: return

        val root = LayoutInflater.from(ctx).inflate(R.layout.overlay_toolbar, null)
        bindToolbarViews(root)
        applyToolbarOrientation(root)

        val defaultX = (displayWidth - dpToPx(64)).coerceAtLeast(dpToPx(16))
        val defaultY = (displayHeight / 6).coerceAtLeast(dpToPx(48))
        val startX = prefs.lastToolbarX.takeIf { it in 0..(displayWidth - dpToPx(48)) } ?: defaultX
        val startY = prefs.lastToolbarY.takeIf { it in 0..(displayHeight - dpToPx(80)) } ?: defaultY

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }

        setupDragHandle(root.findViewById(R.id.btnDrag), root, params, savePosition = true)

        try {
            wm.addView(root, params)
            toolbarView = root
            toolbarParams = params
            root.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to add toolbar overlay", e)
        }
    }

    private fun bindToolbarViews(root: View) {
        toolButtons.clear()

        val btnRecord = root.findViewById<ImageButton>(R.id.btnRecord)
        val btnPause = root.findViewById<ImageButton>(R.id.btnPause)
        val btnPointer = root.findViewById<ImageButton>(R.id.btnPointer)
        val btnBrush = root.findViewById<ImageButton>(R.id.btnBrush)
        val btnHighlighter = root.findViewById<ImageButton>(R.id.btnHighlighter)
        val btnArrow = root.findViewById<ImageButton>(R.id.btnArrow)
        val btnLine = root.findViewById<ImageButton>(R.id.btnLine)
        val btnCircle = root.findViewById<ImageButton>(R.id.btnCircle)
        val btnRect = root.findViewById<ImageButton>(R.id.btnRect)
        val btnText = root.findViewById<ImageButton>(R.id.btnText)
        val btnLaser = root.findViewById<ImageButton>(R.id.btnLaser)
        val btnEraser = root.findViewById<ImageButton>(R.id.btnEraser)

        toolButtons[DrawingTool.POINTER] = btnPointer
        toolButtons[DrawingTool.BRUSH] = btnBrush
        toolButtons[DrawingTool.HIGHLIGHTER] = btnHighlighter
        toolButtons[DrawingTool.ARROW] = btnArrow
        toolButtons[DrawingTool.LINE] = btnLine
        toolButtons[DrawingTool.CIRCLE] = btnCircle
        toolButtons[DrawingTool.RECTANGLE] = btnRect
        toolButtons[DrawingTool.TEXT] = btnText
        toolButtons[DrawingTool.LASER] = btnLaser
        toolButtons[DrawingTool.ERASER] = btnEraser

        btnRecord.setOnClickListener { onRecordButtonClicked() }
        btnPause.setOnClickListener {
            if (phase == RecordingPhase.RECORDING) pauseRecording() else resumeRecording()
        }

        toolButtons.forEach { (tool, btn) ->
            btn.setOnClickListener {
                // Clicking active drawing tool toggles back to Cursor pass-through
                val nextTool = if (activeTool == tool && tool != DrawingTool.POINTER) {
                    DrawingTool.POINTER
                } else {
                    tool
                }
                applyToolState(nextTool)
                removeStylePopover()
            }
        }

        root.findViewById<FrameLayout>(R.id.btnStyle).setOnClickListener {
            toggleStylePopover()
        }

        root.findViewById<ImageButton>(R.id.btnUndo).setOnClickListener {
            canvasView?.undo()
        }

        root.findViewById<ImageButton>(R.id.btnRedo).setOnClickListener {
            canvasView?.redo()
        }

        root.findViewById<ImageButton>(R.id.btnToggleVisibility).setOnClickListener { btn ->
            val canvas = canvasView ?: return@setOnClickListener
            canvas.drawingsVisible = !canvas.drawingsVisible
            (btn as ImageButton).setImageResource(
                if (canvas.drawingsVisible) R.drawable.ic_eye else R.drawable.ic_eye_off
            )
        }

        root.findViewById<ImageButton>(R.id.btnClear).setOnClickListener {
            canvasView?.clearAll()
        }

        root.findViewById<ImageButton>(R.id.btnRotate).setOnClickListener {
            orientation = orientation.toggled()
            prefs.toolbarOrientation = orientation
            applyToolbarOrientation(root)
            clampFloatingPositions()
            removeStylePopover()
        }

        root.findViewById<ImageButton>(R.id.btnCollapse).setOnClickListener {
            collapseToolbar()
        }

        root.findViewById<ImageButton>(R.id.btnClose).setOnClickListener {
            stopRecording()
            removeAllOverlays()
            ServiceStateHolder.update {
                it.copy(isServiceRunning = false, phase = RecordingPhase.IDLE, elapsedMs = 0L)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        updateColorSwatchDot(root)
        updateHistoryButtons(canUndo = false, canRedo = false)
    }

    private fun applyToolbarOrientation(root: View) {
        val dockRoot = root.findViewById<LinearLayout>(R.id.dockRoot)
        val toolsContainer = root.findViewById<LinearLayout>(R.id.toolsContainer)
        val isVert = orientation == ToolbarOrientation.VERTICAL

        dockRoot.orientation = if (isVert) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        toolsContainer.orientation = if (isVert) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        val divIds = listOf(R.id.div1, R.id.div2, R.id.div3)
        divIds.forEach { id ->
            val div = root.findViewById<View>(id)
            val lp = div.layoutParams as LinearLayout.LayoutParams
            if (isVert) {
                lp.width = dpToPx(26)
                lp.height = dpToPx(1)
                lp.setMargins(0, dpToPx(4), 0, dpToPx(4))
            } else {
                lp.width = dpToPx(1)
                lp.height = dpToPx(26)
                lp.setMargins(dpToPx(4), 0, dpToPx(4), 0)
            }
            div.layoutParams = lp
        }

        val dragHandle = root.findViewById<ImageView>(R.id.btnDrag)
        dragHandle.rotation = if (isVert) 0f else 90f

        val params = toolbarParams
        if (params != null && root.isAttachedToWindow) {
            try {
                windowManager?.updateViewLayout(root, params)
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyToolState(tool: DrawingTool) {
        activeTool = tool
        toolButtons.forEach { (t, btn) -> btn.isSelected = (t == tool) }

        val canvas = canvasView
        val cParams = canvasParams
        if (canvas != null && cParams != null) {
            canvas.activeTool = tool
            cParams.flags = canvasFlagsFor(tool)
            try {
                windowManager?.updateViewLayout(canvas, cParams)
            } catch (_: Throwable) {
            }
        }

        pillView?.findViewById<ImageButton>(R.id.pillBtnBrush)?.isSelected =
            (tool != DrawingTool.POINTER)
    }

    private fun updateHistoryButtons(canUndo: Boolean, canRedo: Boolean) {
        val root = toolbarView ?: return
        root.findViewById<ImageButton>(R.id.btnUndo).apply {
            isEnabled = canUndo
            alpha = if (canUndo) 1f else 0.38f
        }
        root.findViewById<ImageButton>(R.id.btnRedo).apply {
            isEnabled = canRedo
            alpha = if (canRedo) 1f else 0.38f
        }
    }

    private fun updateColorSwatchDot(root: View) {
        val dot = root.findViewById<View>(R.id.colorSwatchDot)
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(prefs.brushColor)
            setStroke(dpToPx(2), Color.WHITE)
        }
        dot.background = drawable
    }

    @SuppressLint("InflateParams")
    private fun collapseToolbar() {
        isCollapsed = true
        removeStylePopover()
        toolbarView?.visibility = View.GONE

        if (pillView == null) {
            val wm = windowManager ?: return
            val ctx = displayContext ?: return
            val pill = LayoutInflater.from(ctx).inflate(R.layout.overlay_collapsed_pill, null)
            val tParams = toolbarParams
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (tParams?.x ?: dpToPx(24)).coerceIn(0, (displayWidth - dpToPx(150)).coerceAtLeast(0))
                y = (tParams?.y ?: dpToPx(64)).coerceIn(0, (displayHeight - dpToPx(60)).coerceAtLeast(0))
            }

            pill.findViewById<ImageButton>(R.id.pillBtnRecord).setOnClickListener {
                onRecordButtonClicked()
            }
            pill.findViewById<ImageButton>(R.id.pillBtnBrush).setOnClickListener {
                val next = if (activeTool == DrawingTool.POINTER) DrawingTool.BRUSH else DrawingTool.POINTER
                applyToolState(next)
            }
            pill.findViewById<ImageButton>(R.id.pillBtnExpand).setOnClickListener {
                expandToolbar()
            }

            setupDragHandle(pill.findViewById(R.id.pillRoot), pill, params, savePosition = false)

            try {
                wm.addView(pill, params)
                pillView = pill
                pillParams = params
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to add collapsed pill", e)
            }
        } else {
            pillView?.visibility = View.VISIBLE
        }
        updateRecordingIndicators()
    }

    private fun expandToolbar() {
        isCollapsed = false
        pillView?.visibility = View.GONE
        toolbarView?.visibility = View.VISIBLE
        clampFloatingPositions()
        updateRecordingIndicators()
    }

    @SuppressLint("InflateParams")
    private fun toggleStylePopover() {
        if (stylePopoverView != null) {
            removeStylePopover()
            return
        }
        val wm = windowManager ?: return
        val ctx = displayContext ?: return

        val pop = LayoutInflater.from(ctx).inflate(R.layout.overlay_style_popover, null)
        pop.findViewById<ImageButton>(R.id.btnCloseStyle).setOnClickListener {
            removeStylePopover()
        }

        val row1 = pop.findViewById<LinearLayout>(R.id.colorRow1)
        val row2 = pop.findViewById<LinearLayout>(R.id.colorRow2)
        val swatchViews = mutableListOf<Pair<Int, View>>()

        fun refreshSwatchSelection() {
            val current = prefs.brushColor
            swatchViews.forEach { (color, view) ->
                view.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    if (color == current) {
                        setStroke(dpToPx(3), Color.WHITE)
                    } else {
                        setStroke(dpToPx(1), Color.argb(110, 255, 255, 255))
                    }
                }
            }
        }

        PALETTE_COLORS.forEachIndexed { idx, color ->
            val swatch = View(ctx).apply {
                val size = dpToPx(34)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    setMargins(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
                }
                setOnClickListener {
                    prefs.brushColor = color
                    canvasView?.brushColor = color
                    toolbarView?.let { updateColorSwatchDot(it) }
                    updateStrokePreviewDot(pop, prefs.strokeWidthPx, color)
                    refreshSwatchSelection()
                }
            }
            swatchViews.add(color to swatch)
            if (idx < 4) row1.addView(swatch) else row2.addView(swatch)
        }
        refreshSwatchSelection()

        val tvStroke = pop.findViewById<TextView>(R.id.tvStrokeWidth)
        val seekStroke = pop.findViewById<SeekBar>(R.id.seekStrokeWidth)
        val currentWidth = prefs.strokeWidthPx.roundToInt().coerceIn(2, 32)
        seekStroke.progress = currentWidth - 2
        tvStroke.text = "Espessura: $currentWidth px"
        updateStrokePreviewDot(pop, currentWidth.toFloat(), prefs.brushColor)

        seekStroke.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val px = (progress + 2).toFloat()
                prefs.strokeWidthPx = px
                canvasView?.strokeWidthPx = px
                tvStroke.text = "Espessura: ${px.toInt()} px"
                updateStrokePreviewDot(pop, px, prefs.brushColor)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val cbFill = pop.findViewById<CheckBox>(R.id.cbFillShapes)
        cbFill.isChecked = prefs.fillShapes
        cbFill.setOnCheckedChangeListener { _, isChecked ->
            prefs.fillShapes = isChecked
            canvasView?.fillShapes = isChecked
        }

        val tParams = toolbarParams
        val popW = dpToPx(250)
        val popX = if (tParams != null && tParams.x > displayWidth / 2) {
            (tParams.x - popW - dpToPx(12)).coerceAtLeast(dpToPx(12))
        } else {
            ((tParams?.x ?: dpToPx(16)) + dpToPx(64)).coerceAtMost((displayWidth - popW - dpToPx(12)).coerceAtLeast(0))
        }
        val popY = (tParams?.y ?: dpToPx(90)).coerceIn(dpToPx(24), (displayHeight - dpToPx(290)).coerceAtLeast(24))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = popX
            y = popY
        }

        try {
            wm.addView(pop, params)
            stylePopoverView = pop
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to show style popover", e)
        }
    }

    private fun updateStrokePreviewDot(pop: View, widthPx: Float, color: Int) {
        val dot = pop.findViewById<View>(R.id.strokePreviewDot)
        val size = (widthPx * 0.9f).roundToInt().coerceIn(dpToPx(4), dpToPx(26))
        val lp = dot.layoutParams
        lp.width = size
        lp.height = size
        dot.layoutParams = lp
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun removeStylePopover() {
        val view = stylePopoverView ?: return
        stylePopoverView = null
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("InflateParams")
    private fun showTextInputPopover(targetX: Float, targetY: Float) {
        removeTextInputPopover()
        val wm = windowManager ?: return
        val ctx = displayContext ?: return

        val pop = LayoutInflater.from(ctx).inflate(R.layout.overlay_text_input, null)
        val edit = pop.findViewById<EditText>(R.id.etAnnotationText)
        val btnCancel = pop.findViewById<Button>(R.id.btnCancelText)
        val btnAdd = pop.findViewById<Button>(R.id.btnAddText)

        fun commitText() {
            val content = edit.text?.toString().orEmpty()
            if (content.isNotBlank()) {
                canvasView?.addTextAnnotation(targetX, targetY, content)
            }
            removeTextInputPopover()
        }

        btnCancel.setOnClickListener { removeTextInputPopover() }
        btnAdd.setOnClickListener { commitText() }
        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitText()
                true
            } else {
                false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }

        try {
            wm.addView(pop, params)
            textInputView = pop
            edit.requestFocus()
            handler.postDelayed({
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }, 100L)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to show text input popover", e)
        }
    }

    private fun removeTextInputPopover() {
        val view = textInputView ?: return
        textInputView = null
        try {
            val imm = displayContext?.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
            windowManager?.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("InflateParams")
    private fun showCountdownOverlay(seconds: Int) {
        removeCountdownOverlay()
        val wm = windowManager ?: return
        val ctx = displayContext ?: return
        val view = LayoutInflater.from(ctx).inflate(R.layout.overlay_countdown, null)
        view.findViewById<TextView>(R.id.tvCountdownNumber).text = seconds.toString()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        try {
            wm.addView(view, params)
            countdownView = view
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to show countdown overlay", e)
        }
    }

    private fun removeCountdownOverlay() {
        val view = countdownView ?: return
        countdownView = null
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    private fun onRecordButtonClicked() {
        when (phase) {
            RecordingPhase.IDLE -> launchProjectionPermissionPrompt()
            RecordingPhase.COUNTDOWN -> {
                handler.removeCallbacks(countdownRunnable)
                removeCountdownOverlay()
                pendingResultData = null
                phase = RecordingPhase.IDLE
                updateRecordingIndicators()
                ServiceStateHolder.update { it.copy(phase = RecordingPhase.IDLE, countdownRemaining = 0) }
            }
            RecordingPhase.RECORDING, RecordingPhase.PAUSED -> stopRecording()
        }
    }

    private fun launchProjectionPermissionPrompt() {
        val intent = ProjectionPermissionActivity.createIntent(this, targetDisplayId)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && targetDisplayId != Display.DEFAULT_DISPLAY) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(targetDisplayId)
                startActivity(intent, opts.toBundle())
            } else {
                startActivity(intent)
            }
        } catch (_: Throwable) {
            startActivity(intent)
        }
    }

    private fun scheduleRecordingWithCountdown(resultCode: Int, data: Intent) {
        val countdownSec = prefs.countdownSeconds
        if (countdownSec <= 0) {
            beginRecordingInternal(resultCode, data)
            return
        }
        pendingResultCode = resultCode
        pendingResultData = data
        countdownLeft = countdownSec
        phase = RecordingPhase.COUNTDOWN
        showCountdownOverlay(countdownSec)
        updateRecordingIndicators()
        handler.removeCallbacks(countdownRunnable)
        handler.post(countdownRunnable)
    }

    private fun beginRecordingInternal(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java) ?: return
        val projection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Throwable) {
            Log.e(TAG, "getMediaProjection failed", e)
            Toast.makeText(this, "Falha ao obter permissão de tela: ${e.message}", Toast.LENGTH_LONG).show()
            phase = RecordingPhase.IDLE
            updateRecordingIndicators()
            startForegroundSafe(useMediaProjection = false, includeMic = false)
            return
        }

        val (encW, encH) = DisplayHelper.computeEncoderDimensions(
            displayWidth,
            displayHeight,
            prefs.resolution
        )
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val config = VideoConfig(
            width = encW,
            height = encH,
            densityDpi = displayDensityDpi,
            fps = prefs.fps,
            bitrateBps = DisplayHelper.recommendedBitrateBps(prefs.bitrateMbps),
            audioSource = prefs.audioSource
        )

        val started = screenRecorder.start(projection, config, hasMic)
        if (started) {
            phase = RecordingPhase.RECORDING
            recordStartUptimeMs = SystemClock.uptimeMillis()
            accumulatedPausedMs = 0L
            currentElapsedMs = 0L
            pulseVisible = true
            updateRecordingIndicators()
            ServiceStateHolder.update {
                it.copy(phase = RecordingPhase.RECORDING, elapsedMs = 0L, countdownRemaining = 0)
            }
            handler.removeCallbacks(timerRunnable)
            handler.post(timerRunnable)
            updateNotification()
        } else {
            phase = RecordingPhase.IDLE
            updateRecordingIndicators()
            startForegroundSafe(useMediaProjection = false, includeMic = false)
        }
    }

    private fun pauseRecording() {
        if (phase != RecordingPhase.RECORDING) return
        screenRecorder.pause()
        phase = RecordingPhase.PAUSED
        pausedAtUptimeMs = SystemClock.uptimeMillis()
        handler.removeCallbacks(timerRunnable)
        updateRecordingIndicators()
        ServiceStateHolder.update { it.copy(phase = RecordingPhase.PAUSED, elapsedMs = currentElapsedMs) }
        updateNotification()
    }

    private fun resumeRecording() {
        if (phase != RecordingPhase.PAUSED) return
        accumulatedPausedMs += (SystemClock.uptimeMillis() - pausedAtUptimeMs).coerceAtLeast(0L)
        screenRecorder.resume()
        phase = RecordingPhase.RECORDING
        pulseVisible = true
        updateRecordingIndicators()
        ServiceStateHolder.update { it.copy(phase = RecordingPhase.RECORDING, elapsedMs = currentElapsedMs) }
        handler.removeCallbacks(timerRunnable)
        handler.post(timerRunnable)
        updateNotification()
    }

    private fun stopRecording() {
        handler.removeCallbacks(timerRunnable)
        handler.removeCallbacks(countdownRunnable)
        removeCountdownOverlay()

        val wasActive = (phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED)
        phase = RecordingPhase.IDLE
        currentElapsedMs = 0L
        pendingResultData = null

        if (wasActive) {
            val savedUri = screenRecorder.stop()
            if (savedUri != null) {
                onRecordingSaved(savedUri)
            }
            if (prefs.clearDrawingsOnRecordStop) {
                canvasView?.clearAll()
            }
        }

        updateRecordingIndicators()
        ServiceStateHolder.update {
            it.copy(phase = RecordingPhase.IDLE, elapsedMs = 0L, countdownRemaining = 0)
        }
        // Return foreground service safely to specialUse mode so toolbar remains alive
        startForegroundSafe(useMediaProjection = false, includeMic = false)
        updateNotification()
    }

    private fun updateRecordingIndicators() {
        val active = phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED
        val formatted = FormatUtils.formatElapsed(currentElapsedMs)

        toolbarView?.let { root ->
            val btnRec = root.findViewById<ImageButton>(R.id.btnRecord)
            val btnPause = root.findViewById<ImageButton>(R.id.btnPause)
            val timerBadge = root.findViewById<View>(R.id.timerBadge)
            val pulseDot = root.findViewById<View>(R.id.recPulseDot)
            val tvTimer = root.findViewById<TextView>(R.id.tvRecTimer)

            btnRec.setImageResource(if (active) R.drawable.ic_stop else R.drawable.ic_record)
            btnPause.visibility = if (active) View.VISIBLE else View.GONE
            btnPause.setImageResource(
                if (phase == RecordingPhase.PAUSED) R.drawable.ic_play else R.drawable.ic_pause
            )
            timerBadge.visibility = if (active) View.VISIBLE else View.GONE
            tvTimer.text = formatted
            pulseDot.alpha = if (phase == RecordingPhase.RECORDING) {
                if (pulseVisible) 1f else 0.35f
            } else {
                0.5f
            }
        }

        pillView?.let { pill ->
            val pillRec = pill.findViewById<ImageButton>(R.id.pillBtnRecord)
            val pillTimer = pill.findViewById<TextView>(R.id.pillTimer)
            pillRec.setImageResource(if (active) R.drawable.ic_stop else R.drawable.ic_record)
            pillTimer.visibility = if (active) View.VISIBLE else View.GONE
            pillTimer.text = formatted
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragHandle(
        handle: View,
        overlayRoot: View,
        params: WindowManager.LayoutParams,
        savePosition: Boolean
    ) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).roundToInt()
                    val dy = (event.rawY - touchStartY).roundToInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxW = (displayWidth - overlayRoot.width).coerceAtLeast(0)
                        val maxH = (displayHeight - overlayRoot.height).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxW)
                        params.y = (initialY + dy).coerceIn(0, maxH)
                        try {
                            windowManager?.updateViewLayout(overlayRoot, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging && savePosition) {
                        prefs.lastToolbarX = params.x
                        prefs.lastToolbarY = params.y
                    }
                    dragging
                }

                else -> false
            }
        }
    }

    private fun clampFloatingPositions() {
        val wm = windowManager ?: return
        toolbarView?.let { v ->
            toolbarParams?.let { p ->
                val maxW = (displayWidth - v.width.coerceAtLeast(dpToPx(48))).coerceAtLeast(0)
                val maxH = (displayHeight - v.height.coerceAtLeast(dpToPx(48))).coerceAtLeast(0)
                p.x = p.x.coerceIn(0, maxW)
                p.y = p.y.coerceIn(0, maxH)
                try {
                    wm.updateViewLayout(v, p)
                } catch (_: Throwable) {
                }
            }
        }
        pillView?.let { v ->
            pillParams?.let { p ->
                val maxW = (displayWidth - v.width.coerceAtLeast(dpToPx(120))).coerceAtLeast(0)
                val maxH = (displayHeight - v.height.coerceAtLeast(dpToPx(48))).coerceAtLeast(0)
                p.x = p.x.coerceIn(0, maxW)
                p.y = p.y.coerceIn(0, maxH)
                try {
                    wm.updateViewLayout(v, p)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun removeAllOverlays() {
        removeStylePopover()
        removeTextInputPopover()
        removeCountdownOverlay()
        val wm = windowManager
        listOf(pillView, toolbarView, canvasView).forEach { view ->
            if (view != null) {
                try {
                    wm?.removeViewImmediate(view)
                } catch (_: Throwable) {
                }
            }
        }
        pillView = null
        toolbarView = null
        canvasView = null
        pillParams = null
        toolbarParams = null
        canvasParams = null
    }

    override fun onRecordingSaved(uri: Uri) {
        ServiceStateHolder.notifyRecordingSaved(uri)
        Toast.makeText(this, R.string.toast_recording_saved, Toast.LENGTH_LONG).show()
        showSavedNotification(uri)
    }

    override fun onRecordingError(message: String) {
        ServiceStateHolder.notifyError(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onProjectionStoppedExternally() {
        handler.removeCallbacks(timerRunnable)
        phase = RecordingPhase.IDLE
        currentElapsedMs = 0L
        updateRecordingIndicators()
        ServiceStateHolder.update { it.copy(phase = RecordingPhase.IDLE, elapsedMs = 0L) }
        startForegroundSafe(useMediaProjection = false, includeMic = false)
        updateNotification()
    }

    private fun buildServiceNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val formatted = FormatUtils.formatElapsed(currentElapsedMs)
        val contentText = when (phase) {
            RecordingPhase.RECORDING -> getString(R.string.notif_recording_active, formatted)
            RecordingPhase.PAUSED -> getString(R.string.notif_recording_paused, formatted)
            else -> getString(R.string.notif_overlay_active)
        }

        val builder = NotificationCompat.Builder(this, RsDexApplication.CHANNEL_OVERLAY_SERVICE)
            .setSmallIcon(R.drawable.ic_video)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED) {
            val pausePi = serviceActionPi(ACTION_TOGGLE_PAUSE, 11)
            val stopPi = serviceActionPi(ACTION_STOP_RECORDING, 12)
            builder.addAction(
                if (phase == RecordingPhase.PAUSED) R.drawable.ic_play else R.drawable.ic_pause,
                getString(if (phase == RecordingPhase.PAUSED) R.string.notif_action_resume else R.string.notif_action_pause),
                pausePi
            )
            builder.addAction(R.drawable.ic_stop, getString(R.string.notif_action_stop), stopPi)
        } else {
            val closePi = serviceActionPi(ACTION_STOP_SERVICE, 13)
            builder.addAction(R.drawable.ic_close, getString(R.string.notif_action_close), closePi)
        }

        return builder.build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID_SERVICE, buildServiceNotification())
    }

    private fun showSavedNotification(uri: Uri) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            this,
            20,
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, RsDexApplication.CHANNEL_RECORDING_SAVED)
            .setSmallIcon(R.drawable.ic_check_circle)
            .setContentTitle(getString(R.string.notif_saved_title))
            .setContentText(getString(R.string.notif_saved_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        getSystemService(NotificationManager::class.java)?.notify(
            (System.currentTimeMillis() and 0x7FFF).toInt() + 100,
            notification
        )
    }

    private fun serviceActionPi(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, OverlayRecordingService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @Suppress("DEPRECATION")
    private fun getParcelableIntentCompat(intent: Intent?, key: String): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Intent::class.java)
        } else {
            intent.getParcelableExtra(key)
        }
    }

    private fun dpToPx(dp: Int): Int {
        val density = displayContext?.resources?.displayMetrics?.density
            ?: resources.displayMetrics.density
        return (dp * density).roundToInt()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        displayManager.unregisterDisplayListener(displayListener)
        stopRecording()
        removeAllOverlays()
        ServiceStateHolder.update {
            it.copy(isServiceRunning = false, phase = RecordingPhase.IDLE, elapsedMs = 0L)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RsDexOverlayService"
        private const val NOTIF_ID_SERVICE = 1001

        const val ACTION_SHOW_OVERLAY = "com.rs.dexgravador.ACTION_SHOW_OVERLAY"
        const val ACTION_SWITCH_DISPLAY = "com.rs.dexgravador.ACTION_SWITCH_DISPLAY"
        const val ACTION_REQUEST_RECORD = "com.rs.dexgravador.ACTION_REQUEST_RECORD"
        const val ACTION_START_RECORDING_WITH_TOKEN = "com.rs.dexgravador.ACTION_START_RECORDING_WITH_TOKEN"
        const val ACTION_TOGGLE_PAUSE = "com.rs.dexgravador.ACTION_TOGGLE_PAUSE"
        const val ACTION_STOP_RECORDING = "com.rs.dexgravador.ACTION_STOP_RECORDING"
        const val ACTION_STOP_SERVICE = "com.rs.dexgravador.ACTION_STOP_SERVICE"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_DISPLAY_ID = "extra_display_id"

        val PALETTE_COLORS = listOf(
            Color.parseColor("#FF3B5C"), // Crimson
            Color.parseColor("#FACC15"), // Bright Yellow
            Color.parseColor("#22C55E"), // Neon Green
            Color.parseColor("#38BDF8"), // DeX Cyan
            Color.parseColor("#3B82F6"), // Electric Blue
            Color.parseColor("#C084FC"), // Purple
            Color.parseColor("#FFFFFF"), // White
            Color.parseColor("#111827")  // Charcoal Black
        )

        fun startOverlay(context: Context, displayId: Int = PreferencesManager.AUTO_DISPLAY_ID) {
            val intent = Intent(context, OverlayRecordingService::class.java).apply {
                action = ACTION_SHOW_OVERLAY
                putExtra(EXTRA_DISPLAY_ID, displayId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun switchDisplay(context: Context, displayId: Int) {
            val intent = Intent(context, OverlayRecordingService::class.java).apply {
                action = ACTION_SWITCH_DISPLAY
                putExtra(EXTRA_DISPLAY_ID, displayId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun requestRecord(context: Context, displayId: Int) {
            val intent = Intent(context, OverlayRecordingService::class.java).apply {
                action = ACTION_REQUEST_RECORD
                putExtra(EXTRA_DISPLAY_ID, displayId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopRecord(context: Context) {
            val intent = Intent(context, OverlayRecordingService::class.java).apply {
                action = ACTION_STOP_RECORDING
            }
            context.startService(intent)
        }

        fun stopOverlay(context: Context) {
            val intent = Intent(context, OverlayRecordingService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            context.startService(intent)
        }
    }
}
