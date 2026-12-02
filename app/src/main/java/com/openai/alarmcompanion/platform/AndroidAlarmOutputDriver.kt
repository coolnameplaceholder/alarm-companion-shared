package com.openai.alarmcompanion.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.AlarmRecord

class AndroidAlarmOutputDriver(private val context: Context) : AlarmOutputDriver {
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val rampHandler = Handler(Looper.getMainLooper())
    private var rampStartedAtElapsedMs = 0L
    private var rampDurationMs = 60_000L
    private var initialGain = 0.05f
    private val rampStep = object : Runnable {
        override fun run() {
            val activePlayer = player ?: return
            val elapsed = (SystemClock.elapsedRealtime() - rampStartedAtElapsedMs).coerceAtLeast(0L)
            val gain = (initialGain + (1f - initialGain) * elapsed.toFloat() / rampDurationMs).coerceAtMost(1f)
            runCatching { activePlayer.setVolume(gain, gain) }
            if (gain < 1f && activePlayer === player) rampHandler.postDelayed(this, RAMP_STEP_MS)
        }
    }

    override fun start(record: AlarmRecord): OutputStartResult {
        stop()
        return when (record.mode) {
            AlarmMode.LOUD, AlarmMode.URGENT, AlarmMode.GENTLE -> {
                val profile=AlarmSoundProfiles.resolve(record.mode,AlarmSoundPreferences(context).selected(record.mode).id)
                val vibrationFailure = runCatching { startVibration(profile.gentleVibration) }.exceptionOrNull()
                val audio = runCatching { startAudio(profile) }
                val audioFailure = audio.exceptionOrNull()
                when {
                    audioFailure == null -> OutputStartResult(
                        true, AlarmEventType.SOUND_STARTED,
                        if (vibrationFailure == null) "audio=${audio.getOrNull()}; vibration=on"
                        else "audio=${audio.getOrNull()}; vibration=failed; degraded=${vibrationFailure.safeMessage()}"
                    )
                    vibrationFailure == null -> OutputStartResult(
                        true, AlarmEventType.VIBRATION_STARTED,
                        "audio=failed; vibration=on; degraded=${audioFailure.safeMessage()}",
                        errorCode = "audio_failed_vibration_fallback",
                        errorDetail = audioFailure.safeMessage()
                    )
                    else -> OutputStartResult(
                        false, AlarmEventType.OUTPUT_STARTED,
                        errorCode = "audio_and_vibration_failed",
                        errorDetail = "audio=${audioFailure.safeMessage()}; vibration=${vibrationFailure.safeMessage()}"
                    )
                }
            }
            AlarmMode.VIBRATE -> runCatching {
                startVibration(false)
                OutputStartResult(true, AlarmEventType.VIBRATION_STARTED, "vibration=on")
            }.getOrElse { e ->
                OutputStartResult(false, AlarmEventType.OUTPUT_STARTED, errorCode = "vibration_failed", errorDetail = e.safeMessage())
            }
            AlarmMode.SILENT -> OutputStartResult(true, AlarmEventType.OUTPUT_STARTED, "legacy_silent_lifecycle")
            AlarmMode.NONE -> OutputStartResult(true, AlarmEventType.OUTPUT_STARTED, "none_policy_unexpected_delivery_suppressed")
        }
    }

    override fun stop() {
        rampHandler.removeCallbacks(rampStep)
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        try { vibrator?.cancel() } catch (_: Exception) {}
        vibrator = null
    }

    /** Starts vibration independently from audio; a bad song asset can never cancel haptics. */
    private fun startAudio(profile:AlarmPresentationProfile): String {
        val primaryId = context.resources.getIdentifier(profile.sound.resourceName, "raw", context.packageName)
        if (primaryId != 0) {
            runCatching { startAudioResource(primaryId,profile); return "${profile.sound.id}; bundled; ramp_ms=${profile.rampDurationMs}" }
        }
        startAudioResource(R.raw.alarm_tone,profile)
        return "alarm_tone_fallback; selected=${profile.sound.id}; ramp_ms=${profile.rampDurationMs}"
    }

    private fun startAudioResource(resourceId: Int,profile:AlarmPresentationProfile) {
        val afd = context.resources.openRawResourceFd(resourceId)
        val mediaPlayer = MediaPlayer()
        try {
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            )
            mediaPlayer.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            mediaPlayer.isLooping = true
            mediaPlayer.prepare()
            runCatching { mediaPlayer.playbackParams=mediaPlayer.playbackParams.setSpeed(profile.sound.playbackSpeed) }
            initialGain=profile.initialGain;rampDurationMs=profile.rampDurationMs
            mediaPlayer.setVolume(initialGain, initialGain) // Per-player gain only: never changes system volume.
            mediaPlayer.start()
            player = mediaPlayer
            rampStartedAtElapsedMs = SystemClock.elapsedRealtime()
            rampHandler.removeCallbacks(rampStep)
            rampHandler.post(rampStep)
        } catch (error: Throwable) {
            runCatching { mediaPlayer.release() }
            throw error
        } finally { afd.close() }
    }

    private fun startVibration(gentle:Boolean) {
        val vib = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        val effect = if(gentle&&Build.VERSION.SDK_INT>=26){
            VibrationEffect.createWaveform(longArrayOf(0,250,900,350,700,500,500),intArrayOf(0,55,0,90,0,140,0),0)
        }else VibrationEffect.createWaveform(longArrayOf(0,700,220,700,450),0)
        vib.vibrate(effect)
        vibrator = vib
    }

    private fun Throwable.safeMessage(): String = javaClass.simpleName + (message?.take(200)?.let { ": $it" } ?: "")

    companion object {
        private const val RAMP_STEP_MS = 250L
    }
}
