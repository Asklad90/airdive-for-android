package com.airdive.agent.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.core.SessionBus
import com.airdive.agent.core.SessionState
import com.airdive.agent.data.PrefsManager
import com.airdive.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * Quick Settings Tile modeled on JoyRide's StartTile:
 * pull down Quick Settings from any app and tap AirDive once to start or stop a live session.
 */
class AirDiveTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartListening() {
        super.onStartListening()
        scope.launch {
            SessionBus.snapshot.collect { snap ->
                val active = snap.state != SessionState.IDLE && snap.state != SessionState.ERROR
                updateTile(active, snap.statusText)
            }
        }
    }

    override fun onStopListening() {
        scope.coroutineContext.cancelChildren()
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val snap = SessionBus.snapshot.value
        val active = snap.state != SessionState.IDLE && snap.state != SessionState.ERROR
        if (active) {
            AirDiveSessionService.stop(this)
            updateTile(false, "Off")
            return
        }

        val action = Runnable {
            val prefs = PrefsManager(this)
            val hasMic = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val ready = prefs.apiKey.isNotBlank() && hasMic && AirDiveAccessibilityService.isConnected()

            if (ready) {
                AirDiveSessionService.start(this, autoHome = false)
                updateTile(true, "Connecting")
                // Collapse notification shade so user stays in their current app
                AirDiveAccessibilityService.instance?.pressSystemKey("back")
            } else {
                val open = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = android.app.PendingIntent.getActivity(
                        this,
                        101,
                        open,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(open)
                }
            }
        }

        if (isLocked) unlockAndRun(action) else action.run()
    }

    private fun updateTile(active: Boolean, status: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) status.ifBlank { "Active" } else "Tap to start"
        }
        tile.updateTile()
    }
}
