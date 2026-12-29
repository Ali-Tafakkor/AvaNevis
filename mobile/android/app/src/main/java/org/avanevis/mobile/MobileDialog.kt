package org.avanevis.mobile

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class MobileDialog(
    private val activity: Activity,
    private val style: MobileStyle,
    title: String,
    icon: MobileIcon? = null,
) : Dialog(activity) {
    val body = style.column()
    var captureDraft: (() -> EditorDraft)? = null
    private val primaryActions = style.column()
    private val secondaryActions = style.buttonRow()
    private val card = style.card().apply { background = style.shape(MobileColors.panel, 22, MobileColors.border) }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setTitle(tr(title))
        setCanceledOnTouchOutside(false)
        card.setPadding(style.dp(19), style.dp(17), style.dp(19), style.dp(14))
        card.isFocusableInTouchMode = true
        val header = style.row()
        if (icon != null) {
            val badge = ImageView(activity).apply {
                background = style.shape(MobileColors.deepGreen, 12)
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(style.glyph(icon, MobileColors.mint, 20))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            header.addView(badge, LinearLayout.LayoutParams(style.dp(38), style.dp(38)).apply {
                marginEnd = style.dp(11)
            })
        }
        val heading = style.text(title, 20, emphasis = true)
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.isAccessibilityHeading = true
        header.addView(heading, LinearLayout.LayoutParams(0, WRAP, 1f))
        val viewport = ScrollView(activity).apply {
            isFillViewport = false
            clipToPadding = false
        }
        // A fixed heading and two actions can consume the whole window when the
        // IME is open. Let all three scroll with the focused field in small windows.
        val config = activity.resources.configuration
        val compact = config.screenHeightDp <= 640 || config.fontScale >= 1.3f
        val column = if (compact) style.column() else card
        column.addView(header)
        with(style) { column.space(12) }
        if (compact) {
            column.addView(body, LinearLayout.LayoutParams(MATCH, WRAP))
            viewport.addView(column, ViewGroup.LayoutParams(MATCH, WRAP))
            card.addView(viewport, LinearLayout.LayoutParams(MATCH, WRAP))
        } else {
            viewport.addView(body, ViewGroup.LayoutParams(MATCH, WRAP))
            card.addView(viewport, LinearLayout.LayoutParams(MATCH, WRAP, 1f))
        }
        column.addView(primaryActions)
        column.addView(secondaryActions)
        setContentView(card)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.70f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            decorView.layoutDirection = UiPrefs.direction
        }
        card.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        val width = (activity.resources.configuration.screenWidthDp - 32).coerceIn(200, 480)
        window?.setLayout(style.dp(width), WRAP)
    }

    fun message(text: CharSequence) {
        body.addView(style.text(text, 14, MobileColors.muted))
    }

    fun primary(label: String, enabled: Boolean = true, warning: Boolean = false, onClick: () -> Unit): Button {
        val button = style.button(label, if (warning) ButtonStyle.WARNING else ButtonStyle.PRIMARY, enabled = enabled, onClick = onClick)
        primaryActions.addView(button, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = style.dp(13) })
        return button
    }

    fun secondary(label: String, onClick: () -> Unit = ::dismiss) {
        val button = style.button(label, ButtonStyle.PLAIN, onClick = onClick)
        secondaryActions.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    fun choice(label: String, icon: MobileIcon? = null, selected: Boolean = false, onClick: () -> Unit) {
        val button = style.button(label, if (selected) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY, icon) {
            dismiss()
            onClick()
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isSelected = selected
        }
        body.addView(button, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            if (body.childCount > 0) topMargin = style.dp(7)
        })
    }

    fun selection(
        label: String,
        description: String? = null,
        detail: String? = null,
        onChange: (Boolean) -> Unit = {},
    ): CheckBox {
        val row = style.row().apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = style.shape(MobileColors.raised, 14, MobileColors.border)
            val pad = style.dp(9)
            setPaddingRelative(pad, pad, pad, pad)
        }
        val checkbox = CheckBox(activity).apply {
            minWidth = style.dp(48)
            minHeight = style.dp(48)
            buttonTintList = ColorStateList.valueOf(MobileColors.mint)
            contentDescription = listOfNotNull(tr(label), detail, description?.let(::tr)).joinToString("، ")
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        val labels = style.column().apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(style.text(label, 14, emphasis = true))
            description?.let { addView(style.text(it, 12, MobileColors.muted)) }
        }
        row.addView(checkbox)
        row.addView(labels, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
        detail?.let {
            row.addView(style.text(it, 12, MobileColors.mint, true).apply {
                maxLines = 2
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        row.setOnClickListener { checkbox.toggle() }
        body.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            if (body.childCount > 0) topMargin = style.dp(7)
        })
        return checkbox
    }

    fun formError(): TextView = style.text("", 13, MobileColors.warning).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        body.addView(this)
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
