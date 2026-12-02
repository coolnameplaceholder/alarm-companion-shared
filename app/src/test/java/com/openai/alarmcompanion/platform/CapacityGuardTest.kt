package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=Application::class)
class CapacityGuardTest {
    private val c:Context get()=RuntimeEnvironment.getApplication()
    private val nm get()=c.getSystemService(NotificationManager::class.java)
    private val originalTimeZone = TimeZone.getDefault()
    private val t=Instant.parse("2026-12-03T17:00:00Z").toEpochMilli()
    private fun feed(level:String,percent:Int,eta:Int,now:Long=t,sampled:Long=t) =
        CapacityGuard.observe(c,"$level,2026-12-03,reads,$percent,$eta,$sampled",now)
    @After fun restoreTimeZone() { TimeZone.setDefault(originalTimeZone) }
    @Before fun setup(){
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        c.createDeviceProtectedStorageContext().getSharedPreferences("capacity_watch_v1",0).edit().clear().commit()
        ShadowAlarmManager.setCanScheduleExactAlarms(true);nm.cancelAll()
    }
    private fun local(time: String) = LocalDateTime.parse(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test fun midnightThrough0859SuppressesEverySeverityIncludingConfirmedLockout() {
        for (time in listOf("2026-12-03T00:00:00", "2026-12-03T04:15:00", "2026-12-03T08:59:59.999")) {
            val at = local(time)
            feed("warning", 15, 140, at, at)
            feed("low", 30, 0, at, at)
            feed("high", 50, 0, at, at)
            CapacityGuard.observe(c, "blocked", at)
        }
        assertTrue(nm.activeNotifications.isEmpty())
        val open = local("2026-12-03T09:00:00")
        feed("critical", 30, 55, open, open - 1)
        feed("ok", 3, 0, open, open)
        assertTrue(nm.activeNotifications.isEmpty())
        feed("warning", 15, 140, open, open)
        assertEquals(CapacityGuard.WARNING, nm.activeNotifications.single().notification.channelId)
        nm.cancelAll()
        CapacityGuard.observe(c, "blocked", open + 1)
        assertEquals(CapacityGuard.CRITICAL, nm.activeNotifications.single().notification.channelId)
    }

    @Test fun deliveryUsesCurrentPhoneTimezoneIncludingDSTAndExpiresAtLocalMidnight() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        // 08:59 Pacific is already daytime in New York. A stale timezone would alert.
        for (date in listOf("2026-03-08", "2026-11-01")) {
            CapacityGuard.observe(c, "blocked", local(date + "T08:59:59"))
            assertTrue(nm.activeNotifications.isEmpty())
        }
        CapacityGuard.observe(c, "blocked", local("2026-11-01T23:59:58"))
        assertEquals(2_000L, nm.activeNotifications.single().notification.timeoutAfter)
        nm.cancelAll()
        CapacityGuard.observe(c, "blocked", local("2026-11-02T00:00:00"))
        assertTrue(nm.activeNotifications.isEmpty())
    }
    @Test fun noConnectionAndStaleReadingsStayQuietAcrossRestartAndRollover() {
        for (at in listOf(t, t + 6 * 3_600_000L, t + 2 * 86_400_000L)) {
            CapacityGuard.retireConnectivityTimer(c)
            CapacityGuard.observe(c, "stale", at)
            CapacityGuard.observe(c, "rollover", at)
        }
        assertTrue(nm.activeNotifications.isEmpty())
        assertNull(shadowOf(c.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
    }
    @Test fun warningsVibrateAndTheCriticalEscalationHasAlarmAudio(){
        feed("warning",15,140)
        val warning=nm.activeNotifications.single()
        assertEquals(CapacityGuard.WARNING,warning.notification.channelId)
        assertNull(nm.getNotificationChannel(CapacityGuard.WARNING).sound)
        assertTrue(nm.getNotificationChannel(CapacityGuard.WARNING).shouldVibrate())
        nm.cancel(warning.id)
        feed("warning",16,130);assertTrue(nm.activeNotifications.isEmpty())
        feed("low",30,0)
        assertEquals(CapacityGuard.LOW,nm.activeNotifications.single().notification.channelId)
        val low=nm.getNotificationChannel(CapacityGuard.LOW)
        assertEquals("android.resource://${c.packageName}/raw/capacity_low_chime",low.sound.toString())
        assertEquals(android.media.AudioAttributes.USAGE_ALARM,low.audioAttributes.usage)
        assertTrue(c.resources.openRawResource(com.openai.alarmcompanion.R.raw.capacity_low_chime).use { it.read() >= 0 })
        nm.cancelAll()
        feed("low",49,0);assertTrue(nm.activeNotifications.isEmpty())
        feed("high",50,0)
        assertEquals(CapacityGuard.CRITICAL,nm.activeNotifications.single().notification.channelId)
        val ch=nm.getNotificationChannel(CapacityGuard.CRITICAL)
        assertNotNull(ch.sound);assertEquals(android.media.AudioAttributes.USAGE_ALARM,ch.audioAttributes.usage)
        nm.cancelAll();CapacityGuard.observe(c,"blocked",t);assertTrue(nm.activeNotifications.isEmpty())
    }
    @Test fun upgradeAfterTodays30PercentAlarmAllowsOnlyTheNewHighAlert() {
        val settings=c.createDeviceProtectedStorageContext().getSharedPreferences("capacity_watch_v1",0)
        settings.edit().putString("alert_day","2026-12-03").putInt("rank",2).commit()
        feed("critical",31,500);feed("low",31,500)
        assertTrue(nm.activeNotifications.isEmpty())
        feed("high",50,500)
        assertEquals(CapacityGuard.CRITICAL,nm.activeNotifications.single().notification.channelId)
        nm.cancelAll()
        CapacityGuard.observe(c,"high,2026-12-03,writes,61,-,$t",t)
        assertTrue(nm.activeNotifications.isEmpty())
    }

    @Test fun anOldProjectionCannotSoundDuringAnOutageAndAFreshCriticalReadingStillCan() {
        feed("warning", 18, 75)
        nm.cancelAll()
        assertNull(shadowOf(c.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        CapacityGuard.observe(c, "stale", t + 90 * 60_000L)
        feed("critical", 35, 10, now = t + 90 * 60_000L, sampled = t)
        assertTrue(nm.activeNotifications.isEmpty())
        feed("critical", 35, 10, now = t + 90 * 60_000L, sampled = t + 90 * 60_000L)
        assertEquals(CapacityGuard.CRITICAL, nm.activeNotifications.single().notification.channelId)
    }
    @Test fun upgradeCancelsOnlyTheObsoleteTimerAndConnectivityNotice() {
        val id = 0x514100
        val settings = c.createDeviceProtectedStorageContext().getSharedPreferences("capacity_watch_v1", 0)
        settings.edit().putBoolean("enabled", true).putLong("deadline", t).putBoolean("projected", true).commit()
        val alarms = c.getSystemService(AlarmManager::class.java)
        val intent = Intent().setClassName(c, "com.openai.alarmcompanion.platform.CapacityGuardReceiver")
        val timer = PendingIntent.getBroadcast(c, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, timer)
        feed("critical", 30, 50)
        nm.notify(id, Notification.Builder(c, CapacityGuard.WARNING).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Alarm sync check overdue").build())
        CapacityGuard.retireConnectivityTimer(c)
        CapacityGuard.retireConnectivityTimer(c)
        assertNull(shadowOf(alarms).nextScheduledAlarm)
        assertFalse(settings.contains("deadline"))
        assertEquals(CapacityGuard.CRITICAL, nm.activeNotifications.single().notification.channelId)
        nm.cancelAll()
        feed("critical", 33, 40)
        assertTrue(nm.activeNotifications.isEmpty())
    }
    @Test fun acknowledgedIncidentCannotMuteNextDayOrReplayOldMetrics(){
        CapacityGuard.observe(c,"blocked-known",t);CapacityGuard.observe(c,"blocked",t)
        assertTrue(nm.activeNotifications.isEmpty())
        feed("critical",98,10,t+86400000,t);assertTrue(nm.activeNotifications.isEmpty())
        CapacityGuard.observe(c,"blocked",t+86400000);assertEquals(CapacityGuard.CRITICAL,nm.activeNotifications.single().notification.channelId)
    }
}
