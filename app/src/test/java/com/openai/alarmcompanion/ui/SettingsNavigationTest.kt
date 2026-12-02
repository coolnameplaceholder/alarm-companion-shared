package com.openai.alarmcompanion.ui

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class SettingsNavigationTest {
    private fun all(view:View):List<View> = listOf(view)+if(view is ViewGroup)(0 until view.childCount).flatMap{all(view.getChildAt(it))}else emptyList()
    @Test fun searchResultOpensSettingWithoutPlayingSound(){
        val controller=Robolectric.buildActivity(SettingsActivity::class.java).create()
        val activity=controller.get()
        SettingsActivity::class.java.getDeclaredMethod("showSettingsSearch",String::class.java).apply{isAccessible=true}.invoke(activity,"low")
        val search=ShadowDialog.getLatestDialog()
        val result=all(search.window!!.decorView).filterIsInstance<Button>().single{it.text.toString()=="Low sound"}
        result.performClick()
        assertFalse(search.isShowing)
        val selector=ShadowDialog.getLatestDialog()
        assertTrue(selector.isShowing)
        assertTrue(all(selector.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Low sound"})
        selector.dismiss();controller.destroy()
    }
    @Test fun unmatchedSearchOffersHistoryWithoutInventingSettings(){
        val controller=Robolectric.buildActivity(SettingsActivity::class.java).create()
        SettingsActivity::class.java.getDeclaredMethod("showSettingsSearch",String::class.java).apply{isAccessible=true}.invoke(controller.get(),"no-such-setting")
        val dialog=ShadowDialog.getLatestDialog()
        assertTrue(all(dialog.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString().startsWith("No matching settings")})
        all(dialog.window!!.decorView).filterIsInstance<Button>().single{it.text.toString()=="Search change history"}.performClick()
        assertFalse(dialog.isShowing)
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        ShadowDialog.getLatestDialog().dismiss();controller.destroy()
    }
    @Test fun historySearchTreatsWildcardCharactersLiterallyAndRetainsChanges(){
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        context.createDeviceProtectedStorageContext().deleteDatabase("settings_history.db")
        val history=SettingsHistoryStore(context)
        history.record("Color", "normal", "100%_\\custom")
        history.record("Sound", "Soft Rise", "Bright Pulse")
        history.record("Sound", "Bright Pulse", "Bright Pulse")
        val reopened=SettingsHistoryStore(context)
        assertEquals(2,reopened.search("").size)
        assertEquals(listOf("Color"),reopened.search("%_\\").map{it.setting})
        assertEquals(listOf("Color"),reopened.search("\\custom").map{it.setting})
        assertEquals(listOf("Sound"),reopened.search("Soft Rise").map{it.setting})
    }
}
