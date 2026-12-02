package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.openai.alarmcompanion.core.AlarmRecord
import java.net.URI
import java.time.Instant

/** A user-initiated handoff only: never mutates an alarm or sends a message. */
object ChatGptAssistance {
    private const val PREFS = "chatgpt_assistance"
    private const val URL = "conversation_url"
    private val conversationId = "[A-Za-z0-9][A-Za-z0-9_-]{0,199}"
    private val conversationPath = Regex("/(?:c/$conversationId|g/$conversationId/c/$conversationId)")

    /** Restrict to a normal existing conversation, with no routing or prompt parameters. */
    fun normalizeConversationUrl(input: String): String? {
        val value = input.trim()
        if (value.any { it.isWhitespace() || it.code < 32 || it == '\\' }) return null
        val uri = try { URI(value) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals("chatgpt.com", ignoreCase = true)) return null
        if (uri.rawUserInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null) return null
        // Encoded slashes, dot segments and empty/trailing path segments are deliberately rejected.
        if (!conversationPath.matches(uri.rawPath ?: "")) return null
        return "https://chatgpt.com${uri.rawPath}"
    }

    data class ButtonStyle(val text: String, val background: Int, val paddingDp: Int, val textSizeSp: Float)

    fun buttonStyle(deferralCount: Int): ButtonStyle = when (deferralCount.coerceAtLeast(0)) {
        0 -> ButtonStyle("Ask ChatGPT", 0xff334155.toInt(), 14, 16f)
        1 -> ButtonStyle("Ask ChatGPT", 0xff7f1d1d.toInt(), 16, 17f)
        2 -> ButtonStyle("Ask ChatGPT", 0xff991b1b.toInt(), 18, 18f)
        else -> ButtonStyle("Ask ChatGPT", 0xffb91c1c.toInt(), 20, 19f)
    }

    fun createButton(activity: Activity, deferralCount: Int, record: AlarmRecord? = null): Button = Button(activity).apply {
        val style = buttonStyle(deferralCount)
        text = style.text
        isAllCaps = false
        textSize = style.textSizeSp
        setTextColor(Color.WHITE)
        minHeight = dp(activity, 52)
        val pad = dp(activity, style.paddingDp)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply { setColor(style.background); cornerRadius = dp(activity, 14).toFloat() }
        setOnClickListener { open(activity, record) }
    }

    fun open(activity: Activity, record: AlarmRecord? = null) = unlocked(activity) {
        val url = configuredUrl(activity)
        if (url == null) showSetupUnlocked(activity)
        else launch(activity, url)
    }

    /** An optional separate user-tap action; never called by open(). */
    fun copyReminderContext(activity: Activity, record: AlarmRecord) = copyContext(activity, record)

    fun showSetup(activity: Activity, onChanged: () -> Unit = {}) =
        unlocked(activity) { showSetupUnlocked(activity, onChanged) }

    internal fun hasConfiguredConversation(context: Context): Boolean = configuredUrl(context) != null

    private fun showSetupUnlocked(activity: Activity, onChanged: () -> Unit = {}) {
        val input = EditText(activity).apply {
            hint = "Paste normal ChatGPT conversation URL"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(configuredUrl(activity).orEmpty())
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 22), dp(activity, 12), dp(activity, 22), dp(activity, 12))
            addView(TextView(activity).apply {
                text = "Create a ChatGPT Project and ONE conversation in it. Add the project instructions from the setup guide and enable the Alarm Companion MCP connection there. Copy that chat's normal URL here (not a share link). This device will always open that conversation. No API key is needed."
            })
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Ask ChatGPT setup").setView(body)
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null)
            .setNeutralButton("Open same chat", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = normalizeConversationUrl(input.text.toString())
                if (url == null) input.error = "Use https://chatgpt.com/c/… or a project /g/…/c/… chat URL, without query or fragment."
                else unlocked(activity) {
                    preferences(activity).edit().putString(URL, url).apply()
                    dialog.dismiss()
                    Toast.makeText(activity, "Conversation saved on this device", Toast.LENGTH_SHORT).show()
                    onChanged()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val saved = configuredUrl(activity)
                if (saved == null) input.error = "Save a valid conversation URL first."
                else launch(activity, saved)
            }
        }
        dialog.show()
    }

    // Credential-protected storage keeps the personal URL unavailable before unlock.
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun configuredUrl(context: Context) = preferences(context).getString(URL, null)?.let(::normalizeConversationUrl)

    private fun launch(activity: Activity, url: String) = unlocked(activity) {
        val validated = normalizeConversationUrl(url) ?: return@unlocked
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(validated)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "No app can open this conversation. Install a browser or ChatGPT, then try again.", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(activity, "Unable to open this conversation. Try again after unlocking.", Toast.LENGTH_LONG).show()
        }
    }

    internal fun reminderContext(record: AlarmRecord): String =
        "Help with this ${record.entityKind.name.lowercase()}: ${record.label.take(200)}\n" +
            "Scheduled: ${Instant.ofEpochMilli(record.fireAtEpochMs)} (${record.displayTimezone}).\n" +
            "Use live Alarm Companion data if available; ask me what is getting in the way."

    private fun copyContext(activity: Activity, record: AlarmRecord) = unlocked(activity) {
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("Reminder context", reminderContext(record))
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        clipboard.setPrimaryClip(clip)
        Toast.makeText(activity, "Context copied. Open the saved chat and paste it yourself.", Toast.LENGTH_LONG).show()
    }

    private fun unlocked(activity: Activity, action: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) action()
        else keyguard.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                if (!activity.isFinishing && !activity.isDestroyed && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) action()
            }
        })
    }
    private fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
