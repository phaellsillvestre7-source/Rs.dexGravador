package com.rs.dexgravador

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class RsDexApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val serviceChannel = NotificationChannel(
                CHANNEL_OVERLAY_SERVICE,
                getString(R.string.notif_channel_service_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_service_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }

            val savedChannel = NotificationChannel(
                CHANNEL_RECORDING_SAVED,
                getString(R.string.notif_channel_saved_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notif_channel_saved_desc)
            }

            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(savedChannel)
        }
    }

    companion object {
        const val CHANNEL_OVERLAY_SERVICE = "rs_dex_overlay_service"
        const val CHANNEL_RECORDING_SAVED = "rs_dex_recording_saved"
    }
}
