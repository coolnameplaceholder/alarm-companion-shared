package com.openai.alarmcompanion.ui

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

enum class CalendarAppearanceMode { WEEK, DAILY }

/** The complete folded composition, selected by interaction mode, not by edited layer. */
data class FoldedLayerStyle(
    val dailyOpacity: Float = .16f,
    val weekBlurDp: Float = 3f,
    val dailyBlurDp: Float = 0f,
    val weekOpacity: Float = 1f
)

class FoldedLayerAppearancePreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES, Context.MODE_PRIVATE)

    init {
        // Seed BOTH profiles atomically from the previously shared composition. Never
        // derive one mode from another, overwrite an edited profile, or touch wide panes.
        synchronized(migrationLock) {
            val missing = CalendarAppearanceMode.entries.filterNot { preferences.getBoolean(key(it, "initialized"), false) }
            if (missing.isNotEmpty()) {
                val legacy = FoldedLayerStyle(
                    dailyOpacity = normalizeOpacity(preferences.getFloat("folded_daily_opacity", .16f)),
                    weekBlurDp = CalendarModeAppearancePreferences.normalizeBlur(preferences.getFloat("folded_week_blur", 3f)),
                    dailyBlurDp = CalendarModeAppearancePreferences.normalizeBlur(preferences.getFloat("folded_daily_blur", 0f))
                )
                preferences.edit().apply {
                    missing.forEach { mode ->
                        putFloat(key(mode, "daily_opacity"), legacy.dailyOpacity)
                        putFloat(key(mode, "daily_blur"), legacy.dailyBlurDp)
                        putFloat(key(mode, "week_opacity"), legacy.weekOpacity)
                        putFloat(key(mode, "week_blur"), legacy.weekBlurDp)
                        putBoolean(key(mode, "initialized"), true)
                    }
                }.apply()
            }
        }
    }

    fun load(mode: CalendarAppearanceMode) = FoldedLayerStyle(
        dailyOpacity = normalizeOpacity(preferences.getFloat(key(mode, "daily_opacity"), .16f)),
        dailyBlurDp = CalendarModeAppearancePreferences.normalizeBlur(preferences.getFloat(key(mode, "daily_blur"), 0f)),
        weekOpacity = normalizeOpacity(preferences.getFloat(key(mode, "week_opacity"), 1f), 1f),
        weekBlurDp = CalendarModeAppearancePreferences.normalizeBlur(preferences.getFloat(key(mode, "week_blur"), 3f))
    )

    fun save(mode: CalendarAppearanceMode, style: FoldedLayerStyle) {
        preferences.edit()
            .putFloat(key(mode, "daily_opacity"), normalizeOpacity(style.dailyOpacity))
            .putFloat(key(mode, "daily_blur"), CalendarModeAppearancePreferences.normalizeBlur(style.dailyBlurDp))
            .putFloat(key(mode, "week_opacity"), normalizeOpacity(style.weekOpacity, 1f))
            .putFloat(key(mode, "week_blur"), CalendarModeAppearancePreferences.normalizeBlur(style.weekBlurDp))
            .apply()
    }

    private fun key(mode: CalendarAppearanceMode, property: String) = "folded_profile_v2_${mode.name.lowercase()}_$property"

    companion object {
        private val migrationLock = Any()
        fun normalizeOpacity(value: Float, fallback: Float = .16f) = if (value.isFinite()) value.coerceIn(0f, 1f) else fallback
    }
}

/** All four sliders edit only the profile captured when this editor opens. */
object FoldedLayerAppearanceEditor {
    fun show(context: Context, mode: CalendarAppearanceMode, onChanged: () -> Unit): Dialog {
        val preferences = FoldedLayerAppearancePreferences(context)
        val initial = preferences.load(mode)
        val modeName = if (mode == CalendarAppearanceMode.DAILY) "Daily" else "Week"
        val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val ink = if (dark) Color.WHITE else Color.rgb(15, 23, 42)
        val accent = android.content.res.ColorStateList.valueOf(if (dark) Color.rgb(94, 234, 212) else Color.rgb(15, 118, 110))
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
        fun label(value: String, size: Float, bold: Boolean = false) = TextView(context).apply {
            text = value; textSize = size; setTextColor(ink)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val dialog = Dialog(context)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(14))
        }
        body.addView(label("$modeName-mode appearance", 20f, true))
        body.addView(label("Only used in $modeName mode", 13f).apply { setPadding(0, dp(4), 0, dp(14)) })
        fun addSlider(property: String, initialProgress: Int, maximum: Int, format: (Int) -> String, update: (FoldedLayerStyle, Int) -> FoldedLayerStyle) {
            val title = label("$property · ${format(initialProgress)}", 15f, true)
            body.addView(title)
            var start = initialProgress
            body.addView(SeekBar(context).apply {
                max = maximum; progress = initialProgress; contentDescription = "$property slider"
                progressTintList = accent; thumbTintList = accent
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        preferences.save(mode, update(preferences.load(mode), value))
                        title.text = "$property · ${format(value)}"
                        onChanged()
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) { start = bar.progress }
                    override fun onStopTrackingTouch(bar: SeekBar) {
                        if (start != bar.progress) runCatching {
                            SettingsHistoryStore(context).record("$modeName mode · $property", format(start), format(bar.progress), "Calendar appearance")
                        }
                    }
                })
            }, LinearLayout.LayoutParams(-1, dp(48)))
        }
        addSlider("Daily opacity", (initial.dailyOpacity * 100).roundToInt(), 100, { "$it%" }) { style, value -> style.copy(dailyOpacity = value / 100f) }
        addSlider("Daily blur", (initial.dailyBlurDp * 10).roundToInt(), 120, { "${it / 10f} dp" }) { style, value -> style.copy(dailyBlurDp = value / 10f) }
        addSlider("Week opacity", (initial.weekOpacity * 100).roundToInt(), 100, { "$it%" }) { style, value -> style.copy(weekOpacity = value / 100f) }
        addSlider("Week blur", (initial.weekBlurDp * 10).roundToInt(), 120, { "${it / 10f} dp" }) { style, value -> style.copy(weekBlurDp = value / 10f) }
        body.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; setTextColor(ink)
            background = GradientDrawable().apply { setColor(if (dark) Color.rgb(51, 65, 85) else Color.rgb(226, 232, 240)); cornerRadius = dp(16).toFloat() }
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(-1, dp(48)))
        val scroll = android.widget.ScrollView(context).apply {
            background = GradientDrawable().apply { setColor(if (dark) Color.rgb(20, 29, 44) else Color.WHITE); cornerRadius = dp(28).toFloat() }
            clipToOutline = true
            addView(body)
        }
        dialog.setContentView(scroll)
        dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setDimAmount(0f) }
        dialog.show()
        val width = dp((context.resources.configuration.screenWidthDp - 24).coerceIn(1, 360))
        val maxHeight = dp((context.resources.configuration.screenHeightDp * .85f).roundToInt().coerceAtLeast(1))
        scroll.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(maxHeight, android.view.View.MeasureSpec.AT_MOST))
        dialog.window?.apply { setLayout(width, scroll.measuredHeight); setGravity(Gravity.BOTTOM); setDimAmount(0f) }
        return dialog
    }
}

data class CalendarModeStyle(val opacity: Float = 1f, val blurDp: Float = 0f)

/** Independent, opt-in appearance settings for the two calendar modes. */
class CalendarModeAppearancePreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun load(mode: CalendarAppearanceMode): CalendarModeStyle = CalendarModeStyle(
        opacity = normalizeOpacity(preferences.getFloat(key(mode, "opacity"), 1f)),
        blurDp = normalizeBlur(preferences.getFloat(key(mode, "blur_dp"), 0f))
    )

    fun save(mode: CalendarAppearanceMode, style: CalendarModeStyle) {
        preferences.edit()
            .putFloat(key(mode, "opacity"), normalizeOpacity(style.opacity))
            .putFloat(key(mode, "blur_dp"), normalizeBlur(style.blurDp))
            .apply()
    }

    private fun key(mode: CalendarAppearanceMode, property: String) = "${mode.name.lowercase()}_$property"

    companion object {
        const val PREFERENCES = "calendar_mode_appearance_v1"
        const val MIN_OPACITY = .20f
        const val MAX_OPACITY = 1f
        const val MIN_BLUR_DP = 0f
        const val MAX_BLUR_DP = 12f

        fun normalizeOpacity(value: Float) = if (value.isFinite()) value.coerceIn(MIN_OPACITY, MAX_OPACITY) else MAX_OPACITY
        fun normalizeBlur(value: Float) = if (value.isFinite()) value.coerceIn(MIN_BLUR_DP, MAX_BLUR_DP) else MIN_BLUR_DP
    }
}

/** Small, live editor. Blur is stored in dp; the owning view applies it where supported. */
object CalendarModeAppearanceEditor {
    fun show(context: Context, mode: CalendarAppearanceMode, onChanged: (CalendarModeStyle) -> Unit): Dialog {
        val preferences = CalendarModeAppearancePreferences(context)
        val history = SettingsHistoryStore(context)
        val initial = preferences.load(mode)
        var current = initial
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val foreground = if (dark) Color.WHITE else Color.rgb(15, 23, 42)
        val surface = if (dark) Color.rgb(20, 29, 44) else Color.WHITE
        val trackSurface = if (dark) Color.rgb(51, 65, 85) else Color.rgb(226, 232, 240)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
        fun label(text: String, size: Float, bold: Boolean = false) = TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(foreground)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

        val dialog = Dialog(context)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(12))
            background = rounded(surface, ProductDesign.RADIUS_SHEET)
        }
        body.addView(label("${mode.title()} appearance", 20f, true).apply {
            contentDescription = "${mode.title()} appearance"
            setPadding(0, 0, 0, dp(8))
        })

        fun slider(
            property: String,
            titleText: String,
            initialValue: Int,
            maximum: Int,
            format: (Int) -> String,
            update: (CalendarModeStyle, Float) -> CalendarModeStyle
        ) {
            val title = label("$titleText · ${format(initialValue)}", 15f, true)
            title.contentDescription = "$titleText value"
            body.addView(title)
            var valueAtTouchStart = initialValue
            val seekBar = SeekBar(context).apply {
                this.max = maximum
                progress = initialValue
                contentDescription = "$titleText slider"
                progressTintList = android.content.res.ColorStateList.valueOf(if (dark) Color.rgb(94, 234, 212) else Color.rgb(15, 118, 110))
                thumbTintList = android.content.res.ColorStateList.valueOf(if (dark) Color.rgb(94, 234, 212) else Color.rgb(15, 118, 110))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val normalized = progress.coerceIn(0, maximum)
                        val fraction = when (property) {
                            "opacity" -> (CalendarModeAppearancePreferences.MIN_OPACITY + normalized / 100f *
                                (CalendarModeAppearancePreferences.MAX_OPACITY - CalendarModeAppearancePreferences.MIN_OPACITY))
                            else -> normalized / 10f
                        }
                        current = update(current, fraction)
                        preferences.save(mode, current)
                        title.text = "$titleText · ${format(normalized)}"
                        onChanged(current)
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar) {
                        valueAtTouchStart = seekBar.progress
                    }

                    override fun onStopTrackingTouch(seekBar: SeekBar) {
                        val finalValue = seekBar.progress
                        if (finalValue != valueAtTouchStart) {
                            history.record("${mode.title()} $titleText", format(valueAtTouchStart), format(finalValue), "Calendar appearance")
                        }
                    }
                })
            }
            body.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        }

        slider(
            property = "opacity",
            titleText = "Opacity",
            initialValue = ((initial.opacity - CalendarModeAppearancePreferences.MIN_OPACITY) /
                (CalendarModeAppearancePreferences.MAX_OPACITY - CalendarModeAppearancePreferences.MIN_OPACITY) * 100f).roundToInt(),
            maximum = 100,
            format = ::opacityLabel,
            update = { style, value -> style.copy(opacity = CalendarModeAppearancePreferences.normalizeOpacity(value)) }
        )
        slider(
            property = "blur",
            titleText = "Blur",
            initialValue = (initial.blurDp * 10f).roundToInt(),
            maximum = 120,
            format = { "${it / 10f} dp" },
            update = { style, value -> style.copy(blurDp = CalendarModeAppearancePreferences.normalizeBlur(value)) }
        )

        val done = Button(context).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(foreground)
            background = rounded(trackSurface, ProductDesign.RADIUS_CONTROL)
            setOnClickListener { dialog.dismiss() }
        }
        body.addView(done, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(4) })
        dialog.setContentView(body)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                dp(dialogWidthDp(context)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        dialog.show()
        dialog.window?.setLayout(
            dp(dialogWidthDp(context)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return dialog
    }

    private fun CalendarAppearanceMode.title() = when (this) {
        CalendarAppearanceMode.WEEK -> "Week"
        CalendarAppearanceMode.DAILY -> "Daily"
    }

    internal fun opacityLabel(progress: Int): String {
        val fraction = progress.coerceIn(0, 100) / 100f
        val opacity = CalendarModeAppearancePreferences.MIN_OPACITY + fraction *
            (CalendarModeAppearancePreferences.MAX_OPACITY - CalendarModeAppearancePreferences.MIN_OPACITY)
        return "${(opacity * 100f).roundToInt()}%"
    }

    private fun dialogWidthDp(context: Context): Int {
        val width = context.resources.configuration.screenWidthDp
        return if (width >= ProductDesign.WIDE_BREAKPOINT_DP) 420 else (width - 32).coerceAtLeast(1).coerceAtMost(360)
    }
}
