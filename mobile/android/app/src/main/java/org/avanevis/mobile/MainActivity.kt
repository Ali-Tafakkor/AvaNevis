package org.avanevis.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.icu.text.DateFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
class MainActivity : Activity() {
    private enum class Page(val label: String, val icon: MobileIcon) {
        TRANSCRIBE("تبدیل", MobileIcon.QUEUE),
        HISTORY("تاریخچه", MobileIcon.HISTORY),
        SETTINGS("تنظیمات", MobileIcon.SETTINGS)
    }

    private enum class Export(val extension: String, val type: String) {
        MARKDOWN("md", "text/markdown"), PDF("pdf", "application/pdf")
    }

    private data class ResultDetails(
        val id: String,
        val title: String,
        val text: String,
        val partial: Boolean,
        val saved: Transcript?,
        val media: Uri?,
        val canDelete: Boolean,
    )

    private data class ProgressViews(val bar: ProgressBar, val label: TextView)

    private lateinit var style: MobileStyle
    private lateinit var store: AppStore
    private lateinit var toolbar: LinearLayout
    private lateinit var navigator: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private val pageOffsets = mutableMapOf<Page, Int>()
    private val jobProgress = mutableMapOf<String, ProgressViews>()
    private var modelProgress: ProgressViews? = null
    private var wave: AvaWave? = null
    private var mediaPreview: MediaPreview? = null
    private var detailId: String? = null
    private var exportId: String? = null
    private var exportKind: Export? = null
    private var removeListener: (() -> Unit)? = null
    private var lastLayoutState: AppSnapshot? = null
    private var lastResult: ResultDetails? = null
    private var page = Page.TRANSCRIBE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = MobileStyle(this)
        store = AppStore.get(applicationContext)
        page = savedInstanceState?.getString("page")?.let(Page::valueOf) ?: Page.TRANSCRIBE
        detailId = savedInstanceState?.getString("detail")
        exportId = savedInstanceState?.getString("exportId")
        exportKind = savedInstanceState?.getString("exportKind")?.let(Export::valueOf)
        pageOffsets[page] = savedInstanceState?.getInt("pageOffset") ?: 0
        createShell()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }
        render()
        if (savedInstanceState == null) importShare(intent)
    }

    override fun onStart() {
        super.onStart()
        removeListener = store.addListener(::refresh)
        refresh()
    }

    override fun onStop() {
        removeListener?.invoke()
        removeListener = null
        mediaPreview?.pausePlayback()
        if (!isChangingConfigurations && store.snapshot().recording) {
            store.stopRecording(keep = true, transcribe = false)
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importShare(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        outState.putString("detail", detailId)
        outState.putString("exportId", exportId)
        outState.putString("exportKind", exportKind?.name)
        outState.putInt("pageOffset", if (detailId == null) scroll.scrollY else pageOffsets[page] ?: 0)
        super.onSaveInstanceState(outState)
    }

    // Android 13 and newer use the OnBackInvokedDispatcher registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) goBack()
    }

    private fun goBack() {
        when {
            detailId != null -> {
                detailId = null
                render()
            }
            page != Page.TRANSCRIBE -> navigate(Page.TRANSCRIBE)
            else -> finish()
        }
    }

    private fun createShell() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        val root = style.column().apply { setBackgroundColor(MobileColors.background) }
        val body = style.column()
        val maxWidth = minOf(resources.displayMetrics.widthPixels, style.dp(700))
        root.addView(body, LinearLayout.LayoutParams(maxWidth, MATCH).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.setOnApplyWindowInsetsListener { view, insets ->
            val left: Int
            val top: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                left = safe.left
                top = safe.top
                right = safe.right
                bottom = maxOf(safe.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom)
            } else {
                left = insets.systemWindowInsetLeft
                top = insets.systemWindowInsetTop
                right = insets.systemWindowInsetRight
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(left, top, right, bottom)
            val safeWidth = (view.width - left - right).coerceAtLeast(0)
            val columnWidth = minOf(if (safeWidth == 0) resources.displayMetrics.widthPixels - left - right else safeWidth, style.dp(700))
            if (columnWidth > 0 && body.layoutParams.width != columnWidth) {
                body.layoutParams = (body.layoutParams as LinearLayout.LayoutParams).apply { width = columnWidth }
            }
            insets
        }

        toolbar = style.row().apply {
            minimumHeight = style.dp(66)
            setPadding(style.dp(20), style.dp(6), style.dp(20), style.dp(4))
        }
        body.addView(toolbar, LinearLayout.LayoutParams(MATCH, WRAP))

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setOnScrollChangeListener { _, _, _, _, _ -> wave?.invalidate() }
        }
        content = style.column().apply {
            setPadding(style.dp(18), style.dp(12), style.dp(18), style.dp(28))
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH, WRAP))
        body.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        navigator = style.row().apply {
            setPadding(style.dp(12), style.dp(5), style.dp(12), style.dp(7))
            setBackgroundColor(MobileColors.panel)
        }
        body.addView(navigator, LinearLayout.LayoutParams(MATCH, WRAP))
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun importShare(intent: Intent?) {
        intent ?: return
        val uris = runCatching {
            val shared = when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
                Intent.ACTION_SEND_MULTIPLE -> if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                else -> return
            }
            (shared + clipUris(intent.clipData)).filter { it.scheme == "content" }.distinct()
        }.getOrElse {
            toast("فایل اشتراکی قابل خواندن نیست.")
            return
        }
        if (uris.isEmpty()) return
        navigate(Page.TRANSCRIBE)
        store.addMedia(uris)
    }

    private fun clipUris(data: ClipData?): List<Uri> = data?.let { clip ->
        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }.orEmpty()

    private fun navigate(destination: Page) {
        if (destination == page && detailId == null) return
        if (detailId == null) pageOffsets[page] = scroll.scrollY
        detailId = null
        page = destination
        render()
    }

    private fun refresh() {
        val snapshot = store.snapshot()
        detailId?.let { id ->
            if (lastResult != result(snapshot, id)) render(snapshot, keepDetailOffset = true)
            return
        }
        if (detailId == null) pageOffsets[page] = scroll.scrollY
        if (lastLayoutState != layoutState(snapshot)) {
            render(snapshot, keepDetailOffset = true)
        } else {
            syncProgress(snapshot)
        }
    }

    private fun layoutState(snapshot: AppSnapshot): AppSnapshot = snapshot.copy(
        model = snapshot.model.copy(progress = 0),
        queue = snapshot.queue.map { item ->
            if (item.status == JobStatus.PROCESSING) item.copy(progress = 0, text = "") else item
        }
    )

    private fun render(snapshot: AppSnapshot = store.snapshot(), keepDetailOffset: Boolean = false) {
        val details = detailId?.let { result(snapshot, it) }
        if (detailId != null && details == null) detailId = null
        val offset = when {
            details == null -> pageOffsets[page] ?: 0
            keepDetailOffset -> scroll.scrollY
            else -> 0
        }
        jobProgress.clear()
        modelProgress = null
        wave = null
        mediaPreview = null
        lastResult = details
        toolbar.removeAllViews()
        navigator.removeAllViews()
        content.removeAllViews()
        lastLayoutState = layoutState(snapshot)
        if (details != null) {
            toolbar.addView(style.button("بازگشت", ButtonStyle.PLAIN, MobileIcon.BACK) { goBack() })
            navigator.visibility = View.GONE
            drawResult(details)
        } else {
            drawHeader()
            drawNavigation()
            snapshot.error?.let { error ->
                errorMessage(error) { store.clearError() }
                gap(12)
            }
            when (page) {
                Page.TRANSCRIBE -> drawQueue(snapshot)
                Page.HISTORY -> drawHistory(snapshot.history)
                Page.SETTINGS -> drawSettings(snapshot)
            }
        }
        syncProgress(snapshot)
        val expectedPage = page
        val expectedDetail = detailId
        scroll.post {
            if (expectedPage == page && expectedDetail == detailId) scroll.scrollTo(0, offset)
        }
    }

    private fun drawHeader() {
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.avanevis_icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        toolbar.addView(icon, LinearLayout.LayoutParams(style.dp(41), style.dp(41)).apply { marginEnd = style.dp(10) })
        toolbar.addView(style.text("آوانویس", 23, emphasis = true), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (page == Page.TRANSCRIBE) toolbar.addView(style.status("پردازش روی گوشی"))
    }

    private fun drawNavigation() {
        navigator.visibility = View.VISIBLE
        Page.entries.forEach { destination ->
            val selected = destination == page
            val color = if (selected) MobileColors.mint else MobileColors.muted
            val tab = style.button(destination.label, ButtonStyle.PLAIN) { navigate(destination) }.apply {
                setTextColor(color)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, style.glyph(destination.icon, color), null, null)
                compoundDrawablePadding = style.dp(4)
                setPaddingRelative(style.dp(6), style.dp(8), style.dp(6), style.dp(5))
                minHeight = style.dp(58)
                isSelected = selected
                background = style.touch(if (selected) MobileColors.deepGreen else Color.TRANSPARENT, 18)
            }
            navigator.addView(tab, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(4) })
        }
    }

    private fun drawQueue(snapshot: AppSnapshot) {
        drawHero(snapshot)
        gap(23)
        heading("صف تبدیل", if (snapshot.queue.isEmpty()) null else "${fa(snapshot.queue.size)} فایل")
        gap(8)
        if (snapshot.queue.isEmpty()) {
            empty("صف خالی است", "فایل‌های اضافه‌شده و وضعیت تبدیل آن‌ها اینجا نمایش داده می‌شوند.", MobileIcon.FILE)
            return
        }

        val waiting = snapshot.queue.count { it.status == JobStatus.WAITING }
        val importing = snapshot.queue.any { it.status == JobStatus.IMPORTING }
        val controls = style.row()
        if (snapshot.active) {
            controls.addView(
                style.button("توقف تبدیل", ButtonStyle.SECONDARY, MobileIcon.STOP) { stopTranscription() },
                LinearLayout.LayoutParams(0, WRAP, 1f)
            )
        } else if (waiting > 0 || importing) {
            val label = when {
                importing -> "در حال افزودن فایل‌ها"
                !snapshot.model.ready -> "ابتدا مدل آوا را دریافت کنید"
                else -> "شروع تبدیل"
            }
            controls.addView(style.button(label, ButtonStyle.PRIMARY, MobileIcon.PLAY,
                enabled = waiting > 0 && !importing && snapshot.model.ready && !snapshot.model.downloading && !snapshot.recording) { startTranscription() },
                LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        if (!snapshot.active && !importing) {
            controls.addView(style.button("پاک کردن صف", ButtonStyle.PLAIN) {
                confirm("پاک کردن صف", "فایل‌ها از صف حذف می‌شوند. متن‌های ذخیره‌شده در تاریخچه می‌مانند.", "پاک کردن") {
                    store.clearQueue()
                }
            })
        }
        if (controls.childCount > 0) {
            add(controls)
            gap(8)
        }
        snapshot.queue.forEachIndexed { index, item ->
            drawQueueItem(item, index, snapshot.queue, snapshot.active)
            gap(8)
        }
    }

    private fun drawHero(snapshot: AppSnapshot) {
        val hero = style.column().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(MobileColors.green, MobileColors.panel)).apply {
                cornerRadius = style.dp(25).toFloat()
                setStroke(style.dp(1), MobileColors.border)
            }
            clipToOutline = true
        }
        val intro = style.column().apply { setPadding(style.dp(17), style.dp(15), style.dp(17), 0) }
        val headline = style.text("صدا به متن", 30, emphasis = true).apply { markHeading() }
        intro.addView(headline)
        intro.addView(style.text("تبدیل فایل صوتی و ویدیویی با مدل آوا", 14, MobileColors.muted))
        hero.addView(intro)

        val art = AvaWave(this)
        wave = art
        hero.addView(art, LinearLayout.LayoutParams(MATCH, style.dp(71)))

        val actions = style.column().apply { setPadding(style.dp(14), 0, style.dp(14), style.dp(14)) }
        if (!snapshot.model.ready) {
            if (snapshot.model.downloading) {
                modelProgress = progress(actions, "دریافت مدل آوا", snapshot.model.progress)
                actions.addView(style.button("لغو دریافت مدل", ButtonStyle.PLAIN) { store.cancelDownload() })
            } else {
                actions.addView(style.button("دریافت مدل آوا", ButtonStyle.PRIMARY, MobileIcon.DOWN,
                    enabled = !snapshot.active && !snapshot.recording) { store.downloadModel() },
                    LinearLayout.LayoutParams(MATCH, WRAP))
            }
            snapshot.model.error?.let { actions.addView(style.text(it, 13, MobileColors.warning)) }
            with(style) { actions.space(9) }
        }
        val input = style.row()
        input.addView(style.button("انتخاب فایل", if (snapshot.model.ready) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
            MobileIcon.ADD, enabled = !snapshot.recording) { chooseFiles() },
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(8) })
        if (snapshot.recording) {
            input.addView(style.button("پایان ضبط", ButtonStyle.SECONDARY, MobileIcon.STOP) {
                store.stopRecording(true)
                requestNotificationsForActiveWork()
            },
                LinearLayout.LayoutParams(0, WRAP, 1f))
        } else {
            input.addView(style.button("ضبط صدا", ButtonStyle.SECONDARY, MobileIcon.MIC, enabled = !snapshot.active) {
                requestRecording()
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        actions.addView(input)
        if (snapshot.recording) {
            actions.addView(style.text("در حال ضبط میکروفون", 14, MobileColors.mint, true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            actions.addView(style.text("با خروج از برنامه، ضبط فعلی در صف ذخیره می‌شود.", 13, MobileColors.muted))
            actions.addView(style.button("لغو ضبط", ButtonStyle.PLAIN) {
                confirm("لغو ضبط", "صدای این ضبط ذخیره نمی‌شود.", "لغو ضبط") { store.stopRecording(false) }
            })
        }
        actions.addView(style.button("زبان تبدیل   ·   ${snapshot.language.label}", ButtonStyle.PLAIN,
            enabled = !snapshot.active && !snapshot.recording && !snapshot.model.downloading) { chooseLanguage(snapshot.language) })
        hero.addView(actions)
        add(hero)
    }

    private fun chooseLanguage(current: Language) {
        val languages = Language.entries
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle("زبان تبدیل"))
            .setSingleChoiceItems(dialogChoices(languages.map(Language::label), true), languages.indexOf(current)) { box, index ->
                store.setLanguage(languages[index])
                box.dismiss()
            }
            .setNegativeButton("بستن", null)
            .create()
        showDialog(dialog)
    }

    private fun drawQueueItem(item: QueueItem, index: Int, queue: List<QueueItem>, active: Boolean) {
        val card = style.card()
        val top = style.row()
        val title = style.text(item.title, 15, emphasis = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        top.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        val status = when (item.status) {
            JobStatus.IMPORTING -> "در حال افزودن"
            JobStatus.WAITING -> "در انتظار"
            JobStatus.PROCESSING -> "در حال تبدیل"
            JobStatus.COMPLETE -> "تکمیل شد"
            JobStatus.PARTIAL -> "ناتمام"
            JobStatus.FAILED -> "ناموفق"
        }
        top.addView(style.status(status, if (item.status == JobStatus.FAILED) MobileColors.warning else MobileColors.mint),
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = style.dp(7) })
        card.addView(top)
        item.error?.let { card.addView(style.text(it, 13, MobileColors.warning)) }
        if (item.status == JobStatus.PROCESSING) {
            jobProgress[item.id] = progress(card, "پیشرفت تبدیل", item.progress)
        } else if (item.status != JobStatus.IMPORTING) {
            val controls = style.row()
            if (item.text.isNotBlank()) {
                controls.addView(style.button("مشاهدهٔ متن", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(item.id) })
            } else if (item.status == JobStatus.WAITING) {
                val hasPrior = !active && queue.getOrNull(index - 1)?.status == JobStatus.WAITING
                val hasNext = !active && queue.getOrNull(index + 1)?.status == JobStatus.WAITING
                controls.addView(style.iconButton(MobileIcon.UP, "جابه‌جایی ${item.title} به بالا", hasPrior) { store.move(item.id, -1) })
                controls.addView(style.iconButton(MobileIcon.DOWN, "جابه‌جایی ${item.title} به پایین", hasNext) { store.move(item.id, 1) })
            }
            controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            if (!active) controls.addView(style.iconButton(MobileIcon.DELETE, "حذف ${item.title} از صف") { store.remove(item.id) })
            card.addView(controls, LinearLayout.LayoutParams(MATCH, WRAP))
            if (!active && item.source != null && item.status in setOf(JobStatus.FAILED, JobStatus.PARTIAL)) {
                card.addView(style.button("تبدیل دوباره", ButtonStyle.PLAIN) { store.retry(item.id) })
            }
        }
        add(card)
    }

    private fun syncProgress(snapshot: AppSnapshot) {
        modelProgress?.let { updateProgress(it, snapshot.model.progress) }
        for (item in snapshot.queue) jobProgress[item.id]?.let { updateProgress(it, item.progress) }
        wave?.let { it.processing = snapshot.active || snapshot.recording }
    }

    private fun progress(parent: LinearLayout, name: String, value: Int): ProgressViews {
        val group = style.row()
        group.addView(style.text(name, 13, MobileColors.muted), LinearLayout.LayoutParams(0, WRAP, 1f))
        val label = style.text("", 13, MobileColors.muted, true)
        group.addView(label)
        parent.addView(group, LinearLayout.LayoutParams(MATCH, WRAP))
        val indicator = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(MobileColors.mint)
            progressBackgroundTintList = ColorStateList.valueOf(MobileColors.border)
            contentDescription = name
        }
        parent.addView(indicator, LinearLayout.LayoutParams(MATCH, style.dp(7)).apply { topMargin = style.dp(5) })
        return ProgressViews(indicator, label).also { updateProgress(it, value) }
    }

    private fun updateProgress(views: ProgressViews, value: Int) {
        val progress = value.coerceIn(0, 100)
        if (views.bar.progress != progress) views.bar.progress = progress
        val label = "${fa(progress)}٪"
        if (views.label.text != label) views.label.text = label
    }

    private fun drawHistory(history: List<Transcript>) {
        heading("تاریخچه", "${fa(history.size)} متن")
        gap(10)
        if (history.isEmpty()) {
            empty("هنوز متنی ذخیره نشده است", "نتیجهٔ کامل یا بخش آمادهٔ تبدیل ناتمام، خودکار اینجا ذخیره می‌شود.", MobileIcon.HISTORY)
            return
        }
        for (record in history.sortedByDescending(Transcript::createdAt)) {
            val card = style.card()
            val title = style.text(record.title, 17, emphasis = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(title)
            val meta = style.row()
            meta.addView(style.text(date(record.createdAt), 13, MobileColors.muted), LinearLayout.LayoutParams(0, WRAP, 1f))
            if (record.partial) meta.addView(style.status("متن ناتمام", MobileColors.warning))
            card.addView(meta)
            card.addView(style.text(record.text, 14, MobileColors.muted).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(style.button("مشاهدهٔ متن", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(record.id) })
            add(card)
            gap(9)
        }
    }

    private fun drawSettings(snapshot: AppSnapshot) {
        heading("تنظیمات")
        gap(10)
        val model = style.card()
        val top = style.row()
        top.addView(style.text("مدل آوا", 19, emphasis = true), LinearLayout.LayoutParams(0, WRAP, 1f))
        top.addView(style.status(if (snapshot.model.ready) "آماده" else "نیاز به دریافت"))
        model.addView(top)
        model.addView(style.text("زبان تبدیل", 14, MobileColors.muted))
        val languages = style.row()
        for (language in Language.entries) {
            val selected = language == snapshot.language
            val button = style.button(language.label, if (selected) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
                enabled = !snapshot.active && !snapshot.recording && !snapshot.model.downloading) { store.setLanguage(language) }
            button.isSelected = selected
            languages.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(4) })
        }
        model.addView(languages)
        with(style) { model.space(10) }
        when {
            snapshot.model.downloading -> {
                modelProgress = progress(model, "دریافت مدل آوا", snapshot.model.progress)
                model.addView(style.button("لغو دریافت مدل", ButtonStyle.PLAIN) { store.cancelDownload() })
            }
            !snapshot.model.ready -> model.addView(style.button("دریافت مدل آوا", ButtonStyle.SECONDARY, MobileIcon.DOWN,
                enabled = !snapshot.active && !snapshot.recording) { store.downloadModel() })
        }
        snapshot.model.error?.let { model.addView(style.text(it, 13, MobileColors.warning)) }
        with(style) { model.space(8) }
        model.addView(style.text("تنظیم خودکار", 15, emphasis = true))
        model.addView(style.text("آوانویس سرعت و دقت تبدیل را بر اساس توان گوشی و حافظهٔ در دسترس تنظیم می‌کند.",
            14, MobileColors.muted))
        add(model)
        gap(12)

        val privacy = style.card()
        privacy.addView(style.text("حریم خصوصی", 18, emphasis = true))
        privacy.addView(style.text("بعد از دریافت مدل، تبدیل و ذخیرهٔ تاریخچه روی همین گوشی انجام می‌شود. فایل صوتی و متن برای پردازش به اینترنت ارسال نمی‌شوند.",
            14, MobileColors.muted))
        add(privacy)
        gap(12)

        val about = style.card()
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        about.addView(style.text("دربارهٔ آوانویس", 18, emphasis = true))
        about.addView(style.text("نسخهٔ ${fa(version)} اندروید", 14, MobileColors.muted))
        about.addView(style.button("راهنمای استفاده", ButtonStyle.PLAIN) { showGuide() })
        about.addView(style.button("کد منبع در گیت‌هاب", ButtonStyle.PLAIN) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Ali-Tafakkor/AvaNevis")))
        })
        add(about)
    }

    private fun openResult(id: String) {
        pageOffsets[page] = scroll.scrollY
        detailId = id
        render()
    }

    private fun result(snapshot: AppSnapshot, id: String): ResultDetails? {
        val record = snapshot.history.firstOrNull { it.id == id }
        val item = snapshot.queue.firstOrNull { it.id == id }
        if (record != null) {
            return ResultDetails(id, record.title, record.text, record.partial, record, item?.source, !snapshot.active || item == null)
        }
        if (item == null || item.text.isBlank()) return null
        return ResultDetails(id, item.title, item.text, item.status != JobStatus.COMPLETE, null, item.source, false)
    }

    private fun drawResult(result: ResultDetails) {
        heading("متن تبدیل‌شده")
        gap(7)
        val card = style.card()
        card.addView(style.text(result.title, 18, emphasis = true))
        val metadata = style.row()
        metadata.addView(style.text(result.saved?.let { "${it.language.label}   ·   ${date(it.createdAt)}" }.orEmpty(),
            13, MobileColors.muted), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (result.partial) metadata.addView(style.status("متن ناتمام", MobileColors.warning))
        card.addView(metadata)
        with(style) { card.space(12) }
        val topActions = style.row()
        addAction(topActions, "کپی متن", MobileIcon.COPY) { copy(result.text) }
        addAction(topActions, "اشتراک‌گذاری", MobileIcon.SHARE) { share(result) }
        card.addView(topActions)
        with(style) { card.space(7) }
        val more = style.row()
        addAction(more, "خروجی فایل", MobileIcon.DOWN) { chooseExport(result) }
        if (result.saved != null) addAction(more, "ویرایش متن", MobileIcon.EDIT) { editResult(result.saved) }
        card.addView(more)
        add(card)
        gap(12)
        result.media?.let { uri ->
            val preview = MediaPreview(this, uri, style)
            mediaPreview = preview
            add(preview)
            gap(12)
        }
        val transcript = style.card()
        transcript.addView(style.text(result.text, 17).apply {
            if (result.saved?.language == Language.ENGLISH) gravity = Gravity.LEFT or Gravity.TOP
            setTextIsSelectable(true)
            setLineSpacing(style.dp(6).toFloat(), 1f)
        })
        add(transcript)
        if (result.canDelete) {
            gap(10)
            add(style.button("حذف از تاریخچه", ButtonStyle.PLAIN, MobileIcon.DELETE) {
                confirm("حذف متن", "این نتیجه از تاریخچه حذف می‌شود.", "حذف") {
                    store.deleteTranscript(result.id)
                    goBack()
                }
            })
        }
    }

    private fun addAction(group: LinearLayout, label: String, icon: MobileIcon, action: () -> Unit) {
        group.addView(style.button(label, ButtonStyle.SECONDARY, icon, onClick = action),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
    }

    private fun editResult(record: Transcript) {
        val entry = EditText(this).apply {
            typeface = style.face()
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setTextColor(MobileColors.text)
            setTextSize(16f)
            gravity = if (record.language == Language.ENGLISH) Gravity.TOP or Gravity.LEFT else Gravity.TOP or Gravity.RIGHT
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4
            maxLines = 11
            setText(record.text)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            background = style.shape(MobileColors.raised, 12, MobileColors.border)
        }
        val body = style.column().apply {
            setPadding(style.dp(20), style.dp(4), style.dp(20), style.dp(2))
            addView(entry, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle("ویرایش متن"))
            .setView(body)
            .setPositiveButton("ذخیره", null)
            .setNegativeButton("لغو", null)
            .create()
        showDialog(dialog)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = entry.text.toString()
            if (text.isBlank()) {
                entry.error = "متن نمی‌تواند خالی باشد."
            } else {
                store.updateTranscript(record.id, text)
                dialog.dismiss()
            }
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("آوانویس", text))
        if (Build.VERSION.SDK_INT <= 32) toast("متن کپی شد.")
    }

    private fun share(result: ResultDetails) {
        launch(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, result.title)
            putExtra(Intent.EXTRA_TEXT, result.text)
        }, "اشتراک‌گذاری متن"))
    }

    private fun chooseExport(result: ResultDetails) {
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle("قالب خروجی"))
            .setAdapter(dialogChoices(listOf("PDF", "Markdown"), false)) { _, item ->
                exportId = result.id
                exportKind = if (item == 0) Export.PDF else Export.MARKDOWN
                val kind = requireNotNull(exportKind)
                val filename = result.title.substringBeforeLast('.', result.title)
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_").take(110).ifBlank { "آوانویس" }
                launchForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = kind.type
                    putExtra(Intent.EXTRA_TITLE, "${filename}.${kind.extension}")
                }, WRITE_DOCUMENT)
            }
            .setNegativeButton("بستن", null)
            .create()
        showDialog(dialog)
    }

    private fun saveExport(uri: Uri, kind: Export, result: ResultDetails) {
        val context = applicationContext
        EXPORTS.execute {
            val saved = runCatching {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                    when (kind) {
                        Export.MARKDOWN -> stream.write(result.text.toByteArray(Charsets.UTF_8))
                        Export.PDF -> TranscriptPdf.write(context, stream, result.title, result.text)
                    }
                }
            }.isSuccess
            runOnUiThread {
                if (!isDestroyed) toast(if (saved) "فایل خروجی ذخیره شد." else "ذخیرهٔ فایل خروجی انجام نشد.")
            }
        }
    }

    private fun chooseFiles() = launchForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        type = "*/*"
        addCategory(Intent.CATEGORY_OPENABLE)
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }, PICK_MEDIA)

    private fun showGuide() {
        val instructions = listOf(
            "آماده‌سازی مدل" to "زبان را انتخاب کنید و بستهٔ آوا را بگیرید. فارسی و انگلیسی از یک بسته استفاده می‌کنند و عربی جداگانه دریافت می‌شود.",
            "تبدیل فایل" to "یک یا چند فایل انتخاب کنید یا آن‌ها را از برنامه‌ای دیگر با آوانویس به اشتراک بگذارید. در صف می‌توانید ترتیب فایل‌های در انتظار را عوض کنید.",
            "ضبط میکروفون" to "پس از ضبط، صدا به صف اضافه می‌شود. در صورت آماده‌بودن مدل، «پایان ضبط» تبدیل را هم شروع می‌کند.",
            "تاریخچه و خروجی" to "نتیجهٔ کامل و متن آماده‌شده پس از توقف تبدیل در تاریخچه می‌مانند. متن را می‌توانید ویرایش یا کپی کنید و به PDF یا Markdown بگیرید."
        )
        val body = style.column().apply {
            setPadding(style.dp(23), 0, style.dp(23), style.dp(12))
            for ((title, message) in instructions) {
                addView(style.text(title, 15, emphasis = true).apply { markHeading() })
                addView(style.text(message, 14, MobileColors.muted))
                with(style) { space(12) }
            }
        }
        val container = ScrollView(this).apply { addView(body) }
        showDialog(AlertDialog.Builder(this).setCustomTitle(dialogTitle("راهنمای استفاده"))
            .setView(container).setPositiveButton("بستن", null).create())
    }

    private fun requestRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            store.startRecording()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO)
        }
    }

    private fun startTranscription() {
        store.start()
        requestNotificationsForActiveWork()
    }

    private fun requestNotificationsForActiveWork() {
        if (!store.snapshot().active) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val flags = getPreferences(MODE_PRIVATE)
            if (!flags.getBoolean("askedNotifications", false)) {
                flags.edit().putBoolean("askedNotifications", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), SHOW_STATUS)
            }
        }
    }

    private fun stopTranscription() = confirm("توقف تبدیل", "اگر متنی آماده شده باشد، در تاریخچه به‌عنوان متن ناتمام ذخیره می‌شود.", "توقف") {
        store.cancel()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == RECORD_AUDIO) {
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) store.startRecording()
            else toast("برای ضبط صدا، دسترسی میکروفون لازم است.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            PICK_MEDIA -> if (resultCode == RESULT_OK && data != null) {
                store.addMedia((clipUris(data.clipData) + listOfNotNull(data.data)).distinct())
            }
            WRITE_DOCUMENT -> {
                val id = exportId
                val kind = exportKind
                exportId = null
                exportKind = null
                val uri = data?.data
                if (resultCode == RESULT_OK && id != null && kind != null && uri != null) {
                    val transcript = result(store.snapshot(), id)
                    if (transcript == null) toast("متن برای خروجی در دسترس نیست.") else saveExport(uri, kind, transcript)
                }
            }
        }
    }

    private fun launch(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast("برنامه‌ای برای باز کردن این درخواست پیدا نشد.")
        }
    }

    private fun launchForResult(intent: Intent, request: Int) {
        try {
            startActivityForResult(intent, request)
        } catch (_: ActivityNotFoundException) {
            toast("مدیریت فایل روی این گوشی در دسترس نیست.")
        }
    }

    private fun dialogTitle(title: String): TextView = style.text(title, 20, emphasis = true).apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(style.dp(23), style.dp(16), style.dp(23), style.dp(9))
    }

    private fun dialogChoices(labels: List<String>, checkable: Boolean): ArrayAdapter<String> {
        val layout = if (checkable) android.R.layout.select_dialog_singlechoice else android.R.layout.select_dialog_item
        return object : ArrayAdapter<String>(this, layout, android.R.id.text1, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent)
                row.findViewById<TextView>(android.R.id.text1).typeface = style.face()
                return row
            }
        }
    }

    private fun confirm(title: String, message: String, action: String, onConfirm: () -> Unit) {
        val body = style.text(message, 15, MobileColors.muted).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(style.dp(23), style.dp(2), style.dp(23), style.dp(12))
        }
        showDialog(AlertDialog.Builder(this)
            .setCustomTitle(dialogTitle(title))
            .setView(body)
            .setPositiveButton(action) { _, _ -> onConfirm() }
            .setNegativeButton("بازگشت", null)
            .create())
    }

    private fun showDialog(dialog: AlertDialog) {
        dialog.show()
        dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        for (button in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
            dialog.getButton(button)?.typeface = style.face(true)
        }
    }

    private fun errorMessage(message: String, dismiss: () -> Unit) {
        val box = style.card()
        box.addView(style.text(message, 14, MobileColors.warning).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        box.addView(style.button("بستن پیام", ButtonStyle.PLAIN, onClick = dismiss))
        add(box)
    }

    private fun empty(title: String, message: String, icon: MobileIcon) {
        val card = style.card()
        val image = ImageView(this).apply {
            setImageDrawable(style.glyph(icon, MobileColors.mint, 26))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(image, LinearLayout.LayoutParams(style.dp(29), style.dp(29)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        with(style) { card.space(7) }
        card.addView(style.text(title, 17, emphasis = true).apply { gravity = Gravity.CENTER })
        card.addView(style.text(message, 14, MobileColors.muted).apply { gravity = Gravity.CENTER })
        add(card)
    }

    private fun heading(title: String, counter: String? = null) {
        val row = style.row()
        row.addView(style.text(title, 22, emphasis = true).apply { markHeading() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        counter?.let { row.addView(style.text(it, 13, MobileColors.muted)) }
        add(row)
    }

    private fun add(view: View) = content.addView(view, LinearLayout.LayoutParams(MATCH, WRAP))
    private fun gap(height: Int) = with(style) { content.space(height) }

    private fun View.markHeading() {
        if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    private fun date(time: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT,
        Locale.forLanguageTag("fa-IR-u-ca-persian")).format(Date(time))

    private fun fa(value: Any): String = value.toString().map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private companion object {
        val EXPORTS = Executors.newSingleThreadExecutor()
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val PICK_MEDIA = 221
        const val WRITE_DOCUMENT = 222
        const val RECORD_AUDIO = 223
        const val SHOW_STATUS = 224
    }
}
