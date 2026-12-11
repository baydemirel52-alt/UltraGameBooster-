package com.selim.ultragameengine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast

class EmergencyRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()

        Thread {
            try {
                val result = SystemOptimizer.restoreOriginalSystemSettingsSync(appContext)
                appContext.stopService(Intent(appContext, GameOverlayService::class.java))
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(appContext, result, Toast.LENGTH_LONG).show()
                }
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}

class BootCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        val pendingResult = goAsync()

        Thread {
            try {
                // Cihaz açılışında Shizuku henüz aktif değildir; takılı DND ve bayrakları temizler
                SystemOptimizer.restoreOriginalSystemSettingsSync(appContext, fastMode = true)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
