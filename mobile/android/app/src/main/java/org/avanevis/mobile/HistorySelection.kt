package org.avanevis.mobile

import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox

/** Keep keyboard recordings separate even when their corresponding text was deleted. */
internal enum class HistorySection(val label: String, val icon: MobileIcon) {
    CONVERSIONS("تبدیل‌ها", MobileIcon.FILE),
    KEYBOARD("تایپ صوتی", MobileIcon.MIC);

    fun includes(kind: InputKind) = (kind == InputKind.KEYBOARD) == (this == KEYBOARD)
}

/** The master checkbox covers all eligible results, including other pages of this section. */
internal class HistorySelection(
    style: MobileStyle,
    private val action: Button,
    private val selected: MutableSet<String>,
    private val eligible: Set<String>,
) {
    private val rows = linkedMapOf<String, CheckBox>()
    private var changingGroup = false
    val all = CheckBox(action.context).apply {
        text = tr("انتخاب همه")
        textSize = 14f
        typeface = style.face(true)
        setTextColor(MobileColors.mint)
        buttonTintList = ColorStateList.valueOf(MobileColors.mint)
        minHeight = style.dp(48)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        isEnabled = eligible.isNotEmpty()
        setOnClickListener {
            val check = isChecked
            changingGroup = true
            try {
                selected.clear()
                if (check) selected.addAll(eligible)
                for (row in rows.values) row.isChecked = check
            } finally {
                changingGroup = false
                update()
            }
        }
    }

    init {
        selected.retainAll(eligible)
        update()
    }

    fun bind(id: String, row: CheckBox) {
        row.isEnabled = id in eligible
        row.isChecked = id in selected
        if (!row.isEnabled) return
        rows[id] = row
        row.setOnCheckedChangeListener { _, checked ->
            if (checked) selected.add(id) else selected.remove(id)
            if (!changingGroup) update()
        }
    }

    private fun update() {
        all.isChecked = eligible.isNotEmpty() && selected.size == eligible.size
        all.text = trf("انتخاب همه  ·  {0} از {1}", uiNumber(selected.size), uiNumber(eligible.size))
        action.isEnabled = selected.isNotEmpty()
        action.alpha = if (action.isEnabled) 1f else .48f
    }
}
