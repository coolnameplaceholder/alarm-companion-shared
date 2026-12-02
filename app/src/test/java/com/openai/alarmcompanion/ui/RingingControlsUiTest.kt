package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.platform.ActiveAlarmControls
import com.openai.alarmcompanion.platform.AlarmIntentFactory
import com.openai.alarmcompanion.platform.AlarmService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.reflect.Proxy
import java.time.LocalDate

/** Disposable, silent native-render fixtures. Service intents are captured, never executed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RingingControlsUiTest {
    private val record = AlarmRecord("ringing-ui-fixture", 1, 1_800_000_000_000, "UTC", "Prepare the next small step",
        AlarmMode.SILENT, AlarmState.OUTPUT_STARTED, 1, 2, null, null, null, null, 2, 2)
    private var active = listOf(record)
    private var events = emptyList<AlarmEvent>()
    private val storeField = ServiceLocator::class.java.getDeclaredField("storeInstance").apply { isAccessible = true }
    private var previousStore: Any? = null

    @Before fun isolatedStore() {
        previousStore = storeField.get(ServiceLocator)
        val fake = Proxy.newProxyInstance(AlarmStore::class.java.classLoader, arrayOf(AlarmStore::class.java)) { _, method, _ ->
            when (method.name) {
                "listActiveOutputCandidates", "listAlarms", "listRecoverableAlarms" -> active
                "listEvents" -> events
                "getAlarm" -> active.firstOrNull()
                "toString" -> "Silent ringing UI fixture store"
                else -> when {
                    List::class.java.isAssignableFrom(method.returnType) -> emptyList<Any>()
                    method.returnType == java.lang.Boolean.TYPE -> false
                    method.returnType == java.lang.Long.TYPE -> 0L
                    method.returnType == java.lang.Integer.TYPE -> 0
                    else -> null
                }
            }
        } as AlarmStore
        storeField.set(ServiceLocator, fake)
        ActiveAlarmControls.publish(RuntimeEnvironment.getApplication(), emptyList())
    }

    @After fun restore() {
        ActiveAlarmControls.publish(RuntimeEnvironment.getApplication(), emptyList())
        storeField.set(ServiceLocator, previousStore)
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun button(root: View, label: String) = views(root).filterIsInstance<Button>().single { it.text.toString() == label }
    private fun root(activity: Activity): View = activity.window.decorView
    private fun capture(view: View, width: Int, height: Int, name: String) {
        views(view).forEach { it.jumpDrawablesToCurrentState() }
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val output = File("build/reports/ringing-controls/$name.png")
        output.parentFile!!.mkdirs()
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        assertTrue(output.isFile && output.length() > 0)
    }
    private fun assertOnscreen(view: View) {
        val visible = Rect()
        assertTrue("${(view as? TextView)?.text} is hidden or outside viewport", view.getGlobalVisibleRect(visible))
        assertEquals("Control is partially clipped", view.height, visible.height())
        assertTrue(view.isEnabled)
    }

    @Test fun firstFireAssistanceAndDismissAreVisibleAtNarrowAndLargerFont() {
        for ((font, name) in listOf(1f to "first-fire-narrow", 1.4f to "first-fire-large-font")) {
            RuntimeEnvironment.setFontScale(font)
            val intent = AlarmIntentFactory.showIntent(RuntimeEnvironment.getApplication(), record.alarmId, record.revision)
            val controller = Robolectric.buildActivity(AlarmActivity::class.java, intent).create().start().resume().visible()
            try {
                val activity = controller.get()
                // Freeze only this visual fixture; never advance the repeating clock or run services.
                AlarmActivity::class.java.getDeclaredField("clock").apply { isAccessible = true }.get(activity).let { (it as TextView).text = "10:00:00 AM" }
                val root = root(activity)
                capture(root, 360, 800, name)
                assertOnscreen(button(root, "Ask ChatGPT"))
                assertOnscreen(button(root, "Dismiss"))
                // Android 14 uses nonlinear font scaling: scaledDensity division is not inverse sp.
                assertEquals(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    ChatGptAssistance.buttonStyle(0).textSizeSp,activity.resources.displayMetrics),
                    button(root, "Ask ChatGPT").textSize,.01f)
                assertNull(shadowOf(activity).nextStartedService)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun durableDeferralsIncreaseAssistanceProminenceWithoutUnboundedGrowth() {
        events = (1L..4L).map { AlarmEvent(it, record.alarmId, 1, AlarmEventType.SNOOZED, it * 1000, null) }
        val controller = Robolectric.buildActivity(AlarmActivity::class.java,
            AlarmIntentFactory.showIntent(RuntimeEnvironment.getApplication(), record.alarmId, record.revision)).create().start().resume().visible()
        try {
            val root = root(controller.get())
            capture(root, 360, 800, "repeated-deferral-narrow")
            val assistance = button(root, "Ask ChatGPT")
            assertOnscreen(assistance)
            assertOnscreen(button(root, "Dismiss"))
            assertTrue(assistance.textSize > android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                ChatGptAssistance.buttonStyle(0).textSizeSp,controller.get().resources.displayMetrics))
            assertEquals(ChatGptAssistance.buttonStyle(3), ChatGptAssistance.buttonStyle(Int.MAX_VALUE))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun mainPanelSurvivesFutureDateAndHiddenReminderFiltersAndStopsDirectly() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
        try {
            val activity = controller.get()
            MainActivity::class.java.getDeclaredField("selectedDate").apply { isAccessible = true }.set(activity, LocalDate.now().plusDays(30))
            MainActivity::class.java.getDeclaredField("filters").apply { isAccessible = true }.set(activity, VisibilityFilters(events = false, reminders = false))
            MainActivity::class.java.getDeclaredMethod("render", ControlCenterSnapshot::class.java).apply { isAccessible = true }
                .invoke(activity, ControlCenterSnapshot(emptyList(), true, true, false))
            val root = root(activity)
            capture(root, 360, 800, "main-future-filtered-narrow")
            val panel = views(root).filterIsInstance<RingingAlarmPanel>().single()
            assertEquals(View.VISIBLE, panel.visibility)
            assertTrue(views(panel).filterIsInstance<TextView>().any { it.text.toString().contains(record.label) })
            assertOnscreen(button(panel, "Stop ringing"))
            button(panel, "Stop ringing").performClick()
            val service = shadowOf(activity).nextStartedService
            assertEquals(AlarmService.ACTION_STOP_ALL, service.action)
            assertEquals(AlarmService::class.java.name, service.component!!.className)
            assertNull("Stop ringing must not require opening a dialog or another activity", shadowOf(activity).nextStartedActivity)
            capture(root, 840, 800, "main-future-filtered-wide")
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun panelHidesWhenThereIsNoActiveOutputAndOpenControlsTargetsExactSession() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val panel = RingingAlarmPanel(activity)
            activity.setContentView(panel)
            panel.refresh()
            button(panel, "Open controls · ${record.label}").performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(record.alarmId, intent.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID))
            assertEquals(record.revision, intent.getLongExtra(AlarmIntentFactory.EXTRA_REVISION, -1))
            active = emptyList()
            panel.refresh()
            assertEquals(View.GONE, panel.visibility)
            assertTrue(views(panel).filterIsInstance<Button>().isEmpty())
            assertNull(shadowOf(activity).nextStartedService)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun itemDetailsKeepAssistanceAfterFirstFireAcrossSnoozeAndNewRevision() {
        val controller=Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity=controller.get()
            val item=ControlCenterItem(record.alarmId,record.label,record.fireAtEpochMs+3_600_000,
                record.fireAtEpochMs+3_600_000,ControlItemSource.ALARM_COMPANION,
                alarmId=record.alarmId,revision=2,mode=AlarmMode.VIBRATE)
            val show=MainActivity::class.java.getDeclaredMethod("showItem",ControlCenterItem::class.java).apply{isAccessible=true}
            fun dialog()=org.robolectric.shadows.ShadowDialog.getLatestDialog()
            show.invoke(activity,item)
            assertFalse(views(dialog().window!!.decorView).filterIsInstance<Button>().any{it.text=="Ask ChatGPT"})
            dialog().dismiss()
            events=listOf(AlarmEvent(1,record.alarmId,1,AlarmEventType.FIRED,1,null),
                AlarmEvent(2,record.alarmId,1,AlarmEventType.SNOOZED,2,null))
            show.invoke(activity,item)
            assertNotNull(button(dialog().window!!.decorView,"Ask ChatGPT"))
            dialog().dismiss()
        } finally { controller.destroy() }
    }
}
