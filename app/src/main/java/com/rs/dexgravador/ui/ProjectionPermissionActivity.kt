package com.rs.dexgravador.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.rs.dexgravador.service.OverlayRecordingService

/**
 * Translucent trampoline Activity to request MediaProjection consent directly from the
 * floating toolbar (also ensures a fresh single-use capture token on Android 14/15).
 */
class ProjectionPermissionActivity : Activity() {

    private var requested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            requested = savedInstanceState.getBoolean(KEY_REQUESTED, false)
        }
        if (!requested) {
            requested = true
            requestCaptureConsent()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_REQUESTED, requested)
    }

    private fun requestCaptureConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Toast.makeText(this, "Captura de tela indisponível.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            val captureIntent = manager.createScreenCaptureIntent()
            @Suppress("DEPRECATION")
            startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
        } catch (e: Throwable) {
            Toast.makeText(this, "Erro ao solicitar captura: ${e.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    @Deprecated("Using standard trampoline result forwarding")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val targetDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, -1)
                val serviceIntent = Intent(this, OverlayRecordingService::class.java).apply {
                    action = OverlayRecordingService.ACTION_START_RECORDING_WITH_TOKEN
                    putExtra(OverlayRecordingService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(OverlayRecordingService.EXTRA_RESULT_DATA, data)
                    if (targetDisplayId >= 0) {
                        putExtra(OverlayRecordingService.EXTRA_DISPLAY_ID, targetDisplayId)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            } else {
                Toast.makeText(this, "Permissão de gravação cancelada.", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val REQ_MEDIA_PROJECTION = 4041
        private const val KEY_REQUESTED = "requested"
        const val EXTRA_DISPLAY_ID = "extra_display_id"

        fun createIntent(context: Context, targetDisplayId: Int = -1): Intent {
            return Intent(context, ProjectionPermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                if (targetDisplayId >= 0) {
                    putExtra(EXTRA_DISPLAY_ID, targetDisplayId)
                }
            }
        }
    }
}
