package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatGptAssistanceTest {
    private val normal = "https://chatgpt.com/c/12345678-abcd-1234-abcd-123456789abc"
    @Before fun reset() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("chatgpt_assistance", Context.MODE_PRIVATE).edit().clear().commit()
    }
    @Test fun acceptsOnlyNormalExistingConversationRoutes() {
        assertEquals(normal, ChatGptAssistance.normalizeConversationUrl("  HTTPS://CHATGPT.COM${normal.removePrefix("https://chatgpt.com")}  "))
        val project = "https://chatgpt.com/g/g-p-123456789-project-name/c/12345678-abcd-1234-abcd-123456789abc"
        assertEquals(project, ChatGptAssistance.normalizeConversationUrl(project))
        listOf("http://chatgpt.com/c/id", "https://evil.example/c/id", "https://chatgpt.com.evil.example/c/id",
            "https://user@chatgpt.com/c/id", "https://chatgpt.com:443/c/id", "https://chatgpt.com/share/id",
            "https://chatgpt.com", "https://chatgpt.com/", "https://chatgpt.com/g/project",
            "$normal?prompt=Help", "$normal?", "$normal#", "$normal#fragment", "$normal/", "$normal/../id",
            "https://chatgpt.com/c/%2fid", "https://chatgpt.com/c/id\\other", "https://chatgpt.com/c/a b").forEach {
            assertNull("Accepted unsafe route: $it", ChatGptAssistance.normalizeConversationUrl(it))
        }
    }
    @Test fun firstFiringButtonIsVisibleAndProminenceIsBounded() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val first = ChatGptAssistance.createButton(activity, 0)
        assertEquals("Ask ChatGPT", first.text.toString())
        assertEquals(android.view.View.VISIBLE, first.visibility)
        assertEquals(ChatGptAssistance.buttonStyle(0), ChatGptAssistance.buttonStyle(-1))
        assertTrue(ChatGptAssistance.buttonStyle(2).paddingDp > ChatGptAssistance.buttonStyle(0).paddingDp)
        assertEquals(ChatGptAssistance.buttonStyle(3), ChatGptAssistance.buttonStyle(Int.MAX_VALUE))
        activity.finish()
    }
    @Test fun missingConfigurationShowsSetupAndDoesNotOpenNewChat() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        ChatGptAssistance.open(activity)
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        ShadowDialog.getLatestDialog().dismiss()
    }
    @Test fun savedConversationOpensExactUrlWithoutExtrasOrPrompt() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.applicationContext.getSharedPreferences("chatgpt_assistance", Context.MODE_PRIVATE)
            .edit().putString("conversation_url", normal).commit()
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Existing clipboard", "keep this"))
        ChatGptAssistance.open(activity)
        assertEquals("keep this", clipboard.primaryClip!!.getItemAt(0).text.toString())
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(normal, intent.dataString)
        assertNull(intent.extras)
    }
    @Test fun lockedDeviceDoesNotExposeSetupOrOpenConversation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setKeyguardLocked(true)
        shadowOf(keyguard).setIsDeviceLocked(true)
        val before = ShadowDialog.getLatestDialog()
        ChatGptAssistance.open(activity)
        assertSame(before, ShadowDialog.getLatestDialog())
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
