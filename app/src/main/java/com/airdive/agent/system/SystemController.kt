package com.airdive.agent.system

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import com.airdive.agent.accessibility.AirDiveAccessibilityService

/**
 * Native Android system controls (no root, no ADB required):
 * - Accessibility global actions: real system screenshot, lock screen, power menu, quick settings,
 *   notifications, close shade, split screen.
 * - Hardware & audio controls: flashlight/torch, media/ring/alarm volume, mute/unmute,
 *   media play/pause/next/previous.
 * - System settings & panels: brightness (via WRITE_SETTINGS), Do Not Disturb, Wi-Fi/Internet panel,
 *   Bluetooth, Display, Battery, Location, Airplane mode, timers & alarms.
 */
object SystemController {

    data class Result(val ok: Boolean, val detail: String, val needsPostState: Boolean = false)

    fun execute(
        context: Context,
        acc: AirDiveAccessibilityService?,
        action: String,
        level: Int? = null,
        stream: String? = null,
        panel: String? = null,
        seconds: Int? = null,
        hour: Int? = null,
        minute: Int? = null,
        label: String? = null
    ): Result {
        val act = action.lowercase().trim()
        return when (act) {
            "take_screenshot", "screenshot" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.takeSystemScreenshot()
                Result(
                    ok,
                    if (ok) "Saved a real system screenshot to Gallery." else "System screenshot failed.",
                    needsPostState = false
                )
            }

            "lock_screen", "lock" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("lock_screen")
                Result(ok, if (ok) "Locked screen." else "Could not lock screen.", needsPostState = false)
            }

            "power_menu" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("power_menu")
                Result(ok, if (ok) "Opened power menu." else "Could not open power menu.", needsPostState = true)
            }

            "split_screen" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("split_screen")
                Result(ok, if (ok) "Toggled split screen." else "Could not toggle split screen.", needsPostState = true)
            }

            "quick_settings" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("quick_settings")
                Result(ok, if (ok) "Opened Quick Settings." else "Could not open Quick Settings.", needsPostState = true)
            }

            "notifications" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("notifications")
                Result(ok, if (ok) "Opened Notifications." else "Could not open Notifications.", needsPostState = true)
            }

            "close_shade", "dismiss_shade" -> {
                if (acc == null) return Result(false, "Enable AirDive in Accessibility Settings first.")
                val ok = acc.performSystemGlobal("close_shade")
                Result(ok, if (ok) "Closed notification shade." else "Could not close shade.", needsPostState = true)
            }

            "flashlight_on", "torch_on" -> setFlashlight(context, true)
            "flashlight_off", "torch_off" -> setFlashlight(context, false)

            "volume_up" -> adjustVolume(context, stream, AudioManager.ADJUST_RAISE)
            "volume_down" -> adjustVolume(context, stream, AudioManager.ADJUST_LOWER)
            "volume_mute", "mute_volume" -> adjustVolume(context, stream, AudioManager.ADJUST_MUTE)
            "volume_unmute", "unmute_volume" -> adjustVolume(context, stream, AudioManager.ADJUST_UNMUTE)
            "volume_set" -> setVolumePercent(context, stream, (level ?: 50).coerceIn(0, 100))

            "media_play_pause", "play_pause" -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Toggled media play/pause.")
            "media_next", "next_track" -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT, "Skipped to next track.")
            "media_previous", "previous_track" -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Went to previous track.")

            "brightness_set" -> setBrightnessPercent(context, (level ?: 50).coerceIn(0, 100))
            "brightness_up" -> stepBrightness(context, +20)
            "brightness_down" -> stepBrightness(context, -20)
            "brightness_auto" -> setAutoBrightness(context, true)

            "dnd_on" -> setDoNotDisturb(context, true)
            "dnd_off" -> setDoNotDisturb(context, false)

            "open_panel", "open_settings" -> openSettingsPanel(context, panel ?: "settings")

            "set_timer" -> startTimer(context, (seconds ?: 60).coerceAtLeast(1), label)
            "set_alarm" -> setAlarm(context, (hour ?: 7).coerceIn(0, 23), (minute ?: 0).coerceIn(0, 59), label)

            else -> Result(false, "Unknown system_control action '$action'.")
        }
    }

    private fun setFlashlight(context: Context, enabled: Boolean): Result {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return Result(false, "No flashlight available on this device.")

            cm.setTorchMode(cameraId, enabled)
            Result(true, if (enabled) "Flashlight turned ON." else "Flashlight turned OFF.")
        } catch (e: Exception) {
            Result(false, "Flashlight error: ${e.message}")
        }
    }

    private fun resolveStream(stream: String?): Pair<Int, String> = when (stream?.lowercase()?.trim()) {
        "ring", "ringer", "ringtone" -> AudioManager.STREAM_RING to "ring"
        "alarm" -> AudioManager.STREAM_ALARM to "alarm"
        "call", "voice" -> AudioManager.STREAM_VOICE_CALL to "call"
        "notification", "notifications" -> AudioManager.STREAM_NOTIFICATION to "notification"
        else -> AudioManager.STREAM_MUSIC to "media"
    }

    private fun adjustVolume(context: Context, stream: String?, direction: Int): Result {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val (streamType, name) = resolveStream(stream)
            am.adjustStreamVolume(streamType, direction, AudioManager.FLAG_SHOW_UI)
            val cur = am.getStreamVolume(streamType)
            val max = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val pct = (cur * 100) / max
            Result(true, "Adjusted $name volume (now $pct%).")
        } catch (e: Exception) {
            Result(false, "Volume control failed: ${e.message}")
        }
    }

    private fun setVolumePercent(context: Context, stream: String?, percent: Int): Result {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val (streamType, name) = resolveStream(stream)
            val max = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val target = ((percent / 100f) * max).toInt().coerceIn(0, max)
            am.setStreamVolume(streamType, target, AudioManager.FLAG_SHOW_UI)
            Result(true, "Set $name volume to $percent%.")
        } catch (e: Exception) {
            Result(false, "Volume set failed: ${e.message}")
        }
    }

    private fun dispatchMediaKey(context: Context, keyCode: Int, okMessage: String): Result {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            Result(true, okMessage)
        } catch (e: Exception) {
            Result(false, "Media control failed: ${e.message}")
        }
    }

    private fun setBrightnessPercent(context: Context, percent: Int): Result {
        if (!Settings.System.canWrite(context)) {
            openSettingsPanel(context, "display")
            return Result(
                false,
                "Modify system settings permission is off. Opened Display settings instead (grant System Settings in AirDive for instant brightness control).",
                needsPostState = true
            )
        }
        return try {
            val cr = context.contentResolver
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val value = ((percent / 100f) * 255f).toInt().coerceIn(5, 255)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, value)
            Result(true, "Set screen brightness to $percent%.")
        } catch (e: Exception) {
            Result(false, "Brightness change failed: ${e.message}")
        }
    }

    private fun stepBrightness(context: Context, deltaPercent: Int): Result {
        if (!Settings.System.canWrite(context)) {
            openSettingsPanel(context, "display")
            return Result(
                false,
                "Modify system settings permission is off. Opened Display settings instead.",
                needsPostState = true
            )
        }
        val cur = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val curPct = (cur * 100) / 255
        return setBrightnessPercent(context, (curPct + deltaPercent).coerceIn(5, 100))
    }

    private fun setAutoBrightness(context: Context, enabled: Boolean): Result {
        if (!Settings.System.canWrite(context)) {
            openSettingsPanel(context, "display")
            return Result(false, "Modify system settings permission is off. Opened Display settings.", needsPostState = true)
        }
        val mode = if (enabled) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
        return Result(true, if (enabled) "Auto-brightness enabled." else "Manual brightness enabled.")
    }

    private fun setDoNotDisturb(context: Context, enabled: Boolean): Result {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            openSettingsPanel(context, "dnd")
            return Result(
                false,
                "Do Not Disturb access not granted yet. Opened Do Not Disturb settings.",
                needsPostState = true
            )
        }
        val filter = if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL
        nm.setInterruptionFilter(filter)
        return Result(true, if (enabled) "Do Not Disturb turned ON." else "Do Not Disturb turned OFF.")
    }

    private fun openSettingsPanel(context: Context, panel: String): Result {
        val intentAction = when (panel.lowercase().trim()) {
            "wifi", "wi-fi", "internet" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "sound", "volume" -> Settings.Panel.ACTION_VOLUME
            "display", "brightness", "dark_mode" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane", "airplane_mode" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "dnd", "do_not_disturb" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(intentAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Result(true, "Opened $panel settings.", needsPostState = true)
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Result(true, "Opened Settings.", needsPostState = true)
            } catch (e2: Exception) {
                Result(false, "Could not open $panel settings: ${e2.message}")
            }
        }
    }

    private fun startTimer(context: Context, seconds: Int, label: String?): Result {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result(true, "Started a ${seconds}s timer${label?.let { " ($it)" } ?: ""}.")
        } catch (e: Exception) {
            Result(false, "Could not start timer: ${e.message}")
        }
    }

    private fun setAlarm(context: Context, hour: Int, minute: Int, label: String?): Result {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val formatted = "%02d:%02d".format(hour, minute)
            Result(true, "Set alarm for $formatted${label?.let { " ($it)" } ?: ""}.")
        } catch (e: Exception) {
            Result(false, "Could not set alarm: ${e.message}")
        }
    }
}
