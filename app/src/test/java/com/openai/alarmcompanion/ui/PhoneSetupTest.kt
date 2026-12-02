package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.openai.alarmcompanion.core.ReadinessSnapshot
import com.openai.alarmcompanion.reconcile.DeviceProtectedBridgeConfigProvider
import com.openai.alarmcompanion.reconcile.DeviceProtectedPushTokenStore
import com.openai.alarmcompanion.reconcile.PairingEndpoint
import com.openai.alarmcompanion.reconcile.ReconcileSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneSetupTest {
    @Test
    fun firstLauncherVisitStartsSetupWithoutStartingControlCenter() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN)).create()
        val launcher = controller.get()
        assertTrue(launcher.isFinishing)
        val launched = shadowOf(launcher).nextStartedActivity
        assertEquals(PhoneSetupActivity::class.java.name, launched.component?.className)
        assertTrue(PhoneSetupProgress(launcher).shouldOpenOnLaunch { true })
        controller.destroy()
    }

    @Test
    fun pairedUpgradeBypassesFirstRunAndExplicitDeferralPersists() {
        val context = RuntimeEnvironment.getApplication()
        val initial = PhoneSetupProgress(context)
        assertFalse(initial.shouldOpenOnLaunch { true })
        assertTrue(initial.shouldOpenOnLaunch { false })
        initial.begin()
        val resumed = PhoneSetupProgress(context)
        assertTrue(resumed.shouldOpenOnLaunch { true })
        resumed.close()
        assertFalse(PhoneSetupProgress(context).shouldOpenOnLaunch { false })
    }

    @Test
    fun oneUseCodeFieldNeverRestoresAndEndpointIsTheConfiguredOrigin() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(PhoneSetupActivity::class.java, PhoneSetupActivity.launchIntent(context)).setup()
        val activity = controller.get()
        awaitUi { labels(activity.window.decorView).any { it == "Pair this phone" } }
        assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val endpoint = PairingEndpoint.configured()
        if (endpoint == null) {
            assertTrue(labels(activity.window.decorView).any { it.startsWith("This build has no valid HTTPS bridge.") })
            assertFalse(views(activity.window.decorView).any { it is EditText })
        } else {
            assertTrue(labels(activity.window.decorView).contains(endpoint.toString()))
            assertTrue((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
            val input = views(activity.window.decorView).filterIsInstance<EditText>().single()
            assertFalse(input.isSaveEnabled)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, input.importantForAutofill)
            input.setText("a".repeat(36))
            val saved = Bundle()
            controller.saveInstanceState(saved)
            controller.pause().stop().destroy()
            val recreated = Robolectric.buildActivity(PhoneSetupActivity::class.java, PhoneSetupActivity.launchIntent(context)).setup(saved)
            awaitUi { views(recreated.get().window.decorView).any { it is EditText } }
            assertTrue(views(recreated.get().window.decorView).filterIsInstance<EditText>().single().text.isEmpty())
            recreated.pause().stop().destroy()
            return
        }
        controller.pause().stop().destroy()
    }

    @Test
    fun missingPermissionsAndChannelStopAlarmSetup() {
        assertEquals(PhoneSetupStep.PAIR, checks(paired = false).resumeStep(skippedCalendar = true))
        assertEquals(PhoneSetupStep.ALARMS, checks(exact = false).resumeStep(skippedCalendar = true))
        assertEquals(PhoneSetupStep.ALARMS, checks(notifications = false).resumeStep(skippedCalendar = true))
        assertEquals(PhoneSetupStep.ALARMS, checks(fullScreen = false).resumeStep(skippedCalendar = true))
        assertEquals(PhoneSetupStep.ALARMS, checks(channel = false).resumeStep(skippedCalendar = true))
        val controller = Robolectric.buildActivity(PhoneSetupActivity::class.java).setup(
            Bundle().apply { putString("setup_step", PhoneSetupStep.ALARMS.name) }
        )
        val activity = controller.get()
        awaitUi { labels(activity.window.decorView).any { it == "Alarm notifications · action needed" } }
        assertFalse(views(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString() == "Next" }.isEnabled)
        controller.pause().stop().destroy()
    }

    @Test
    fun calendarSkipAndOptionalFeaturesNeverBlockNativeAlarmSetup() {
        val context = RuntimeEnvironment.getApplication()
        val base = checks()
        assertTrue(base.alarmPermissionsReady)
        val progress = PhoneSetupProgress(context)
        assertEquals(PhoneSetupStep.CALENDAR, base.resumeStep(progress.skippedCalendar))
        progress.skipCalendar()
        assertEquals(PhoneSetupStep.OPTIONAL, base.resumeStep(PhoneSetupProgress(context).skippedCalendar))
        assertEquals(
            PhoneSetupStep.OPTIONAL,
            base.copy(calendar = CalendarSetupStatus.AVAILABLE).resumeStep(skippedCalendar = false)
        )
    }

    @Test
    fun invalidOrCredentialBearingBridgeUrlsFailClosed() {
        assertEquals("https://instance.example", PairingEndpoint.configured("https://instance.example/").toString())
        assertEquals("https://instance.example", PairingEndpoint.configured("https://instance.example:443/").toString())
        for (invalid in listOf(
            "", "http://instance.example", "https://secret@instance.example",
            "https://instance.example/pair", "https://instance.example?key=secret",
            "https://instance.example#secret", "https:///missing-host", "https://instance.example:65536"
        )) assertNull(PairingEndpoint.configured(invalid))
    }

    @Test
    fun savedCredentialLoadsOnlyForThePinnedInstanceAndSurvivesAMismatch() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.createDeviceProtectedStorageContext().getSharedPreferences(
            DeviceProtectedBridgeConfigProvider.PREFS_NAME, Context.MODE_PRIVATE
        )
        var keystoreReads = 0
        val provider = DeviceProtectedBridgeConfigProvider(context) {
            keystoreReads++
            SecretKeySpec(ByteArray(32) { 42 }, "AES")
        }
        val secret = ByteArray(32) { 7 }
        val wrongOrigin = "https://unrelated-bridge.example.invalid"
        assertThrows(IllegalArgumentException::class.java) { provider.save(wrongOrigin, "device-key", secret) }
        assertEquals(0, keystoreReads)
        val configured = PairingEndpoint.configured()?.toString()
        if (configured == null) {
            assertNull(provider.load())
            return
        }
        provider.save(configured, "device-key", secret)
        assertArrayEquals(secret, provider.load()!!.secret)
        assertEquals(2, keystoreReads)
        preferences.edit().putString(DeviceProtectedBridgeConfigProvider.KEY_BASE_URL, wrongOrigin).commit()
        assertNull(provider.load())
        assertEquals(2, keystoreReads)
        preferences.edit().putString(DeviceProtectedBridgeConfigProvider.KEY_BASE_URL, configured).commit()
        assertArrayEquals(secret, provider.load()!!.secret)
    }

    @Test
    fun savedPairingAndPartialNetworkResultsCannotConfirmPhoneSetup() {
        val summary = ReconcileSummary(0, 0, 0, 0, 0, 0)
        assertEquals(PhoneVerification.CONNECTION_UNCONFIRMED, PhoneVerification.from(null))
        assertEquals(PhoneVerification.CONNECTION_UNCONFIRMED, PhoneVerification.from(summary.copy(fetchError = "failed")))
        assertEquals(PhoneVerification.HEALTH_UNCONFIRMED, PhoneVerification.from(summary.copy(healthUploadError = "failed")))
        assertEquals(PhoneVerification.CONFIRMED, PhoneVerification.from(summary))
    }

    @Test
    fun previousPairingAndRotatedTokenDoNotInheritPushRegistration() {
        val store = DeviceProtectedPushTokenStore(RuntimeEnvironment.getApplication())
        store.save("test-token")
        store.markRegistered("test-token", "first-pairing")
        assertTrue(store.load()!!.isRegisteredFor("first-pairing"))
        assertFalse(store.load()!!.isRegisteredFor("replacement-pairing"))
        store.save("new-token")
        store.markRegistered("test-token", "replacement-pairing")
        assertFalse(store.load()!!.isRegisteredFor("replacement-pairing"))
        store.markRegistered("new-token", "replacement-pairing")
        assertTrue(store.load()!!.isRegisteredFor("replacement-pairing"))
    }

    private fun checks(
        paired: Boolean = true,
        exact: Boolean = true,
        notifications: Boolean = true,
        fullScreen: Boolean = true,
        channel: Boolean = true
    ) = PhoneSetupChecks(
        paired = paired,
        alarms = ReadinessSnapshot(exact, notifications, fullScreen, false, false, false),
        alarmChannelEnabled = channel,
        calendar = CalendarSetupStatus.PERMISSION_NEEDED,
        mediaAccess = false,
        locationAccess = false,
        pushRegistered = false
    )

    private fun labels(root: View) = views(root).filterIsInstance<TextView>().map { it.text.toString() }

    private fun views(root: View): List<View> = listOf(root) +
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()

    private fun awaitUi(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            main.idle()
            if (!condition()) Thread.sleep(10)
        }
        assertTrue("Expected setup controls after reading phone settings", condition())
    }
}
