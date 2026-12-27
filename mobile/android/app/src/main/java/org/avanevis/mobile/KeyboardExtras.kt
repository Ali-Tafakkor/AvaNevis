package org.avanevis.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView

/** The panel reuses the IME's window and never takes editor focus. */
@SuppressLint("ViewConstructor")
internal class KeyboardExtras(
    context: Context,
    private val style: MobileStyle,
    private val press: (String) -> Unit,
) : LinearLayout(context) {
    private lateinit var options: KeyboardOptions
    private lateinit var editor: KeyboardField
    private var google = true
    private var darkMode = false
    private var ink = 0
    private var cap = 0
    private var accent = 0
    private var selectedInk = 0
    private val recent = ArrayList<String>(32)
    private val recentFaces = ArrayList<String>(32)
    private var reflow: ((Int) -> Unit)? = null
    private val compact get() = resources.configuration.screenHeightDp < 420
    private val media get() = !editor.privateEditor && editor.page == KeyPage.LETTERS
    private val toolbar get() = dp(if (compact) 36 else 42)
    private fun dp(value: Int) = style.dp(value)

    init {
        orientation = VERTICAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        visibility = GONE
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        reflow?.invoke(View.MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun hide() {
        reflow = null
        visibility = GONE
        if (childCount > 0) removeAllViews()
    }

    fun clearSession() {
        recent.clear()
        recentFaces.clear()
        hide()
    }

    private var typingLanguage = Language.PERSIAN

    fun show(panel: KeyboardPanel, options: KeyboardOptions, field: KeyboardField, dark: Boolean,
             language: Language = options.language) {
        typingLanguage = language
        this.options = options
        editor = field
        google = options.skin == KeyboardSkin.GOOGLE
        darkMode = dark
        val contrast = options.flag("contrast")
        ink = if (contrast || dark) 0xffeff2f7.toInt() else 0xff222a33.toInt()
        cap = when {
            contrast -> 0xff161616
            !dark -> 0xffffffff
            google -> 0xff36393e
            else -> 0xff2a2a2e
        }.toInt()
        accent = when {
            contrast -> 0xffffe263
            google -> if (dark) 0xffa4c9ff else 0xffadceff
            dark -> 0xff83afff
            else -> 0xffb7d4ff
        }.toInt()
        selectedInk = if (contrast) Color.BLACK else 0xff082e51.toInt()
        val background = when {
            contrast -> 0xff000000
            google && dark -> 0xff1d2025
            google -> 0xffe9eef6
            dark -> 0xff000000
            else -> 0xffe7e8ed
        }
        setBackgroundColor(background.toInt())
        visibility = VISIBLE
        if (panel == KeyboardPanel.EMOJI && !editor.secret && editor.page == KeyPage.LETTERS) {
            symbols(Kind.EMOJI)
        } else tools()
    }

    private fun text(label: String, size: Int, spoken: String = label) = style.text(label, size, ink).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, size.toFloat())
        gravity = Gravity.CENTER
        contentDescription = tr(spoken)
        textDirection = TEXT_DIRECTION_FIRST_STRONG
        isSingleLine = true
        setHorizontallyScrolling(false)
        includeFontPadding = false
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(0f, 1f)
        isSoundEffectsEnabled = false
    }

    private fun strip() = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        orientation = HORIZONTAL
        layoutDirection = LAYOUT_DIRECTION_LTR
    }

    private fun LinearLayout.tab(
        label: String, spoken: String, icon: MobileIcon? = null, selected: Boolean = false,
        widthDp: Int = 0, onClick: () -> Unit,
    ) {
        val fg = if (selected) selectedInk else ink
        val key = if (icon != null) ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(style.glyph(icon, fg, 20))
            contentDescription = tr(spoken)
            isSoundEffectsEnabled = false
        } else text(label, if (label.length >= 3 && label.all { it.code < 128 }) 13 else 19, spoken).apply {
            setTextColor(fg)
        }
        key.isSelected = selected
        key.background = style.touch(if (selected) accent else Color.TRANSPARENT, if (google) 18 else 20)
        key.setOnClickListener { onClick() }
        val lp = if (widthDp == 0) LayoutParams(0, -1, 1f) else LayoutParams(dp(widthDp), -1)
        val gap = dp(2)
        lp.setMargins(gap, gap, gap, gap)
        addView(key, lp)
    }

    private data class Tool(val title: String, val command: String, val mark: String = "",
                            val icon: MobileIcon? = null, val selected: Boolean = false)

    private fun tools(submenu: String = "") {
        reflow = null
        removeAllViews()
        val header = strip()
        header.tab(if (submenu.isEmpty()) "×" else "‹", if (submenu.isEmpty()) "بازگشت به حروف" else "بازگشت به ابزارها",
            selected = google, widthDp = 38) { if (submenu.isEmpty()) press("#keys") else tools() }
        if (submenu.isEmpty()) {
            if (media) header.tab("GIF", "انتخاب فایل GIF") { press("#gif") }
            if (!editor.privateEditor) header.tab("", "کلیپ‌بورد", MobileIcon.COPY) { press("#clips") }
            if (media) header.tab("", "اشتراک متن انتخاب‌شده", MobileIcon.SHARE) { press("#share") }
            if (!editor.secret) header.tab("", "تنظیمات کیبورد", MobileIcon.SETTINGS) { press("#options") }
        } else {
            val label = when (submenu) {
                "hand" -> "جای کیبورد"
                "size" -> "ارتفاع کلیدها"
                else -> "ظاهر کیبورد"
            }
            header.addView(text(label, 15), LayoutParams(0, -1, 1f))
        }
        header.tab("⌨", "انتخاب کیبورد") { press("#picker") }
        if (editor.voice) header.tab("", "شروع گفتار", MobileIcon.MIC, selected = true, widthDp = 38) { press("#mic") }
        addView(header, LayoutParams(-1, toolbar))
        val entries = when (submenu) {
            "hand" -> listOf(
                Tool("چپ‌دست", "#sideLeft", "⇤", selected = options.side == -1),
                Tool("تمام عرض", "#center", "↔", selected = options.side == 0),
                Tool("راست‌دست", "#sideRight", "⇥", selected = options.side == 1))
            "size" -> listOf(
                Tool("کوتاه", "short", "−", selected = options.height == -1),
                Tool("معمولی", "normal", "=", selected = options.height == 0),
                Tool("بلند", "tall", "+", selected = options.height == 1))
            "theme" -> listOf(
                Tool("سیستم", "auto", "◐", selected = options.theme == 0 && !options.flag("contrast")),
                Tool("روشن", "light", "☼", selected = options.theme == 1 && !options.flag("contrast")),
                Tool("تیره", "dark", "☾", selected = options.theme == 2 && !options.flag("contrast")),
                Tool("تضاد زیاد", "#contrast", "◑", selected = options.flag("contrast")))
            else -> buildList {
                if (editor.page == KeyPage.LETTERS && !editor.secret) add(Tool("ترکیب شکلک", "mix", "☺"))
                add(Tool("یک‌دستی", "hand", "⇤"))
                if (media) add(Tool("ترجمهٔ انتخاب", "#translate", "A"))
                if (!editor.secret) add(Tool("ویرایش متن", "#edit", icon = MobileIcon.EDIT))
                add(Tool("رنگ و ظاهر", "theme", "◐"))
                add(Tool("اندازه", "size", "↕"))
                if (editor.page == KeyPage.LETTERS && !editor.secret) add(Tool("شکلک‌ها", "#emoji", "☻"))
                add(Tool("ردیف اعداد", "#numbersToggle", uiNumber(123), selected = options.numbers))
                if (!editor.secret) add(Tool("واگرد", "#undo", "↶"))
                add(Tool(if (google) "Samsung" else "Gboard", "#skin", "⌨"))
                if (!editor.secret) add(Tool("تنظیمات", "#options", icon = MobileIcon.SETTINGS))
                if (editor.page == KeyPage.LETTERS) add(Tool("زبان‌ها", "#languages", if (UiPrefs.language == "en") "A" else "ع"))
                add(Tool("کیبورد قبلی", "#previous", icon = MobileIcon.HISTORY))
                add(Tool("انتخاب کیبورد", "#picker", "⌨"))
            }
        }
        val rows = style.column().apply {
            layoutDirection = LAYOUT_DIRECTION_LTR
            setPadding(dp(6), dp(3), dp(6), dp(4))
        }
        val area = ScrollView(context).apply {
            isFillViewport = true
            addView(rows, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        addView(area, LayoutParams(-1, 0, 1f))
        var previous = 0
        reflow = { size ->
            val w = size - dp(12)
            val columns = if (google) (w / dp(132)).coerceIn(2, 4)
                else (w / dp(87)).coerceIn(2, 6)
            if (previous != columns) {
                previous = columns
                rows.removeAllViews()
                for (line in entries.chunked(columns)) {
                    val row = strip()
                    val height = if (google) 48 else 70
                    for (tool in line) {
                        val lp = LayoutParams(0, dp(height), 1f)
                        lp.setMargins(dp(3), dp(3), dp(3), dp(3))
                        row.addView(toolTile(tool), lp)
                    }
                    if (line.size < columns) row.addView(View(context), LayoutParams(0, 1, (columns - line.size).toFloat()))
                    rows.addView(row, LayoutParams(-1, -2))
                }
            }
        }
    }

    private fun toolTile(tool: Tool): View {
        val foreground = if (tool.selected) selectedInk else ink
        val tile = strip()
        tile.isSelected = tool.selected
        tile.orientation = if (google) HORIZONTAL else VERTICAL
        tile.background = style.touch(if (tool.selected) accent else if (google) cap else Color.TRANSPARENT, if (google) 26 else 15)
        tile.contentDescription = tr(tool.title)
        tile.setOnClickListener {
            when (val code = tool.command) {
                "size", "theme", "hand" -> tools(code)
                "mix" -> symbols(Kind.MIX)
                "short", "normal", "tall" -> {
                    options.height = when (code) { "short" -> -1; "tall" -> 1; else -> 0 }
                    press("#keys")
                }
                "auto", "light", "dark" -> {
                    options.theme = when (code) { "light" -> 1; "dark" -> 2; else -> 0 }
                    options.setFlag("contrast", false)
                    press("#keys")
                }
                else -> press(code)
            }
        }
        val mark = if (tool.icon == null) text(tool.mark, if (tool.mark.length > 1) 13 else 20).apply {
            setTextColor(foreground)
        } else android.widget.ImageView(context).apply {
            setImageDrawable(style.glyph(tool.icon, foreground, 20))
        }
        mark.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (!google && !tool.selected) mark.background = style.shape(cap, 19)
        tile.addView(mark, LayoutParams(dp(36), dp(36)))
        val title = text(tool.title, 13).apply {
            setTextColor(foreground)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setAutoSizeTextTypeUniformWithConfiguration(9, 13, 1, TypedValue.COMPLEX_UNIT_DIP)
        }
        tile.addView(title, if (google) LayoutParams(0, -1, 1f) else LayoutParams(-1, dp(26)))
        tile.setPadding(dp(3), 0, dp(if (google) 9 else 3), 0)
        return tile
    }

    private enum class Kind { EMOJI, MIX, TEXT }

    private fun symbolTabs(kind: Kind) = strip().apply {
        val letters = when (typingLanguage) {
            Language.ENGLISH -> "ABC"
            Language.PERSIAN -> "اب‌پ"
            Language.ARABIC -> "أبج"
        }
        tab(if (google) letters else "⌨",
            "بازگشت به حروف") { press("#keys") }
        if (google) {
            tab(":-)", "صورتک‌های متنی", selected = kind == Kind.TEXT) { symbols(Kind.TEXT) }
            tab("💞", "ترکیب شکلک", selected = kind == Kind.MIX) { symbols(Kind.MIX) }
            if (media) tab("GIF", "انتخاب فایل GIF") { press("#gif") }
            tab("☺︎", "شکلک‌ها", selected = kind == Kind.EMOJI) { symbols(Kind.EMOJI) }
        } else {
            tab("🙂", "شکلک‌ها", selected = kind == Kind.EMOJI) { symbols(Kind.EMOJI) }
            if (media) tab("GIF", "انتخاب فایل GIF") { press("#gif") }
            tab("💞", "ترکیب شکلک", selected = kind == Kind.MIX) { symbols(Kind.MIX) }
            tab(":-)", "صورتک‌های متنی", selected = kind == Kind.TEXT) { symbols(Kind.TEXT) }
            tab("", "تنظیمات کیبورد", MobileIcon.SETTINGS) { press("#options") }
        }
        tab("⌫", "پاک کردن") { press("#back") }
    }

    private fun symbols(kind: Kind) {
        reflow = null
        removeAllViews()
        val regular = kind == Kind.EMOJI
        val tabs = symbolTabs(kind)
        val categories = strip()
        val tones = strip()
        tones.visibility = GONE
        fun closeTones() {
            tones.visibility = GONE
            tones.removeAllViews()
            categories.visibility = VISIBLE
        }
        fun insert(value: String) {
            if (tabs.parent !== this || editor.secret) return
            closeTones()
            when {
                regular -> sendEmoji(value)
                google && kind == Kind.TEXT -> sendEmoji(value, recentFaces)
                else -> press(value)
            }
        }
        fun showTones(value: String): Boolean {
            if (!regular) return false
            val variants = KeyboardPanels.tones(value)
            if (variants.isEmpty()) return false
            categories.visibility = GONE
            tones.removeAllViews()
            tones.visibility = VISIBLE
            tones.tab("×", "بستن رنگ‌های پوست") { closeTones() }
            for (variant in variants) tones.tab(variant, variant) { insert(variant) }
            return true
        }
        if (google && kind != Kind.MIX) {
            addView(categories, LayoutParams(-1, toolbar))
            addView(tones, LayoutParams(-1, toolbar))
            groupedSymbols(regular, categories, ::insert, ::showTones)
            addView(tabs, LayoutParams(-1, toolbar))
            return
        }
        val grid = GridView(context).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            isFocusableInTouchMode = false
            layoutDirection = LAYOUT_DIRECTION_LTR
            setPadding(dp(4), 0, dp(4), 0)
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(when (kind) { Kind.TEXT -> 110; Kind.MIX -> 90; Kind.EMOJI -> 39 })
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            setSelector(android.R.color.transparent)
        }
        val visibleRecents = if (editor.privateEditor || !regular) emptyList() else recent.toList()
        val values = when (kind) {
            Kind.EMOJI -> visibleRecents + KeyboardPanels.groups.flatten()
            Kind.MIX -> KeyboardPanels.combinations
            Kind.TEXT -> KeyboardPanels.emoticons
        }
        val adapter = SymbolAdapter(values, kind)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, position, _ -> insert(values[position]) }
        grid.setOnItemLongClickListener { _, _, position, _ -> showTones(values[position]) }

        if (!google) addView(tabs, LayoutParams(-1, toolbar))
        if (regular) {
            val strip = strip()
            val scroller = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                addView(strip, android.widget.FrameLayout.LayoutParams(-2, -1))
            }
            val offsets = mutableListOf<Int>()
            fun category(label: String, description: String, index: Int, glyph: MobileIcon? = null) {
                offsets.add(index)
                strip.tab(label, description, glyph, widthDp = 35) {
                    grid.setSelection(index)
                }
            }
            if (visibleRecents.isNotEmpty()) {
                category("", "شکلک‌های اخیر", 0, MobileIcon.HISTORY)
                strip.getChildAt(0).setOnLongClickListener {
                    recent.clear()
                    symbols(Kind.EMOJI)
                    true
                }
            }
            var index = visibleRecents.size
            for (group in KeyboardPanels.groups.indices) {
                category(KeyboardPanels.icons[group], KeyboardPanels.names[group], index)
                index += KeyboardPanels.groups[group].size
            }
            grid.setOnScrollListener(object : AbsListView.OnScrollListener {
                var current = -1
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    val end = if (first == 0) 1 else first + grid.numColumns.coerceAtLeast(1)
                    val selected = offsets.indexOfLast { it < end }.coerceAtLeast(0)
                    if (current == selected) return
                    if (current >= 0) selectCategory(strip.getChildAt(current), false)
                    val tab = strip.getChildAt(selected)
                    selectCategory(tab, true)
                    current = selected
                    if (tab.left < scroller.scrollX || tab.right > scroller.scrollX + scroller.width)
                        scroller.smoothScrollTo((tab.left - scroller.width / 2).coerceAtLeast(0), 0)
                }
                override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit
            })
            categories.tab("🔍", "جست‌وجوی شکلک", widthDp = 38) { search() }
            categories.addView(scroller, LayoutParams(0, -1, 1f))
            addView(categories, LayoutParams(-1, toolbar))
            addView(tones, LayoutParams(-1, toolbar))
        }
        addView(grid, LayoutParams(-1, 0, 1f))
        if (google) addView(tabs, LayoutParams(-1, toolbar))
    }

    /** A single scrollable catalogue. The heading and shortcut both use the same section index. */
    private fun groupedSymbols(
        emoji: Boolean, header: LinearLayout, insert: (String) -> Unit, showTones: (String) -> Boolean
    ) {
        val history = if (emoji) recent else recentFaces
        val hasRecents = !editor.privateEditor && history.isNotEmpty()
        val groups = buildList {
            if (hasRecents) add(KeyboardPanels.SymbolGroup(
                if (emoji) "شکلک‌های اخیر" else "صورتک‌های اخیر", history.toList(), "◷"))
            addAll(if (emoji) KeyboardPanels.googleEmoji else KeyboardPanels.kaomoji)
        }
        val rows = SymbolRows(groups, emoji, insert, showTones)
        val list = ListView(context).apply {
            isFocusable = false
            divider = null
            setPadding(dp(4), 0, dp(4), 0)
            setSelector(android.R.color.transparent)
            adapter = rows
        }
        addView(list, LayoutParams(-1, 0, 1f))
        reflow = { width ->
            val columns = ((width - dp(8)) / dp(if (emoji) 42 else 84)).coerceAtLeast(if (emoji) 4 else 2)
            val section = rows.sectionAt(list.firstVisiblePosition)
            if (rows.resize(columns)) list.setSelection(rows.start(section))
        }

        header.setPadding(dp(6), dp(3), dp(6), dp(3))
        val chips = strip().apply { layoutDirection = UiPrefs.direction }
        val scroller = HorizontalScrollView(context).apply {
            layoutDirection = UiPrefs.direction
            isHorizontalScrollBarEnabled = false
            background = style.shape(cap, 20)
            addView(chips, android.widget.FrameLayout.LayoutParams(-2, -1))
        }
        // Keep the search affordance visible until the user expands the emoji category picker.
        val query = text("جستجوی ایموجی", 14, "جست‌وجوی شکلک").apply {
            layoutDirection = UiPrefs.direction
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = style.touch(cap, 20)
            setPadding(dp(12), 0, dp(12), 0)
            val icon = context.getDrawable(android.R.drawable.ic_menu_search)?.mutate()
            icon?.setTint(ink)
            icon?.setBounds(0, 0, dp(20), dp(20))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(8)
            setOnClickListener { search() }
        }
        val category = text("", 19, "دسته‌بندی شکلک‌ها").apply {
            background = style.touch(cap, 20)
        }
        fun expand(open: Boolean) {
            query.visibility = if (open) GONE else VISIBLE
            scroller.visibility = if (open) VISIBLE else GONE
        }
        if (emoji) {
            category.setOnClickListener { expand(scroller.visibility != VISIBLE) }
            header.addView(category, LayoutParams(toolbar - dp(6), -1).apply { rightMargin = dp(4) })
            header.addView(query, LayoutParams(0, -1, 1f))
            expand(false)
        }
        header.addView(scroller, LayoutParams(0, -1, 1f))
        for ((index, group) in groups.withIndex()) {
            val chip = text(if (emoji) group.icon else group.title, if (emoji) 19 else 14, group.title)
            chip.setPadding(dp(10), 0, dp(10), 0)
            chip.minimumWidth = dp(42)
            chip.setOnClickListener {
                if (emoji) expand(false)
                list.setSelection(rows.start(index))
            }
            if (hasRecents && index == 0) chip.setOnLongClickListener {
                history.clear()
                symbols(if (emoji) Kind.EMOJI else Kind.TEXT)
                true
            }
            chips.addView(chip, LayoutParams(-2, -1).apply { setMargins(0, dp(2), 0, dp(2)) })
        }
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            private var current = -1
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                val index = rows.sectionAt(first)
                if (current == index) return
                if (current >= 0) selectCategory(chips.getChildAt(current), false)
                current = index
                val tab = chips.getChildAt(index)
                selectCategory(tab, true)
                if (emoji) category.text = groups[index].icon
                if (scroller.width > 0 && (tab.left < scroller.scrollX || tab.right > scroller.scrollX + scroller.width))
                    scroller.smoothScrollTo((tab.left - scroller.width / 2).coerceAtLeast(0), 0)
            }
            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit
        })
    }

    /** Recycle complete rows so even the flags catalogue only lays out the visible symbols. */
    private inner class SymbolRows(
        private val groups: List<KeyboardPanels.SymbolGroup>,
        private val emoji: Boolean,
        private val insert: (String) -> Unit,
        private val showTones: (String) -> Boolean,
    ) : BaseAdapter() {
        private var columns = 0
        private var rowCount = 0
        private val starts = IntArray(groups.size)
        fun start(section: Int) = starts[section]
        fun sectionAt(position: Int) = if (rowCount == 0) 0 else starts.indexOfLast { it <= position }.coerceAtLeast(0)
        fun resize(count: Int): Boolean {
            if (count == columns) return false
            columns = count
            rowCount = 0
            for ((i, group) in groups.withIndex()) {
                starts[i] = rowCount
                rowCount += 1 + (group.values.size + count - 1) / count
            }
            notifyDataSetChanged()
            return true
        }
        override fun getCount() = rowCount
        override fun getItem(position: Int) = groups[sectionAt(position)]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (start(sectionAt(position)) == position) 0 else 1
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val section = sectionAt(position)
            val group = groups[section]
            val line = position - start(section) - 1
            if (line < 0) {
                val heading = convert as? TextView ?: text("", 12).apply {
                    layoutParams = AbsListView.LayoutParams(-1, dp(if (compact) 22 else 26))
                    layoutDirection = UiPrefs.direction
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(dp(8), 0, dp(8), 0)
                    alpha = .78f
                }
                heading.text = tr(group.title)
                heading.contentDescription = tr(group.title)
                return heading
            }
            val row = convert as? LinearLayout ?: strip().apply {
                layoutDirection = UiPrefs.direction
                layoutParams = AbsListView.LayoutParams(-1, dp(if (compact) 36 else if (emoji) 44 else 52))
            }
            if (row.childCount > columns) row.removeViews(columns, row.childCount - columns)
            while (row.childCount < columns) {
                val cell = text("", if (emoji) 28 else 17).apply {
                    textDirection = TEXT_DIRECTION_LTR
                    if (!emoji) setAutoSizeTextTypeUniformWithConfiguration(9, 17, 1, TypedValue.COMPLEX_UNIT_DIP)
                    background = style.touch(Color.TRANSPARENT, 15)
                    setOnClickListener { insert(text.toString()) }
                    if (emoji) setOnLongClickListener { showTones(text.toString()) }
                }
                row.addView(cell, LayoutParams(0, -1, 1f))
            }
            for (i in 0 until columns) {
                val cell = row.getChildAt(i) as TextView
                val value = group.values.getOrNull(line * columns + i)
                cell.visibility = if (value == null) INVISIBLE else VISIBLE
                cell.text = value
                cell.contentDescription = value
            }
            return row
        }
    }

    private fun selectCategory(tab: View, active: Boolean) {
        tab.isSelected = active
        tab.background = style.touch(if (active) accent else Color.TRANSPARENT, 18)
        val tint = if (active) selectedInk else ink
        if (tab is TextView) tab.setTextColor(tint)
        if (tab is ImageView) tab.setColorFilter(tint)
    }

    private fun sendEmoji(value: String, history: MutableList<String> = recent) {
        if (editor.secret || visibility != VISIBLE) return
        if (!editor.privateEditor) {
            history.remove(value)
            history.add(0, value)
            if (history.size > 32) history.removeAt(history.lastIndex)
        }
        press(value)
    }

    /** A local query buffer and a private key callback, independent of the host InputConnection. */
    private fun search() {
        reflow = null
        removeAllViews()
        val inline = compact || measuredHeight in 1..dp(205)
        val header = strip()
        val results = strip()
        val scroller = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(results, android.widget.FrameLayout.LayoutParams(-2, -1))
        }
        val query = text("", 14).apply {
            background = style.shape(cap, 18)
            setPadding(dp(7), 0, dp(7), 0)
            ellipsize = TextUtils.TruncateAt.START
        }
        val message = text("شکلکی پیدا نشد", 12).apply {
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        }
        results.addView(message, LayoutParams(-2, -1))
        val choices = mutableListOf<TextView>()
        var term = ""
        fun update() {
            query.text = term.ifEmpty { tr(if (inline) "جست‌وجو" else "جست‌وجوی شکلک، مثلاً قلب یا گل") }
            query.contentDescription = query.text
            val matches = if (term.isBlank()) KeyboardPanels.icons else KeyboardPanels.search(term)
            message.visibility = if (matches.isEmpty()) VISIBLE else GONE
            while (choices.size < matches.size) {
                val cell = text("", 22).apply {
                    background = style.touch(Color.TRANSPARENT, 18)
                    setOnClickListener { if (header.parent === this@KeyboardExtras) sendEmoji(text.toString()) }
                }
                choices.add(cell)
                results.addView(cell, LayoutParams(dp(42), -1))
            }
            for ((index, cell) in choices.withIndex()) {
                cell.visibility = if (index < matches.size) VISIBLE else GONE
                if (index < matches.size) {
                    cell.text = matches[index]
                    cell.contentDescription = matches[index]
                }
            }
            scroller.scrollTo(0, 0)
        }
        header.tab("‹", "بازگشت به شکلک‌ها", widthDp = 36) { symbols(Kind.EMOJI) }
        header.addView(query, LayoutParams(0, -1, 1f).apply { setMargins(0, dp(3), 0, dp(3)) })
        header.tab("×", "پاک کردن جست‌وجو", widthDp = 32) { term = ""; update() }
        addView(header, LayoutParams(-1, toolbar))
        if (inline) header.addView(scroller, LayoutParams(0, -1, 1.8f))
        else addView(scroller, LayoutParams(-1, toolbar))

        var language = typingLanguage
        var shift = 0
        lateinit var keys: KeyboardGrid
        fun next(direction: Int): Language {
            val all = Language.entries
            return all[(language.ordinal + direction + all.size) % all.size]
        }
        fun layoutKeys() {
            val rows = KeyboardLayout.rows(language, options.skin, KeyPage.LETTERS, shift,
                false, true, android.text.InputType.TYPE_CLASS_TEXT, "↵")
            val bottom = listOf(
                TypingKey("#emoji", "☺", description = "بازگشت به شکلک‌ها"),
                TypingKey("#language", "◎", description = "تغییر زبان جست‌وجو"),
                TypingKey("#space", if (language == Language.ENGLISH) "English" else language.label, 4f),
                TypingKey("#keys", "ABC", 1.4f, description = "بازگشت به حروف"))
            keys.display(rows.dropLast(1) + listOf(bottom), options.skin, darkMode, 42,
                options.flag("haptics"), false)
        }
        keys = KeyboardGrid(context) { code ->
            when (code) {
                "#keys" -> press("#keys")
                "#emoji" -> symbols(Kind.EMOJI)
                "#language", "#languages", "#prevLanguage", "#picker" -> {
                    language = next(if (code == "#prevLanguage") -1 else 1)
                    shift = 0
                    layoutKeys()
                }
                "#shift" -> { shift = 1 - shift; layoutKeys() }
                "#back" -> { term = term.dropLast(1); update() }
                "#space" -> if (term.isNotBlank() && !term.endsWith(' ') && term.length < 36) {
                    term += " "
                    update()
                }
                else -> if (code.length == 1 && code[0].isLetterOrDigit() && term.length < 36) {
                    term += code
                    if (shift != 0) { shift = 0; layoutKeys() }
                    update()
                }
            }
        }
        keys.highContrast = options.flag("contrast")
        keys.languagePreview = { next(it).label }
        addView(keys, LayoutParams(-1, 0, 1f))
        layoutKeys()
        update()
    }

    /** Inflate only visible symbols. No emoji bitmaps are stored by the keyboard. */
    private inner class SymbolAdapter(
        private val entries: List<String>,
        private val kind: Kind,
    ) : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val cell = convert as? TextView ?: text("", if (google) 26 else 23).apply {
                layoutParams = AbsListView.LayoutParams(-1, dp(if (compact) 36 else 43))
                background = style.touch(Color.TRANSPARENT, 15)
                textDirection = TEXT_DIRECTION_LTR
                if (kind != Kind.EMOJI) setAutoSizeTextTypeUniformWithConfiguration(
                    10, if (kind == Kind.TEXT) 16 else 24, 1, TypedValue.COMPLEX_UNIT_DIP)
            }
            val value = entries[position]
            cell.text = value
            cell.contentDescription = value
            return cell
        }
    }
}
