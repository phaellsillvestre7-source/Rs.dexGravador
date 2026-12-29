package com.rs.dexgravador.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.rs.dexgravador.R
import com.rs.dexgravador.databinding.ActivityMainBinding
import com.rs.dexgravador.model.AudioSourceOption
import com.rs.dexgravador.model.DisplayTarget
import com.rs.dexgravador.model.RecordingPhase
import com.rs.dexgravador.model.ResolutionPreset
import com.rs.dexgravador.model.SavedRecording
import com.rs.dexgravador.model.ToolbarOrientation
import com.rs.dexgravador.recording.MediaStoreRepository
import com.rs.dexgravador.service.OverlayRecordingService
import com.rs.dexgravador.util.DisplayHelper
import com.rs.dexgravador.util.FormatUtils
import com.rs.dexgravador.util.PreferencesManager
import com.rs.dexgravador.util.ServiceStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PreferencesManager
    private lateinit var adapter: RecordingsAdapter
    private lateinit var displayManager: DisplayManager

    private val displayTargets = mutableListOf<DisplayTarget?>() // null at index 0 = Auto (DeX)
    private var suppressSpinnerCallbacks = false
    private var lastTriggerCount = -1

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissionsUi() }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissionsUi() }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshPermissionsUi() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDisplayList()
        override fun onDisplayRemoved(displayId: Int) = refreshDisplayList()
        override fun onDisplayChanged(displayId: Int) = refreshDisplayList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PreferencesManager(this)
        displayManager = getSystemService(DisplayManager::class.java)

        setupRecyclerView()
        setupPermissionButtons()
        setupActionButtons()
        setupSettingsSpinners()
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        displayManager.registerDisplayListener(displayListener, null)
        refreshPermissionsUi()
        refreshDisplayList()
        loadRecordings()
    }

    override fun onPause() {
        displayManager.unregisterDisplayListener(displayListener)
        super.onPause()
    }

    private fun setupRecyclerView() {
        adapter = RecordingsAdapter(
            scope = lifecycleScope,
            onPlay = { playRecording(it) },
            onShare = { shareRecording(it) },
            onDelete = { confirmDelete(it) }
        )
        binding.recyclerRecordings.layoutManager = LinearLayoutManager(this)
        binding.recyclerRecordings.adapter = adapter
    }

    private fun setupPermissionButtons() {
        binding.btnPermOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        }
        binding.btnPermMic.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        binding.btnPermNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupActionButtons() {
        binding.btnToggleOverlay.setOnClickListener {
            if (!ensureOverlayPermission()) return@setOnClickListener
            if (ServiceStateHolder.state.value.isServiceRunning) {
                OverlayRecordingService.stopOverlay(this)
            } else {
                OverlayRecordingService.startOverlay(this, prefs.preferredDisplayId)
            }
        }

        binding.btnQuickRecord.setOnClickListener {
            if (!ensureOverlayPermission()) return@setOnClickListener
            val phase = ServiceStateHolder.state.value.phase
            if (phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED) {
                OverlayRecordingService.stopRecord(this)
            } else {
                OverlayRecordingService.requestRecord(this, prefs.preferredDisplayId)
            }
        }

        binding.btnLivePause.setOnClickListener {
            val intent = Intent(this, OverlayRecordingService::class.java).apply {
                action = OverlayRecordingService.ACTION_TOGGLE_PAUSE
            }
            startService(intent)
        }
    }

    private fun ensureOverlayPermission(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_overlay_permission_needed, Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return false
        }
        return true
    }

    private fun refreshPermissionsUi() {
        val hasOverlay = Settings.canDrawOverlays(this)
        binding.icPermOverlay.setImageResource(
            if (hasOverlay) R.drawable.ic_check_circle else R.drawable.ic_warning
        )
        binding.btnPermOverlay.text = getString(if (hasOverlay) R.string.perm_ok else R.string.perm_grant)
        binding.btnPermOverlay.isEnabled = !hasOverlay

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        binding.icPermMic.setImageResource(
            if (hasMic) R.drawable.ic_check_circle else R.drawable.ic_warning
        )
        binding.btnPermMic.text = getString(if (hasMic) R.string.perm_ok else R.string.perm_grant)
        binding.btnPermMic.isEnabled = !hasMic

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.rowPermNotif.visibility = View.VISIBLE
            val hasNotif = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            binding.icPermNotif.setImageResource(
                if (hasNotif) R.drawable.ic_check_circle else R.drawable.ic_warning
            )
            binding.btnPermNotif.text = getString(if (hasNotif) R.string.perm_ok else R.string.perm_grant)
            binding.btnPermNotif.isEnabled = !hasNotif
        } else {
            binding.rowPermNotif.visibility = View.GONE
        }
    }

    private fun refreshDisplayList() {
        val dexActive = DisplayHelper.isDexModeActive(this)
        val dexDisplay = DisplayHelper.findDexDisplay(this)
        if (dexActive || dexDisplay != null) {
            binding.tvDexTitle.text = getString(R.string.dex_connected_title)
            binding.tvDexDesc.text = dexDisplay?.let {
                "Monitor detectado: ${it.width}×${it.height}. ${getString(R.string.dex_connected_desc)}"
            } ?: getString(R.string.dex_connected_desc)
        } else {
            binding.tvDexTitle.text = getString(R.string.dex_not_connected_title)
            binding.tvDexDesc.text = getString(R.string.dex_not_connected_desc)
        }

        val available = DisplayHelper.getAvailableDisplays(this)
        displayTargets.clear()
        displayTargets.add(null) // Auto mode
        displayTargets.addAll(available)

        val labels = displayTargets.map { target ->
            target?.label ?: "Automático (prioriza Samsung DeX)"
        }

        suppressSpinnerCallbacks = true
        binding.spinnerDisplay.adapter = darkSpinnerAdapter(labels)
        val selectedIndex = if (prefs.isAutoDisplay()) {
            0
        } else {
            displayTargets.indexOfFirst { it?.displayId == prefs.preferredDisplayId }.takeIf { it >= 0 } ?: 0
        }
        binding.spinnerDisplay.setSelection(selectedIndex)
        suppressSpinnerCallbacks = false
    }

    private fun setupSettingsSpinners() {
        // Display selector listener
        binding.spinnerDisplay.onItemSelectedListener = simpleSelectedListener { pos ->
            val selected = displayTargets.getOrNull(pos)
            val newId = selected?.displayId ?: PreferencesManager.AUTO_DISPLAY_ID
            prefs.preferredDisplayId = newId
            if (ServiceStateHolder.state.value.isServiceRunning) {
                OverlayRecordingService.switchDisplay(this, newId)
            }
        }

        // Resolution
        val resOptions = ResolutionPreset.entries
        binding.spinnerResolution.adapter = darkSpinnerAdapter(resOptions.map { it.label })
        binding.spinnerResolution.setSelection(resOptions.indexOf(prefs.resolution).coerceAtLeast(0))
        binding.spinnerResolution.onItemSelectedListener = simpleSelectedListener { pos ->
            prefs.resolution = resOptions[pos]
        }

        // FPS
        val fpsOptions = listOf(24, 30, 60)
        binding.spinnerFps.adapter = darkSpinnerAdapter(fpsOptions.map { "$it fps" })
        binding.spinnerFps.setSelection(fpsOptions.indexOf(prefs.fps).takeIf { it >= 0 } ?: 1)
        binding.spinnerFps.onItemSelectedListener = simpleSelectedListener { pos ->
            prefs.fps = fpsOptions[pos]
        }

        // Bitrate
        val bitrateOptions = listOf(4, 8, 10, 14, 18)
        binding.spinnerBitrate.adapter = darkSpinnerAdapter(bitrateOptions.map { "$it Mbps" })
        binding.spinnerBitrate.setSelection(bitrateOptions.indexOf(prefs.bitrateMbps).takeIf { it >= 0 } ?: 2)
        binding.spinnerBitrate.onItemSelectedListener = simpleSelectedListener { pos ->
            prefs.bitrateMbps = bitrateOptions[pos]
        }

        // Audio Source
        val audioOptions = AudioSourceOption.entries
        binding.spinnerAudio.adapter = darkSpinnerAdapter(audioOptions.map { it.labelPt })
        binding.spinnerAudio.setSelection(audioOptions.indexOf(prefs.audioSource).coerceAtLeast(0))
        binding.spinnerAudio.onItemSelectedListener = simpleSelectedListener { pos ->
            val chosen = audioOptions[pos]
            prefs.audioSource = chosen
            if (chosen.needsMicPermission &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        // Countdown
        val countdownOptions = listOf(0, 3, 5)
        binding.spinnerCountdown.adapter = darkSpinnerAdapter(
            countdownOptions.map { if (it == 0) "Sem contagem" else "${it}s" }
        )
        binding.spinnerCountdown.setSelection(
            countdownOptions.indexOf(prefs.countdownSeconds).takeIf { it >= 0 } ?: 1
        )
        binding.spinnerCountdown.onItemSelectedListener = simpleSelectedListener { pos ->
            prefs.countdownSeconds = countdownOptions[pos]
        }

        // Orientation
        val orientOptions = listOf(ToolbarOrientation.VERTICAL, ToolbarOrientation.HORIZONTAL)
        binding.spinnerOrientation.adapter = darkSpinnerAdapter(listOf("Vertical", "Horizontal"))
        binding.spinnerOrientation.setSelection(orientOptions.indexOf(prefs.toolbarOrientation).coerceAtLeast(0))
        binding.spinnerOrientation.onItemSelectedListener = simpleSelectedListener { pos ->
            prefs.toolbarOrientation = orientOptions[pos]
        }

        // Clear drawings toggle
        binding.switchClearOnStop.isChecked = prefs.clearDrawingsOnRecordStop
        binding.switchClearOnStop.setOnCheckedChangeListener { _, isChecked ->
            prefs.clearDrawingsOnRecordStop = isChecked
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            ServiceStateHolder.state.collectLatest { state ->
                binding.btnToggleOverlay.text = getString(
                    if (state.isServiceRunning) R.string.btn_stop_overlay else R.string.btn_start_overlay
                )

                val recActive = state.phase == RecordingPhase.RECORDING || state.phase == RecordingPhase.PAUSED
                binding.btnQuickRecord.text = getString(
                    if (recActive) R.string.btn_stop_record else R.string.btn_start_record
                )

                binding.tvStatusBadge.text = when (state.phase) {
                    RecordingPhase.RECORDING -> "● REC"
                    RecordingPhase.PAUSED -> "PAUSADO"
                    RecordingPhase.COUNTDOWN -> "INICIANDO (${state.countdownRemaining}s)"
                    RecordingPhase.IDLE -> if (state.isServiceRunning) "Barra ativa" else "Pronto"
                }

                binding.liveRecordingCard.visibility = if (recActive) View.VISIBLE else View.GONE
                if (recActive) {
                    val label = if (state.phase == RecordingPhase.PAUSED) "Pausado" else "Gravando"
                    binding.tvLiveStatus.text = "$label: ${FormatUtils.formatElapsed(state.elapsedMs)}"
                    binding.btnLivePause.text = getString(
                        if (state.phase == RecordingPhase.PAUSED) {
                            R.string.notif_action_resume
                        } else {
                            R.string.notif_action_pause
                        }
                    )
                }

                if (state.recordingCountTrigger != lastTriggerCount) {
                    lastTriggerCount = state.recordingCountTrigger
                    loadRecordings()
                }
            }
        }
    }

    private fun loadRecordings() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                MediaStoreRepository.listRecordings(applicationContext)
            }
            adapter.submitList(list)
            binding.tvRecordingsCount.text = list.size.toString()
            binding.tvEmptyRecordings.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.recyclerRecordings.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun playRecording(rec: SavedRecording) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(rec.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.toast_no_video_player, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareRecording(rec: SavedRecording) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, rec.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
    }

    private fun confirmDelete(rec: SavedRecording) {
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(getString(R.string.confirm_delete_msg, rec.displayName))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        MediaStoreRepository.deleteVideoOutput(applicationContext, rec.uri)
                    }
                    loadRecordings()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, R.layout.item_spinner_dark, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dark)
        }
    }

    private fun simpleSelectedListener(onSelect: (Int) -> Unit): AdapterView.OnItemSelectedListener {
        return object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!suppressSpinnerCallbacks) onSelect(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }
}
