package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.openai.alarmcompanion.BuildConfig
import com.openai.alarmcompanion.platform.NotificationFactory
import com.openai.alarmcompanion.reconcile.DevicePairingClient
import com.openai.alarmcompanion.reconcile.PairingEndpoint
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import com.openai.alarmcompanion.widget.AlarmDashboardWidgetProvider
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

class PhoneSetupActivity : Activity() {
    private val checksExecutor = Executors.newSingleThreadExecutor()
    private val progress by lazy { PhoneSetupProgress(this) }
    private val endpoint by lazy { PairingEndpoint.configured() }
    private val appUri get() = Uri.fromParts("package", packageName, null)
    private val darkMode get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val backgroundColor get() = if (darkMode) 0xff0f172a.toInt() else 0xfff8fafc.toInt()
    private val textColor get() = if (darkMode) 0xfff1f5f9.toInt() else 0xff0f172a.toInt()

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private var checks: PhoneSetupChecks? = null
    private var checkFailed = false
    private var refreshVersion = 0
    private var step: PhoneSetupStep? = null
    private var renderedStep: PhoneSetupStep? = null
    private var replacingPairing = false
    private var pairingFailed = false
    private var verification: PhoneVerification? = null
    private var pending: PendingOperation? = null
    private var checkInProgress = false

    private class PendingOperation(val result: CompletableFuture<PhoneVerification?>, val pairing: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        step = PhoneSetupStep.entries.firstOrNull { it.name == savedInstanceState?.getString(STATE_STEP) }
            ?: if (intent.getBooleanExtra(EXTRA_SHOW_PAIRING, false)) PhoneSetupStep.PAIR else null
        replacingPairing = savedInstanceState?.getBoolean(STATE_REPLACE_PAIRING) == true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkMode
            isAppearanceLightNavigationBars = !darkMode
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(backgroundColor)
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val padding = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
                )
                view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
                insets
            }
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = dp(maxOf(24, (resources.configuration.screenWidthDp - 600) / 2))
            setPadding(side, dp(24), side, dp(24))
            isFocusableInTouchMode = true
        }
        scroll.addView(content)
        setContentView(scroll)
        (lastNonConfigurationInstance as? PendingOperation)?.let(::watch)
        render()
    }

    override fun onResume() {
        super.onResume()
        refreshChecks()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        step?.let { outState.putString(STATE_STEP, it.name) }
        outState.putBoolean(STATE_REPLACE_PAIRING, replacingPairing)
        super.onSaveInstanceState(outState)
    }

    override fun onRetainNonConfigurationInstance(): Any? = pending

    override fun onDestroy() {
        checksExecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Used for step navigation on Android versions with the legacy back callback.")
    override fun onBackPressed() {
        if (pending != null) return
        val previous = step?.ordinal?.minus(1)
        if (previous != null && previous >= 0) show(PhoneSetupStep.entries[previous])
        else super.onBackPressed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) refreshChecks()
    }

    private fun refreshChecks() {
        if (isFinishing || isDestroyed) return
        val version = ++refreshVersion
        checkInProgress = true
        val appContext = applicationContext
        checksExecutor.execute {
            val result = runCatching { PhoneSetupChecks.read(appContext) }
            runOnUiThread {
                if (isFinishing || isDestroyed || version != refreshVersion) return@runOnUiThread
                checkInProgress = false
                checks = result.getOrNull()
                checkFailed = result.isFailure
                if (step == null) step = checks?.resumeStep(progress.skippedCalendar)
                render()
            }
        }
    }

    private fun show(target: PhoneSetupStep) {
        step = target
        render()
    }

    private fun render() {
        val current = step
        val previousScroll = if (renderedStep == current) scroll.scrollY else 0
        renderedStep = current
        if (current == PhoneSetupStep.PAIR) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        content.removeAllViews()
        addText(BuildConfig.INSTANCE_LABEL.ifBlank { "Alarm Companion" }, 16f)
        if (current == null || checks == null) {
            addText("Phone setup", 30f, heading = true)
            addText(if (checkFailed) "Android settings could not be checked." else "Checking this phone…")
            if (checkFailed) addButton("Check again", action = ::refreshChecks)
        } else {
            val snapshot = checkNotNull(checks)
            addText("Step ${current.ordinal + 1} of ${PhoneSetupStep.entries.size}")
            addText(current.title, 30f, heading = true)
            when (current) {
                PhoneSetupStep.PAIR -> pairingScreen(snapshot)
                PhoneSetupStep.ALARMS -> alarmsScreen(snapshot)
                PhoneSetupStep.CALENDAR -> calendarScreen(snapshot.calendar)
                PhoneSetupStep.OPTIONAL -> optionalScreen(snapshot)
            }
            if (current.ordinal > 0) {
                addButton("Back", enabled = pending == null) { show(PhoneSetupStep.entries[current.ordinal - 1]) }
            }
        }
        addButton("Continue later", enabled = pending == null, action = ::closeSetup)
        scroll.post { scroll.scrollTo(0, previousScroll) }
    }

    private fun pairingScreen(snapshot: PhoneSetupChecks) {
        if (endpoint == null) {
            addText("This build has no valid HTTPS bridge. Ask for an Alarm Companion build configured for your account.")
            return
        }
        addText(endpoint.toString())
        if (pending?.pairing == true) {
            addText("Pairing this phone…")
            return
        }
        if (snapshot.paired && !replacingPairing) {
            addText("Pairing is saved on this phone. Setup checks the connection with the bridge before you finish.")
            addButton("Next", primary = true) { show(PhoneSetupStep.ALARMS) }
            addButton("Use a new pairing code") { replacingPairing = true; render() }
            return
        }
        addText("Enter a one-use code issued for this bridge. Codes expire after five minutes.")
        if (pairingFailed) addText("Pairing failed. Check your connection and request a fresh pairing code.")
        val input = EditText(this).apply {
            hint = "One-use pairing code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            setTextColor(this@PhoneSetupActivity.textColor)
            setHintTextColor(this@PhoneSetupActivity.textColor)
        }
        content.addView(input)
        addButton("Pair this phone", primary = true) { pair(input) }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else { pair(input); true }
        }
        if (snapshot.paired) addButton("Keep this pairing") { replacingPairing = false; render() }
    }

    private fun alarmsScreen(snapshot: PhoneSetupChecks) {
        val readiness = snapshot.alarms
        addText("Review these Android settings for scheduled alarms and lock-screen controls.")
        addStatus("Exact alarms", readiness.exactAlarmCapable)
        if (!readiness.exactAlarmCapable) {
            addButton("Open exact alarm settings") { openSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, appUri)) }
        }
        addStatus("Alarm notifications", readiness.notificationsEnabled && snapshot.alarmChannelEnabled)
        if (!readiness.notificationsEnabled) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                addButton("Allow notifications") { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_PERMISSIONS) }
            }
            addButton("Open notification settings") {
                openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        } else if (!snapshot.alarmChannelEnabled) {
            addButton("Open alarm notification category") {
                openSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, NotificationFactory.CHANNEL_ID))
            }
        }
        addStatus("Full-screen alarms", readiness.fullScreenIntentAllowed)
        if (!readiness.fullScreenIntentAllowed) {
            addButton("Open full-screen alarm settings") { openSettings(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, appUri)) }
        }
        addText("Battery settings", 18f, heading = true)
        if (readiness.ignoringBatteryOptimizations) {
            addText("Battery optimization is off for Alarm Companion.")
        } else {
            addText("For reliable background sync, set Alarm Companion to Unrestricted under Battery. On Samsung, also check Sleeping apps and Deep sleeping apps.")
            addButton("Open app settings") { openSettings(appSettings()) }
        }
        addButton("Next", primary = true, enabled = snapshot.alarmPermissionsReady) { show(PhoneSetupStep.CALENDAR) }
    }

    private fun calendarScreen(status: CalendarSetupStatus) {
        val email = GoogleAccountPolicy.AUTHORIZED_EMAIL
        when (status) {
            CalendarSetupStatus.ACCOUNT_NOT_CONFIGURED -> addText("This build has no Google Calendar account configured.")
            CalendarSetupStatus.PERMISSION_NEEDED -> {
                addText("Allow Calendar access if you want to link or edit Google Calendar events for $email.")
                addButton("Allow Calendar access") {
                    requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR), REQUEST_PERMISSIONS)
                }
                addButton("Open app permissions") { openSettings(appSettings()) }
            }
            CalendarSetupStatus.NO_WRITABLE_CALENDAR -> {
                addText("Android has no visible, writable calendar for $email. Add that account and enable Calendar sync.")
                addButton("Open account sync settings") { openSettings(Intent(Settings.ACTION_SYNC_SETTINGS)) }
                addButton("Check Calendar again", action = ::refreshChecks)
            }
            CalendarSetupStatus.CHECK_FAILED -> {
                addText("Android could not check the calendar for $email.")
                addButton("Check Calendar again", action = ::refreshChecks)
            }
            CalendarSetupStatus.AVAILABLE -> addText("Android found a writable calendar for $email.")
        }
        if (status == CalendarSetupStatus.AVAILABLE) {
            addButton("Next", primary = true) { show(PhoneSetupStep.OPTIONAL) }
        } else {
            addButton("Continue without Google Calendar", primary = true) {
                progress.skipCalendar()
                show(PhoneSetupStep.OPTIONAL)
            }
        }
    }

    private fun optionalScreen(snapshot: PhoneSetupChecks) {
        if (!snapshot.paired || !snapshot.alarmPermissionsReady) {
            addText("Review pairing and required alarm permissions before checking this phone.")
            addButton("Review required setup", primary = true) { show(snapshot.resumeStep(progress.skippedCalendar)) }
            return
        }
        when {
            pending != null -> addText("Checking the bridge and submitting phone health…")
            verification == PhoneVerification.CONFIRMED -> {
                addText("Bridge synchronization succeeded and the bridge accepted a phone health report. Required alarm permissions are ready.")
                addButton("Finish setup", primary = true, enabled = !checkInProgress) {
                    if (!checkInProgress && checks?.paired == true && checks?.alarmPermissionsReady == true) closeSetup()
                }
            }
            else -> {
                when (verification) {
                    PhoneVerification.CONNECTION_UNCONFIRMED -> addText("The phone could not verify its connection to the bridge. Check your internet connection and pairing.")
                    PhoneVerification.HEALTH_UNCONFIRMED -> addText("The phone reached the bridge, but the bridge did not confirm its health report.")
                    else -> addText("The phone check verifies your bridge connection and reports this phone’s alarm permissions.")
                }
                addButton(
                    if (verification == null) "Check this phone" else "Retry phone check",
                    primary = true,
                    enabled = !checkInProgress,
                    action = ::verify
                )
            }
        }
        if (snapshot.pushRegistered) addText("Fast push wake is registered.")
        else addText("Fast push wake has not been registered. The app can still sync by opening or periodically in the background.")
        if (pending != null) return
        addText("Control Center widget", 18f, heading = true)
        addButton("Add home-screen widget", action = ::pinWidget)
        addText("Google Sheets", 18f, heading = true)
        addText("The bridge manages this optional mirror. Set it up through your instance’s operator.")
        addText("Ask ChatGPT", 18f, heading = true)
        if (ChatGptAssistance.hasConfiguredConversation(this)) addText("Conversation saved on this phone.")
        addButton("Set up ChatGPT conversation") { ChatGptAssistance.showSetup(this, ::render) }
        addStatus("Media pause access", snapshot.mediaAccess, needed = "optional")
        if (!snapshot.mediaAccess) {
            addButton("Open notification access") { openSettings(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        addStatus("Place detection", snapshot.locationAccess, needed = "optional")
        addButton("Open Places") { startActivity(Intent(this, ContextPlacesActivity::class.java)) }
    }

    private fun pair(input: EditText) {
        if (pending != null || endpoint == null) return
        val code = input.text.toString().trim()
        if (!code.matches(Regex("[0-9a-f]{36}"))) {
            input.error = "Enter the 36-character code exactly as issued."
            return
        }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        input.text.clear()
        pairingFailed = false
        verification = null
        val appContext = applicationContext
        val result = CompletableFuture.supplyAsync<PhoneVerification?>({
            DevicePairingClient(appContext).pair(code)
            null
        }, pairingExecutor)
        watch(PendingOperation(result, pairing = true))
        render()
    }

    private fun verify() {
        if (pending != null || checkInProgress || checks?.paired != true || checks?.alarmPermissionsReady != true) return
        val result = CompletableFuture<PhoneVerification?>()
        watch(PendingOperation(result, pairing = false))
        render()
        ReconciliationRuntime.requestAsync(applicationContext, ReconcileTrigger.MANUAL) {
            result.complete(PhoneVerification.from(it.getOrNull()?.summary))
        }
    }

    private fun watch(operation: PendingOperation) {
        pending = operation
        operation.result.whenComplete { outcome, error ->
            runOnUiThread {
                if (isFinishing || isDestroyed || isChangingConfigurations || pending !== operation) return@runOnUiThread
                pending = null
                if (operation.pairing) {
                    pairingFailed = error != null
                    if (!pairingFailed) replacingPairing = false
                } else {
                    verification = outcome ?: PhoneVerification.CONNECTION_UNCONFIRMED
                }
                refreshChecks()
            }
        }
    }

    private fun closeSetup() {
        progress.close()
        if (intent.getBooleanExtra(EXTRA_LAUNCHER, false)) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    private fun pinWidget() {
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, AlarmDashboardWidgetProvider::class.java)
        if (!manager.isRequestPinAppWidgetSupported || !manager.requestPinAppWidget(provider, null, null)) {
            Toast.makeText(this, "Open Widgets from your home screen and choose Calendar Control Center.", Toast.LENGTH_LONG).show()
        }
    }

    private fun appSettings() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri)

    private fun openSettings(target: Intent) {
        try {
            startActivity(target)
        } catch (_: ActivityNotFoundException) {
            if (target.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS) openSettings(appSettings())
            else Toast.makeText(this, "Open Settings and find Alarm Companion under Apps.", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "Open Settings and find Alarm Companion under Apps.", Toast.LENGTH_LONG).show()
        }
    }

    private fun addStatus(label: String, ready: Boolean, needed: String = "action needed") {
        addText("$label · ${if (ready) "ready" else needed}", 16f, heading = true)
    }

    private fun addText(value: String, size: Float = 16f, heading: Boolean = false) {
        content.addView(TextView(this).apply {
            text = value
            textSize = size
            setTextColor(this@PhoneSetupActivity.textColor)
            setPadding(0, dp(8), 0, dp(6))
            if (heading) {
                setTypeface(typeface, Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
            }
        })
    }

    private fun addButton(label: String, primary: Boolean = false, enabled: Boolean = true, action: () -> Unit) {
        content.addView(Button(this).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            minHeight = dp(ProductDesign.TOUCH_TARGET)
            if (primary && enabled) {
                backgroundTintList = android.content.res.ColorStateList.valueOf(0xff0f766e.toInt())
                setTextColor(Color.WHITE)
            }
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val STATE_STEP = "setup_step"
        private const val STATE_REPLACE_PAIRING = "setup_replace_pairing"
        private const val REQUEST_PERMISSIONS = 120
        private const val EXTRA_LAUNCHER = "launcher_setup"
        private const val EXTRA_SHOW_PAIRING = "show_pairing"
        private val pairingExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "phone-setup-pairing").apply { isDaemon = true }
        }

        internal fun launchIntent(context: Context) =
            Intent(context, PhoneSetupActivity::class.java).putExtra(EXTRA_LAUNCHER, true)

        internal fun pairingIntent(context: Context) =
            Intent(context, PhoneSetupActivity::class.java).putExtra(EXTRA_SHOW_PAIRING, true)
    }
}
