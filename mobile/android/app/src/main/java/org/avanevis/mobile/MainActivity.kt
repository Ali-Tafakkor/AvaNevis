package org.avanevis.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.icu.text.DateFormat
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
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
        SETTINGS("تنظیمات", MobileIcon.SETTINGS),
        UPDATES("به‌روزرسانی", MobileIcon.DOWN)
    }

    private enum class Export(val label: String, val extension: String, val type: String) {
        PDF("PDF", "pdf", "application/pdf"), MARKDOWN("Markdown", "md", "text/markdown"),
        WORD("Word", "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    }

    private enum class InputGuide(val title: String, val icon: MobileIcon, val explanation: String) {
        FILE("انتخاب فایل", MobileIcon.ADD,
            "یک یا چند فایل صوتی یا ویدیویی را انتخاب کنید. فایل‌ها به صف اضافه می‌شوند. برای تبدیل روی گوشی، «شروع تبدیل» را بزنید."),
        SYSTEM("ضبط سیستم", MobileIcon.SPEAKER,
            "صدای در حال پخش را از برنامه‌های سازگار همان لحظه به متن تبدیل کنید. از داخل آوانویس یا اعلان می‌توانید ضبط را پایان دهید و ذخیره کنید."),
        MICROPHONE("ضبط میکروفون", MobileIcon.MIC,
            "با میکروفون گوشی صدا بگیرید. پس از «پایان ضبط»، نام دلخواه را وارد کنید و «ذخیره و تبدیل» را بزنید."),
        LIVE("تبدیل در لحظه", MobileIcon.MIC,
            "حرف بزنید تا متن آن را هم‌زمان ببینید. می‌توانید ضبط را موقتاً متوقف کنید یا با «اتمام و ذخیره»، صدا و متن را در تاریخچه نگه دارید."),
    }

    private data class ResultDetails(
        val id: String,
        val title: String,
        val text: String,
        val partial: Boolean,
        val saved: Transcript?,
        val media: Uri?,
        val canDelete: Boolean,
        val separated: Boolean = false,
    )

    private data class ProgressViews(val bar: ProgressBar, val label: TextView)

    private lateinit var style: MobileStyle
    private lateinit var store: AppStore
    private lateinit var updater: AndroidUpdates
    private lateinit var toolbar: LinearLayout
    private lateinit var navigator: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private val pageOffsets = mutableMapOf<Page, Int>()
    private val jobProgress = mutableMapOf<String, ProgressViews>()
    private var modelProgress: ProgressViews? = null
    private var updateProgress: ProgressViews? = null
    private var updateBarStage: AndroidUpdates.Stage? = null
    private var liveText: LiveTranscriptView? = null
    private var liveCard: LinearLayout? = null
    private var liveScrollId: String? = null
    private var liveScrollPosition: Int? = null
    private var revealedLiveId: String? = null
    private var mediaPreview: MediaPreview? = null
    private var detailId: String? = null
    private var exportId: String? = null
    private var exportKind: Export? = null
    private var exportConversation = false
    private var conversationShown = true
    private var conversationPage = 0
    private var conversationFilter = -3
    private var removeListener: (() -> Unit)? = null
    private var removeUpdateListener: (() -> Unit)? = null
    private var resumed = false
    private var pendingKeyboardEnable = false
    private var audioExportUri: Uri? = null
    private var preparingAudio = false
    private var activeDialog: MobileDialog? = null
    private var projectionMicrophone: Boolean? = null
    private var selectingHistory = false
    private val selectedHistory = linkedSetOf<String>()
    private var lastLayoutState: AppSnapshot? = null
    private var lastResult: ResultDetails? = null
    private var page = Page.TRANSCRIBE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = MobileStyle(this)
        store = AppStore.get(applicationContext)
        updater = AndroidUpdates.get(applicationContext)
        page = savedInstanceState?.getString("page")?.let(Page::valueOf) ?: Page.TRANSCRIBE
        detailId = savedInstanceState?.getString("detail")
        exportId = savedInstanceState?.getString("exportId")
        exportKind = savedInstanceState?.getString("exportKind")?.let(Export::valueOf)
        exportConversation = savedInstanceState?.getBoolean("exportConversation") == true
        conversationShown = savedInstanceState?.getBoolean("conversationShown", true) ?: true
        conversationPage = savedInstanceState?.getInt("conversationPage") ?: 0
        conversationFilter = savedInstanceState?.getInt("conversationFilter", -3) ?: -3
        audioExportUri = savedInstanceState?.getString("audioExportUri")?.let(Uri::parse)
        projectionMicrophone = savedInstanceState?.takeIf { it.containsKey("projectionMicrophone") }
            ?.getBoolean("projectionMicrophone")
        selectingHistory = savedInstanceState?.getBoolean("selectingHistory") == true
        savedInstanceState?.getStringArrayList("selectedHistory")?.let(selectedHistory::addAll)
        liveScrollId = savedInstanceState?.getString("liveScrollId")
        liveScrollPosition = savedInstanceState?.getInt("liveScrollPosition", -1)?.takeIf { it >= 0 }
        revealedLiveId = savedInstanceState?.getString("revealedLiveId")
        pageOffsets[page] = savedInstanceState?.getInt("pageOffset") ?: 0
        pendingKeyboardEnable = savedInstanceState?.getBoolean("pendingKeyboardEnable") == true
        if (savedInstanceState == null && intent.action == VoiceKeyboard.SETUP) page = Page.SETTINGS
        createShell()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }
        render()
        if (savedInstanceState == null) importShare(intent)
        val info = packageManager.getPackageInfo(packageName, 0)
        val settings = getPreferences(MODE_PRIVATE)
        val build = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (info.lastUpdateTime > info.firstInstallTime && settings.getLong("seenBuild", -1L) != build) {
            showWhatsNew()
            settings.edit().putLong("seenBuild", build).apply()
        }
    }

    override fun onStart() {
        super.onStart()
        removeListener = store.addListener(::refresh)
        removeUpdateListener = updater.addListener(::refreshUpdate)
        refresh()
        updater.check()
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        if (pendingKeyboardEnable) {
            pendingKeyboardEnable = false
            if (voiceEnabled() && microphoneGranted()) setVoiceActive(true)
            else toast("فعال‌سازی کامل نشد. تایپ صوتی خاموش است.")
        } else if (page == Page.SETTINGS && detailId == null) {
            pageOffsets[page] = scroll.scrollY
            render()
        }
        showInstallerConfirmation()
        maybeNameRecording()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        removeListener?.invoke()
        removeListener = null
        removeUpdateListener?.invoke()
        removeUpdateListener = null
        mediaPreview?.pausePlayback()
        super.onStop()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when (intent.action) {
            CaptureService.OPEN -> navigate(Page.TRANSCRIBE)
            VoiceKeyboard.SETUP -> navigate(Page.SETTINGS)
        }
        importShare(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        saveLiveScroll()
        outState.putString("page", page.name)
        outState.putString("detail", detailId)
        outState.putString("exportId", exportId)
        outState.putString("exportKind", exportKind?.name)
        outState.putBoolean("exportConversation", exportConversation)
        outState.putBoolean("conversationShown", conversationShown)
        outState.putInt("conversationPage", conversationPage)
        outState.putInt("conversationFilter", conversationFilter)
        outState.putString("audioExportUri", audioExportUri?.toString())
        projectionMicrophone?.let { outState.putBoolean("projectionMicrophone", it) }
        outState.putBoolean("selectingHistory", selectingHistory)
        outState.putStringArrayList("selectedHistory", ArrayList(selectedHistory))
        outState.putString("liveScrollId", liveScrollId)
        outState.putInt("liveScrollPosition", liveScrollPosition ?: -1)
        outState.putString("revealedLiveId", revealedLiveId)
        outState.putBoolean("pendingKeyboardEnable", pendingKeyboardEnable)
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
            page == Page.UPDATES -> navigate(Page.SETTINGS)
            page == Page.HISTORY && selectingHistory -> finishHistorySelection()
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
        maybeNameRecording()
        detailId?.let { id ->
            if (lastResult != result(snapshot, id)) render(snapshot, keepDetailOffset = true)
            return
        }
        val newError = snapshot.error != null && snapshot.error != lastLayoutState?.error
        pageOffsets[page] = if (newError) 0 else scroll.scrollY
        if (lastLayoutState != layoutState(snapshot)) {
            render(snapshot, keepDetailOffset = true)
        } else {
            syncProgress(snapshot)
        }
    }

    private fun layoutState(snapshot: AppSnapshot): AppSnapshot = snapshot.copy(
        model = snapshot.model.copy(progress = 0),
        live = snapshot.live?.copy(text = ""),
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
        updateProgress = null
        updateBarStage = null
        saveLiveScroll()
        liveText = null
        liveCard = null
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
            if (page == Page.UPDATES) {
                toolbar.addView(style.button("بازگشت به تنظیمات", ButtonStyle.PLAIN, MobileIcon.BACK) { goBack() })
                navigator.visibility = View.GONE
            } else {
                drawHeader()
                drawNavigation()
            }
            snapshot.error?.let { error ->
                errorMessage(error) { store.clearError() }
                gap(12)
            }
            when (page) {
                Page.TRANSCRIBE -> drawQueue(snapshot)
                Page.HISTORY -> drawHistory(snapshot)
                Page.SETTINGS -> drawSettings(snapshot)
                Page.UPDATES -> drawUpdates(snapshot)
            }
        }
        syncProgress(snapshot)
        val expectedPage = page
        val expectedDetail = detailId
        val reveal = liveCard?.takeIf { snapshot.live != null && revealedLiveId != snapshot.live.id }
        if (reveal != null) revealedLiveId = snapshot.live?.id
        scroll.post {
            if (expectedPage == page && expectedDetail == detailId) {
                scroll.scrollTo(0, offset)
                if (reveal != null && reveal === liveCard) scroll.smoothScrollTo(0, (reveal.top - style.dp(8)).coerceAtLeast(0))
            }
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
        Page.entries.filter { it != Page.UPDATES }.forEach { destination ->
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
        updater.state.release?.let { release ->
            val banner = style.card()
            banner.addView(style.text("نسخهٔ ${fa(release.version)} آوانویس آماده است", 16, emphasis = true))
            val download = updater.state.stage == AndroidUpdates.Stage.IDLE && !updater.state.checking
            banner.addView(style.button(if (download) "دانلود به‌روزرسانی" else "مشاهدهٔ به‌روزرسانی",
                ButtonStyle.SECONDARY, MobileIcon.DOWN) {
                navigate(Page.UPDATES)
                if (download) updater.download()
            })
            add(banner)
            gap(10)
        }
        drawHero(snapshot)
        drawLiveTranscript(snapshot.live, snapshot.liveResult)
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
                enabled = waiting > 0 && !importing && snapshot.model.ready && !snapshot.model.downloading && !snapshot.recording &&
                    snapshot.live == null && !snapshot.dictating && snapshot.speakers.installing == null) { startTranscription() },
                LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        if (!snapshot.active && !snapshot.dictating && snapshot.speakers.installing == null && !importing) {
            controls.addView(style.button("پاک کردن صف", ButtonStyle.PLAIN) {
                confirm("پاک کردن صف", "فایل‌ها از صف حذف می‌شوند. متن‌های ذخیره‌شده در تاریخچه می‌مانند.", "پاک کردن", destructive = true) {
                    store.clearQueue()
                }
            })
        }
        if (controls.childCount > 0) {
            add(controls)
            gap(8)
        }
        val saved = snapshot.history.associateBy(Transcript::id)
        val speakerDefault = snapshot.speakers.enabled.takeIf { snapshot.language == Language.PERSIAN && snapshot.speakers.ready }
        if (snapshot.language == Language.PERSIAN && !snapshot.speakers.ready && !snapshot.active &&
            snapshot.queue.any { it.status == JobStatus.WAITING && it.supportsSpeakerSeparation }) {
            add(style.button("آماده‌سازی مدل تفکیک گویندگان", ButtonStyle.PLAIN, MobileIcon.SETTINGS) { navigate(Page.SETTINGS) })
            gap(8)
        }
        snapshot.queue.forEachIndexed { index, item ->
            drawQueueItem(item, saved[item.id], index, snapshot.queue, snapshot.active,
                snapshot.speakerProgress?.takeIf { it.id == item.id }, speakerDefault)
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

        hero.addView(AvaWave(this), LinearLayout.LayoutParams(MATCH, style.dp(71)))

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
        fun inputRow(right: Button, left: Button) {
            val row = style.row()
            row.addView(right, LinearLayout.LayoutParams(0, MATCH, 1f).apply { marginEnd = style.dp(12) })
            row.addView(left, LinearLayout.LayoutParams(0, MATCH, 1f))
            actions.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val capturing = snapshot.recording || snapshot.live != null
        val idle = !capturing && !snapshot.active && !snapshot.dictating && !snapshot.model.downloading &&
            snapshot.speakers.installing == null
        val select = style.button("انتخاب فایل", if (snapshot.model.ready) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
            MobileIcon.ADD, enabled = !capturing) { guideInput(InputGuide.FILE, ::chooseFiles) }
        val system = if (snapshot.live?.kind == InputKind.SYSTEM) {
            style.button("پایان ضبط سیستم", ButtonStyle.SECONDARY, MobileIcon.STOP, enabled = !snapshot.live.finishing) {
                store.finishLive(save = true, askForNames = true)
            }
        } else {
            style.button("ضبط سیستم", ButtonStyle.SECONDARY, MobileIcon.SPEAKER, enabled = idle) { chooseSystemAudio() }
        }
        inputRow(select, system)
        with(style) { actions.space(11) }
        val live = style.button("تبدیل در لحظه", ButtonStyle.SECONDARY, MobileIcon.MIC,
            enabled = idle && snapshot.model.ready) { guideInput(InputGuide.LIVE) { requestRecording(live = true) } }
        val microphone = if (snapshot.recording) {
            style.button("پایان ضبط", ButtonStyle.SECONDARY, MobileIcon.STOP) {
                store.stopRecording(true, askForNames = true)
            }
        } else {
            style.button("ضبط میکروفون", ButtonStyle.SECONDARY, MobileIcon.MIC, enabled = idle) {
                guideInput(InputGuide.MICROPHONE) { requestRecording() }
            }
        }
        inputRow(live, microphone)
        if (snapshot.recording) {
            with(style) { actions.space(12) }
            val status = style.card()
            status.addView(style.text("در حال ضبط میکروفون", 15, MobileColors.mint, true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            status.addView(RecordingMeter(this, store::microphoneLevel), LinearLayout.LayoutParams(MATCH, style.dp(39)))
            status.addView(style.text("ضبط با خروج از صفحه یا خاموش شدن نمایشگر ادامه دارد. از اعلان یا همین‌جا آن را پایان دهید.", 13, MobileColors.muted))
            with(style) { status.space(8) }
            status.addView(style.button("لغو ضبط", ButtonStyle.SECONDARY, MobileIcon.STOP) {
                confirm("لغو ضبط", "صدای این ضبط ذخیره نمی‌شود.", "لغو ضبط", destructive = true) { store.stopRecording(false) }
            })
            actions.addView(status)
        }
        actions.addView(style.button("زبان تبدیل   ·   ${snapshot.language.label}", ButtonStyle.PLAIN,
            enabled = idle) { chooseLanguage(snapshot.language) })
        hero.addView(actions)
        add(hero)
    }

    private fun saveLiveScroll() {
        liveText?.let { liveScrollPosition = it.readerPosition() }
    }

    private fun drawLiveTranscript(live: LiveStatus?, saved: Transcript?) {
        val id = live?.id ?: saved?.id ?: return
        if (liveScrollId != id) {
            liveScrollId = id
            liveScrollPosition = null
        }
        gap(15)
        val card = style.card()
        liveCard = card
        val header = style.row()
        header.addView(style.text((live?.kind ?: saved?.kind ?: InputKind.LIVE).label, 19, emphasis = true).apply { markHeading() },
            LinearLayout.LayoutParams(0, WRAP, 1f))
        val status = when {
            live == null -> "ذخیره در تاریخچه"
            live.finishing -> "در حال ذخیره"
            live.paused -> "توقف موقت"
            else -> "در حال تبدیل"
        }
        header.addView(style.status(status))
        card.addView(header)
        if (live == null && saved != null) {
            card.addView(style.text(saved.title, 15, emphasis = true))
            card.addView(style.text(dates(saved.createdAt), 13, MobileColors.muted))
            card.addView(style.text(resultMetadata(saved), 13, MobileColors.muted))
        }
        val viewport = LiveTranscriptView(this, style)
        liveText = viewport
        val height = (resources.configuration.screenHeightDp * .34f).toInt().coerceIn(150, 320)
        card.addView(viewport, LinearLayout.LayoutParams(MATCH, style.dp(height)).apply { topMargin = style.dp(10) })
        viewport.showText(live?.text?.ifBlank { "متن با شروع گفتار نمایش داده می‌شود." } ?: saved?.text.orEmpty(),
            restore = true, position = liveScrollPosition)
        if (live == null && saved != null) {
            card.addView(style.button("مشاهدهٔ متن و صوت", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(saved.id) })
        } else if (live != null && !live.finishing) {
            if (live.kind == InputKind.SYSTEM) {
                if (!live.paused) live.systemAudio?.let { audio ->
                    val warning = audio.playback == PlaybackSignal.QUIET
                    card.addView(style.text(audio.playback.label, 13, if (warning) MobileColors.warning else MobileColors.mint, true))
                    card.addView(style.text(audio.microphone.label, 13, MobileColors.muted))
                }
                card.addView(style.text("ضبط با جابه‌جایی بین برنامه‌ها ادامه دارد. قفل صفحه یا توقف اشتراک‌گذاری ممکن است آن را پایان دهد.",
                    13, MobileColors.muted))
                if (live.canDisableMicrophone) {
                    card.addView(style.button("خاموش‌کردن میکروفون آوانویس", ButtonStyle.PLAIN, MobileIcon.MIC) {
                        store.disableSystemMicrophone()
                    })
                }
            } else {
                card.addView(style.text("تبدیل با خاموش شدن صفحه ادامه دارد. می‌توانید از اعلان هم آن را پایان دهید.", 13, MobileColors.muted))
            }
            val controls = style.row()
            addAction(controls, if (live.paused) "ادامه" else "مکث", MobileIcon.MIC) { store.pauseLive() }
            addAction(controls, "اتمام و ذخیره", MobileIcon.STOP) { store.finishLive(true, askForNames = true) }
            card.addView(controls, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = style.dp(10) })
            card.addView(style.button("لغو ضبط زنده", ButtonStyle.PLAIN) {
                confirm("لغو ضبط زنده", "صدا و متن این ضبط کنار گذاشته می‌شوند.", "لغو ضبط", destructive = true) {
                    store.finishLive(false)
                }
            })
        }
        add(card)
    }

    private fun chooseLanguage(current: Language) {
        val dialog = popup("زبان تبدیل", MobileIcon.SETTINGS)
        for (language in Language.entries) {
            dialog.choice(language.label, selected = language == current) { store.setLanguage(language) }
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun drawQueueItem(item: QueueItem, saved: Transcript?, index: Int, queue: List<QueueItem>,
                              active: Boolean, speakers: SpeakerProgress?, defaultSeparation: Boolean?) {
        val card = style.card()
        val top = style.row()
        val title = style.text(item.kind.label, 15, emphasis = true).apply {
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
        top.addView(style.status(if (speakers != null) "تفکیک گویندگان" else status,
            if (item.status == JobStatus.FAILED) MobileColors.warning else MobileColors.mint),
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = style.dp(7) })
        card.addView(top)
        card.addView(style.text(saved?.title ?: item.title, 14, MobileColors.muted))
        if (item.status == JobStatus.WAITING && item.supportsSpeakerSeparation && defaultSeparation != null) {
            val label = "تفکیک گویندگان این فایل"
            val toggle = Switch(this).apply {
                text = label
                contentDescription = "$label · ${item.title}"
                typeface = style.face()
                setTextColor(MobileColors.text)
                textSize = 13f
                minHeight = style.dp(48)
                switchPadding = style.dp(10)
                isChecked = item.separateSpeakers ?: defaultSeparation
                isEnabled = !active
                setOnCheckedChangeListener { _, checked ->
                    if (!store.setFileSpeakerSeparation(item.id, checked)) {
                        isChecked = !checked
                        toast("تغییر تنظیم تفکیک این فایل ذخیره نشد.")
                    }
                }
            }
            card.addView(toggle, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        if (saved != null) {
            card.addView(style.text(dates(saved.createdAt), 13, MobileColors.muted))
            card.addView(style.text(resultMetadata(saved), 13, MobileColors.muted))
        }
        item.error?.let { card.addView(style.text(it, 13, MobileColors.warning)) }
        if (speakers != null) {
            progress(card, speakers.label, speakers.percent)
            card.addView(style.button("لغو تفکیک این فایل", ButtonStyle.SECONDARY) { store.cancelSpeakerStage() })
        }
        if (item.status == JobStatus.PROCESSING) {
            jobProgress[item.id] = progress(card, "پیشرفت تبدیل", item.progress)
        } else if (item.status != JobStatus.IMPORTING) {
            val controls = style.row()
            if (item.text.isNotBlank()) {
                controls.addView(style.button("مشاهدهٔ متن و صوت", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(item.id) })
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
        snapshot.live?.let { state ->
            val text = state.text.ifBlank { "متن با شروع گفتار نمایش داده می‌شود." }
            liveText?.showText(text)
        }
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

    private fun drawHistory(snapshot: AppSnapshot) {
        val history = snapshot.history
        val liveId = snapshot.live?.id
        val active = snapshot.active
        val queueIds = snapshot.queue.map(QueueItem::id).toSet()
        heading("تاریخچه", "${fa(history.size)} متن")
        gap(10)
        val controls = style.row()
        var delete: Button? = null
        if (selectingHistory) {
            selectedHistory.retainAll(history.mapNotNull { record ->
                record.id.takeIf { it != liveId && (!active || it !in queueIds) }
            }.toSet())
            delete = style.button("حذف انتخاب‌شده‌ها", ButtonStyle.SECONDARY, MobileIcon.DELETE,
                enabled = selectedHistory.isNotEmpty()) {
                confirm("حذف از تاریخچه", "${fa(selectedHistory.size)} متن از تاریخچه حذف می‌شود. ضبط‌های برنامه در فهرست صداها می‌مانند.",
                    "حذف", destructive = true) {
                    if (store.deleteTranscripts(selectedHistory.toSet())) finishHistorySelection()
                    else toast("حذف انجام نشد. پس از پایان تبدیل دوباره تلاش کنید.")
                }
            }
            controls.addView(delete, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            addAction(controls, "انصراف", MobileIcon.BACK) { finishHistorySelection() }
        } else {
            controls.addView(style.button("حذف تاریخچه", ButtonStyle.SECONDARY, MobileIcon.DELETE, enabled = history.isNotEmpty()) {
                selectingHistory = true
                render()
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            addAction(controls, "حذف فایل‌ها", MobileIcon.DELETE) { chooseRecordingsToDelete() }
        }
        add(controls)
        gap(10)
        if (history.isEmpty()) {
            empty("هنوز متنی ذخیره نشده است", "نتیجهٔ کامل یا بخش آمادهٔ تبدیل ناتمام، خودکار اینجا ذخیره می‌شود.", MobileIcon.HISTORY)
            return
        }
        for (record in history.sortedByDescending(Transcript::createdAt)) {
            val card = style.card()
            val title = style.text(record.kind.label, 17, emphasis = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val top = style.row()
            if (selectingHistory) {
                top.addView(CheckBox(this).apply {
                    isChecked = record.id in selectedHistory
                    contentDescription = "انتخاب ${record.title}"
                    isEnabled = record.id != liveId && (!active || record.id !in queueIds)
                    buttonTintList = ColorStateList.valueOf(MobileColors.mint)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedHistory.add(record.id) else selectedHistory.remove(record.id)
                        delete?.isEnabled = selectedHistory.isNotEmpty()
                    }
                })
            }
            top.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (record.partial) top.addView(style.status("متن ناتمام", MobileColors.warning))
            card.addView(top)
            card.addView(style.text(dates(record.createdAt), 13, MobileColors.muted))
            card.addView(style.text(record.title, 15, emphasis = true))
            card.addView(style.text(resultMetadata(record), 13, MobileColors.muted))
            card.addView(style.text(record.text, 14, MobileColors.muted).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (!selectingHistory) card.addView(style.button("مشاهدهٔ متن و صوت", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(record.id) })
            add(card)
            gap(9)
        }
    }

    private fun finishHistorySelection() {
        selectingHistory = false
        selectedHistory.clear()
        render()
    }

    private fun chooseRecordingsToDelete() {
        val files = store.savedRecordings()
        if (files.isEmpty()) {
            toast("صدای ضبط‌شده‌ای برای حذف وجود ندارد.")
            return
        }
        val selected = linkedSetOf<String>()
        val dialog = popup("حذف فایل‌های صوتی", MobileIcon.DELETE)
        val proceed = dialog.primary("ادامه", enabled = false) {
            dialog.dismiss()
            confirm("حذف صدای ضبط‌شده",
                "${fa(selected.size)} فایل ضبط‌شده از فضای آوانویس پاک می‌شود. متن‌ها در تاریخچه می‌مانند.",
                "حذف فایل‌ها", destructive = true) {
                toast(if (store.deleteRecordings(selected)) "فایل‌های انتخاب‌شده حذف شدند."
                    else "حذف انجام نشد. پس از پایان ضبط یا تبدیل دوباره تلاش کنید.")
            }
        }
        dialog.secondary("انصراف")
        for (file in files) {
            val size = store.recordingBytes(file)?.let { fa(Formatter.formatShortFileSize(this, it)) } ?: "نامشخص"
            dialog.selection(file.audioTitle, file.kind.label, size) { checked ->
                if (checked) selected.add(file.id) else selected.remove(file.id)
                proceed.isEnabled = selected.isNotEmpty()
                proceed.alpha = if (proceed.isEnabled) 1f else .48f
            }
        }
        showDialog(dialog)
    }

    private fun setVoiceActive(active: Boolean) {
        voicePreferences.edit().putBoolean(VOICE_ACTIVE, active).apply()
        if (page == Page.SETTINGS && detailId == null) {
            pageOffsets[page] = scroll.scrollY
            render()
        }
    }

    private fun enableVoice() {
        when {
            !microphoneGranted() -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_PERMISSION)
            !voiceEnabled() -> confirm("افزودن صفحه‌کلید صوتی",
                "در فهرست صفحه‌کلیدهای اندروید، «تایپ صوتی آوانویس» را روشن کنید و به برنامه برگردید. صدا و متن تایپ صوتی در آوانویس ذخیره نمی‌شوند.",
                "فهرست صفحه‌کلیدها") {
                pendingKeyboardEnable = true
                if (!openKeyboardSettings(Settings.ACTION_INPUT_METHOD_SETTINGS)) pendingKeyboardEnable = false
            }
            else -> setVoiceActive(true)
        }
    }

    private fun openKeyboardSettings(action: String): Boolean = try {
        startActivity(Intent(action))
        true
    } catch (_: ActivityNotFoundException) {
        toast("این بخش را از تنظیمات گوشی باز کنید.")
        false
    }

    private fun voiceSettings(snapshot: AppSnapshot): LinearLayout = style.card().apply {
        val systemEnabled = voiceEnabled()
        val active = voiceActive() && systemEnabled && microphoneGranted()
        val title = "تایپ صوتی در کیبورد"
        val toggle = Switch(this@MainActivity).apply {
            isChecked = active
            contentDescription = title
            minHeight = style.dp(48)
            minWidth = style.dp(60)
            thumbTintList = ColorStateList.valueOf(if (active) MobileColors.mint else MobileColors.muted)
            trackTintList = ColorStateList.valueOf(if (active) MobileColors.green else MobileColors.border)
            setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    isChecked = false
                    enableVoice()
                } else setVoiceActive(false)
            }
        }
        addView(style.row().apply {
            addView(style.text(title, 18, emphasis = true), LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(toggle)
            setOnClickListener { toggle.performClick() }
        })
        addView(style.text("در پیام‌رسان‌ها و برنامه‌های دیگر، آوانویس را از فهرست کیبوردها انتخاب کنید و حرف بزنید تا متن در همان کادر نوشته شود.",
            14, MobileColors.muted))
        if (active) {
            with(style) { space(8) }
            addView(style.text(
                if (snapshot.model.ready) "فعال · ${snapshot.language.label} · پردازش روی گوشی" else "برای شروع، مدل آوا را دریافت کنید.",
                14, if (snapshot.model.ready) MobileColors.mint else MobileColors.warning, true))
            addView(style.text("«شروع گفتار» را بزنید. پس از درج متن، آوانویس به کیبورد قبلی برمی‌گردد. صدا و متن در آوانویس ذخیره نمی‌شوند.",
                13, MobileColors.muted))
            if (Build.VERSION.SDK_INT >= 30) {
                with(style) { space(10) }
                addView(style.button("تنظیم میانبر شناور", ButtonStyle.SECONDARY, MobileIcon.MIC) {
                    confirm("میانبر اختیاری", getString(R.string.shortcut_description) +
                        " برای روشن یا خاموش کردن، «میانبر تایپ صوتی آوانویس» را در دسترس‌پذیری انتخاب کنید.", "باز کردن تنظیمات") {
                        openKeyboardSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    }
                })
            }
        }
        if (systemEnabled) addView(style.button("مدیریت صفحه‌کلیدهای اندروید", ButtonStyle.PLAIN) {
            openKeyboardSettings(Settings.ACTION_INPUT_METHOD_SETTINGS)
        })
    }

    private fun drawSettings(snapshot: AppSnapshot) {
        heading("تنظیمات")
        gap(10)
        add(voiceSettings(snapshot))
        gap(12)
        val modelIdle = !snapshot.active && !snapshot.recording && !snapshot.dictating &&
            snapshot.live == null && !snapshot.model.downloading && snapshot.speakers.installing == null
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
                enabled = modelIdle) { store.setLanguage(language) }
            button.isSelected = selected
            languages.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(4) })
        }
        if (modelIdle) {
            model.addView(style.button("نصب مدل از ZIP", ButtonStyle.PLAIN) {
                launchForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                }, PICK_MODEL)
            })
        }
        model.addView(languages)
        with(style) { model.space(10) }
        when {
            snapshot.model.downloading -> {
                modelProgress = progress(model, "دریافت مدل آوا", snapshot.model.progress)
                model.addView(style.button("لغو دریافت مدل", ButtonStyle.PLAIN) { store.cancelDownload() })
            }
            !snapshot.model.ready -> model.addView(style.button("دریافت مدل آوا", ButtonStyle.SECONDARY, MobileIcon.DOWN,
                enabled = modelIdle) { store.downloadModel() })
        }
        snapshot.model.error?.let { model.addView(style.text(it, 13, MobileColors.warning)) }
        with(style) { model.space(8) }
        model.addView(style.text("تنظیم خودکار", 15, emphasis = true))
        model.addView(style.text("آوانویس سرعت و دقت تبدیل را بر اساس توان گوشی و حافظهٔ در دسترس تنظیم می‌کند.",
            14, MobileColors.muted))
        add(model)
        gap(12)
        drawSpeakerSettings(snapshot.speakers, modelIdle)
        gap(12)

        val actions = style.card()
        val settingsActions = listOf(
            "تازه‌های نسخه" to ::showWhatsNew,
            "بررسی به‌روزرسانی" to { navigate(Page.UPDATES) },
            "پیش‌نمایش گزارش فنی" to ::showReport,
            "ارسال نظر و پیشنهاد" to ::showFeedback,
            "راهنمای استفاده" to ::showGuide,
        )
        settingsActions.forEachIndexed { index, (label, action) ->
            if (index != 0) with(style) { actions.space(8) }
            actions.addView(style.button(label, ButtonStyle.SECONDARY, onClick = action))
        }
        add(actions)
        gap(12)
        val privacy = style.card()
        privacy.addView(style.text("حریم خصوصی", 18, emphasis = true))
        privacy.addView(style.text("بعد از دریافت مدل، تبدیل و ذخیرهٔ تاریخچه روی همین گوشی انجام می‌شود. فایل صوتی و متن برای پردازش به اینترنت ارسال نمی‌شوند.",
            14, MobileColors.muted))
        add(privacy)
        gap(12)

        val about = style.card()
        about.addView(style.text("دربارهٔ آوانویس", 18, emphasis = true))
        about.addView(style.text("نسخهٔ ${fa(updater.version)} اندروید", 14, MobileColors.muted))
        add(about)
    }

    private fun drawSpeakerSettings(state: SpeakerStatus, idle: Boolean) {
        val card = style.card()
        card.addView(style.text("تفکیک گویندگان", 19, emphasis = true))
        card.addView(style.text("پس از تبدیل فایل فارسی، نوبت‌های گفت‌وگو با Nemotron و ERes2Net روی گوشی مشخص می‌شوند. تا هشت گوینده.", 14, MobileColors.muted))
        if (state.ready) {
            val toggle = Switch(this).apply {
                text = "پیش‌فرض تفکیک فایل‌های فارسی"
                typeface = getResources().getFont(R.font.vazirmatn)
                setTextColor(MobileColors.text)
                isChecked = state.enabled
                isEnabled = idle
                minHeight = style.dp(48)
                setOnCheckedChangeListener { _, checked -> store.enableSpeakers(checked) }
            }
            card.addView(toggle)
        } else if (state.installing != null) {
            progress(card, "آماده‌سازی مدل تفکیک", state.installing)
            card.addView(style.button("لغو دریافت مدل تفکیک", ButtonStyle.SECONDARY) { store.cancelSpeakerInstall() })
        } else {
            card.addView(style.button("دریافت مدل تفکیک · حدود ۱۳۲ مگابایت", ButtonStyle.SECONDARY,
                MobileIcon.DOWN, enabled = idle) { store.installSpeakers() })
            card.addView(style.button("نصب مدل تفکیک از ZIP", ButtonStyle.PLAIN, enabled = idle) {
                launchForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                }, PICK_SPEAKER_MODEL)
            })
        }
        state.error?.let { card.addView(style.text(it, 13, MobileColors.warning)) }
        add(card)
    }

    private fun openResult(id: String) {
        conversationShown = true
        conversationPage = 0
        conversationFilter = -3
        pageOffsets[page] = scroll.scrollY
        detailId = id
        render()
    }

    private fun result(snapshot: AppSnapshot, id: String): ResultDetails? {
        val record = snapshot.history.firstOrNull { it.id == id }
        val item = snapshot.queue.firstOrNull { it.id == id }
        if (record != null) {
            return ResultDetails(id, record.title, record.text, record.partial, record, record.recordingSource ?: item?.source,
                id != snapshot.live?.id && (!snapshot.active || item == null))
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
        metadata.addView(style.text(result.saved?.let { "${it.language.label}\n${dates(it.createdAt)}" }.orEmpty(),
            13, MobileColors.muted), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (result.partial) metadata.addView(style.status("متن ناتمام", MobileColors.warning))
        card.addView(metadata)
        result.saved?.let {
            card.addView(style.text(resultMetadata(it), 13, MobileColors.muted))
            card.addView(style.button("نام متن", ButtonStyle.PLAIN, MobileIcon.EDIT) { renameResult(it) })
        }
        with(style) { card.space(12) }
        val conversation = result.saved?.conversation
        val showConversation = conversation != null && conversationShown
        if (conversation != null) {
            val views = style.row()
            listOf(true to "گفت‌وگو", false to "متن ساده").forEach { (show, label) ->
                views.addView(style.button(label, if (show == showConversation) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY) {
                    conversationShown = show
                    render(keepDetailOffset = true)
                }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            }
            card.addView(views)
            with(style) { card.space(8) }
        }
        val topActions = style.row()
        addAction(topActions, "کپی متن", MobileIcon.COPY) { copy(if (showConversation) conversation!!.text(false) else result.text) }
        addAction(topActions, "اشتراک‌گذاری", MobileIcon.SHARE) { chooseTextVersion(result, MobileIcon.SHARE, ::chooseShare) }
        card.addView(topActions)
        with(style) { card.space(7) }
        val more = style.row()
        addAction(more, "خروجی فایل", MobileIcon.DOWN) { chooseTextVersion(result, MobileIcon.DOWN, ::chooseExport) }
        if (result.saved != null && !showConversation) addAction(more, "ویرایش متن", MobileIcon.EDIT) { editResult(result.saved) }
        card.addView(more)
        add(card)
        gap(12)
        result.media?.let { uri ->
            val preview = MediaPreview(this, uri, style)
            mediaPreview = preview
            add(preview)
            gap(12)
            add(style.button("ذخیرهٔ صدا به‌صورت MP3", ButtonStyle.SECONDARY, MobileIcon.DOWN) {
                saveAudio(uri, audioTitle(result))
            })
            store.savedRecordings().firstOrNull { it.id == result.id }?.let { recording ->
                add(style.button("نام صوت و متن", ButtonStyle.PLAIN, MobileIcon.EDIT) {
                    showRecordingNames(recording, newRecording = false)
                })
            }
            gap(10)
        }
        if (showConversation) drawConversation(result.id, requireNotNull(conversation))
        else add(style.card().apply {
            addView(style.text(result.text, 17).apply {
                if (result.saved?.language == Language.ENGLISH) gravity = Gravity.LEFT or Gravity.TOP
                setTextIsSelectable(true)
                setLineSpacing(style.dp(6).toFloat(), 1f)
            })
        })
        if (result.canDelete) {
            gap(10)
            add(style.button("حذف از تاریخچه", ButtonStyle.PLAIN, MobileIcon.DELETE) {
                confirm("حذف متن", "این نتیجه از تاریخچه حذف می‌شود.", "حذف", destructive = true) {
                    if (store.deleteTranscript(result.id)) {
                        detailId = null
                        render()
                    } else toast("حذف انجام نشد.")
                }
            })
        }
    }

    private fun addAction(group: LinearLayout, label: String, icon: MobileIcon, action: () -> Unit) {
        group.addView(style.button(label, ButtonStyle.SECONDARY, icon, onClick = action),
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
    }

    private fun drawConversation(id: String, conversation: Conversation) {
        val controls = style.card()
        val filterLabel = when (conversationFilter) {
            -3 -> "همهٔ گفته‌ها"
            -2 -> "نیازمند بازبینی"
            -1 -> "نامشخص"
            else -> conversation.name(conversationFilter)
        }
        val actions = style.row()
        addAction(actions, filterLabel, MobileIcon.QUEUE) { chooseConversationFilter(conversation) }
        addAction(actions, "مدیریت گویندگان", MobileIcon.EDIT) { manageSpeakers(id, conversation) }
        controls.addView(actions)
        add(controls)
        gap(8)
        val filtered = conversation.rows.filter { row ->
            when (conversationFilter) {
                -3 -> true
                -2 -> row.flags != 0 && !row.reviewed
                -1 -> row.speaker == null
                else -> conversation.speaker(row.speaker) == conversation.speaker(conversationFilter)
            }
        }
        val lastPage = ((filtered.size - 1) / 20).coerceAtLeast(0)
        conversationPage = conversationPage.coerceIn(0, lastPage)
        val player = mediaPreview
        if (filtered.isEmpty()) add(style.text("گفته‌ای برای این فیلتر وجود ندارد.", 14, MobileColors.muted))
        for (row in filtered.drop(conversationPage * 20).take(20)) {
            val card = style.card()
            val top = style.row()
            top.addView(style.text(conversation.name(row.speaker), 16, MobileColors.mint, true),
                LinearLayout.LayoutParams(0, WRAP, 1f))
            top.addView(style.text(fa(speakerTime(row.start)), 13, MobileColors.muted).apply {
                textDirection = View.TEXT_DIRECTION_LTR
            })
            card.addView(top)
            if (row.flags != 0 || row.reviewed) {
                val reasons = listOf(1 to "هم‌پوشانی", 2 to "شباهت امتیازها", 4 to "اطمینان کم", 8 to "گویندهٔ نامشخص")
                    .filter { row.flags and it.first != 0 }.joinToString(" · ") { it.second }
                card.addView(style.text(if (row.reviewed) "بازبینی شد" else reasons, 12, MobileColors.warning))
            }
            card.addView(style.text(row.text, 16).apply { setTextIsSelectable(true) })
            val buttons = style.row()
            if (player != null) addAction(buttons, "بازشنوی", MobileIcon.PLAY) { player.playFrom(row.start) }
            addAction(buttons, "ویرایش گفته", MobileIcon.EDIT) { editConversationRow(id, conversation, row) }
            card.addView(buttons)
            add(card)
            gap(8)
        }
        if (lastPage > 0) {
            val pager = style.row()
            pager.addView(style.button("قبلی", ButtonStyle.SECONDARY, enabled = conversationPage > 0) {
                conversationPage--
                render()
            })
            pager.addView(style.text("${fa(conversationPage + 1)} از ${fa(lastPage + 1)}", 14, MobileColors.muted).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            pager.addView(style.button("بعدی", ButtonStyle.SECONDARY, enabled = conversationPage < lastPage) {
                conversationPage++
                render()
            })
            add(pager)
        }
    }

    private fun chooseConversationFilter(conversation: Conversation) {
        val dialog = popup("فیلتر گفت‌وگو", MobileIcon.QUEUE)
        val choices = listOf(-3 to "همهٔ گفته‌ها", -2 to "نیازمند بازبینی", -1 to "نامشخص") +
            conversation.visibleSpeakers().map { it to conversation.name(it) }
        choices.forEach { (key, label) ->
            dialog.choice(label, selected = key == conversationFilter) {
                conversationFilter = key
                conversationPage = 0
                render(keepDetailOffset = true)
            }
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun editConversationRow(id: String, conversation: Conversation, row: Conversation.Row) {
        val dialog = popup("ویرایش گفته", MobileIcon.EDIT)
        val choices = conversation.visibleSpeakers().map { it as Int? } + listOf(null)
        val index = choices.indexOf(conversation.speaker(row.speaker)).coerceAtLeast(0)
        val picker = android.widget.Spinner(this)
        picker.contentDescription = "گویندهٔ گفته"
        picker.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, choices.map(conversation::name))
        picker.setSelection(index)
        dialog.body.addView(picker, LinearLayout.LayoutParams(MATCH, style.dp(48)))
        val entry = style.editor(row.text, lines = 4).apply { contentDescription = "متن گفته" }
        dialog.body.addView(entry)
        val reviewed = dialog.selection("بازبینی شد").apply { isChecked = row.reviewed }
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            val text = entry.text.toString().trim()
            if (text.isEmpty() || text.any { it.isISOControl() && it !in "\r\n\t" }) {
                showFormError(error, "متن گفته باید قابل ذخیره و دارای محتوا باشد.")
                return@primary
            }
            val selected = choices.getOrNull(picker.selectedItemPosition)
            val speaker = if (selected == conversation.speaker(row.speaker)) row.speaker else selected
            val replacement = row.copy(text = text, speaker = speaker, reviewed = reviewed.isChecked)
            if (saveConversation(id, conversation, conversation.copy(rows = conversation.rows.map {
                    if (it.id == row.id) replacement else it
                }))) dialog.dismiss()
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun manageSpeakers(id: String, conversation: Conversation) {
        val dialog = popup("مدیریت گویندگان", MobileIcon.EDIT)
        val keys = conversation.visibleSpeakers()
        keys.forEach { speaker ->
            dialog.choice("تغییر نام ${conversation.name(speaker)}", MobileIcon.EDIT) {
                val rename = popup("نام گوینده", MobileIcon.EDIT)
                val entry = style.editor(conversation.name(speaker)).apply { contentDescription = "نام گوینده" }
                rename.body.addView(entry)
                val error = rename.formError()
                rename.primary("ذخیره") {
                    val name = entry.text.toString().trim()
                    if (name.length !in 1..100 || name.any(Char::isISOControl)) {
                        showFormError(error, "نام گوینده را در یک خط و حداکثر ۱۰۰ نویسه وارد کنید.")
                    } else if (saveConversation(id, conversation, conversation.copy(speakers = conversation.speakers + (speaker to name)))) {
                        rename.dismiss()
                    }
                }
                rename.secondary("لغو")
                showDialog(rename)
            }
        }
        if (keys.size > 1) dialog.choice("ادغام دو گوینده") {
            chooseMergeSpeaker("گویندهٔ اول را انتخاب کنید", conversation, keys) { first ->
                chooseMergeSpeaker("گفته‌ها به کدام گوینده منتقل شوند؟", conversation, keys - first) { second ->
                    saveConversation(id, conversation, conversation.copy(merges = conversation.merges + (first to second)))
                }
            }
        }
        if (conversation.merges.isNotEmpty()) dialog.choice("بازگردانی آخرین ادغام") {
            saveConversation(id, conversation, conversation.copy(merges = conversation.merges.dropLast(1)))
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun chooseMergeSpeaker(title: String, conversation: Conversation, keys: List<Int>, chosen: (Int) -> Unit) {
        val dialog = popup(title, MobileIcon.EDIT)
        keys.forEach { key -> dialog.choice(conversation.name(key)) { chosen(key) } }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun saveConversation(id: String, previous: Conversation, next: Conversation): Boolean {
        val saved = store.updateConversation(id) { current -> next.takeIf { current == previous } }
        if (!saved) toast("ویرایش گفت‌وگو ذخیره نشد. نتیجه را دوباره باز کنید.")
        return saved
    }

    private fun resultMetadata(record: Transcript): String = buildString {
        append("آوا")
        record.durationMillis?.let { append("   ·   مدت صوت ${duration(it)}") }
        record.elapsedMillis?.let {
            val label = if (record.kind == InputKind.LIVE || record.kind == InputKind.SYSTEM) "مدت نشست" else "زمان پردازش"
            append("   ·   $label ${duration(it)}")
        }
        if (record.originalTitle != record.title) append("\nفایل اصلی   ·   ${record.originalTitle}")
    }

    private fun renameResult(record: Transcript) {
        val dialog = popup("نام نتیجه", MobileIcon.EDIT)
        val entry = style.editor(record.title.takeIf { it != record.originalTitle }.orEmpty(), record.originalTitle)
        entry.contentDescription = "نام نتیجه"
        dialog.body.addView(entry)
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            if (store.renameTranscript(record.id, entry.text.toString())) dialog.dismiss()
            else showFormError(error, "نام نتیجه ذخیره نشد. نام حداکثر ۱۰۰ نویسه باشد.")
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun editResult(record: Transcript) {
        val dialog = popup("ویرایش متن", MobileIcon.EDIT)
        val entry = style.editor(record.text, lines = 4).apply {
            contentDescription = "متن تبدیل‌شده"
            layoutDirection = if (record.language == Language.ENGLISH) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        }
        dialog.body.addView(entry)
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            val text = entry.text.toString()
            if (text.isBlank()) {
                showFormError(error, "متن نمی‌تواند خالی باشد.")
            } else {
                store.updateTranscript(record.id, text)
                dialog.dismiss()
            }
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("آوانویس", text))
        if (Build.VERSION.SDK_INT <= 32) toast("متن کپی شد.")
    }

    private fun chooseShare(result: ResultDetails) {
        val media = result.media
        val dialog = popup("اشتراک‌گذاری", MobileIcon.SHARE)
        dialog.choice("متن تبدیل‌شده", MobileIcon.FILE) { shareText(result) }
        if (media != null) {
            dialog.choice("فایل صوتی MP3", MobileIcon.SPEAKER) {
                prepareAudio(media, audioTitle(result), ::shareAudio)
            }
            dialog.choice("متن و فایل صوتی MP3", MobileIcon.SHARE) {
                prepareAudio(media, audioTitle(result)) { shareAudioAndText(it, result) }
            }
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun chooseTextVersion(result: ResultDetails, icon: MobileIcon, action: (ResultDetails) -> Unit) {
        val conversation = result.saved?.conversation
        if (conversation == null) return action(result)
        val dialog = popup("انتخاب متن", icon)
        dialog.choice("متن خام", MobileIcon.FILE) { action(result) }
        dialog.choice("متن تفکیک‌شده", MobileIcon.FILE) { action(result.copy(text = conversation.text(true), separated = true)) }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun structuredText(result: ResultDetails) = buildString {
        appendLine(result.title)
        result.saved?.let { appendLine(dates(it.createdAt)) }
        appendLine()
        appendLine(result.text)
        appendLine()
        appendLine("فایل صوتی: ${audioTitle(result)}")
        append("تبدیل‌شده با آوانویس")
    }

    private fun shareText(result: ResultDetails) {
        launch(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, result.title)
            putExtra(Intent.EXTRA_TEXT, structuredText(result))
        }, "اشتراک‌گذاری متن"))
    }

    private fun shareAudio(audio: Uri) {
        launch(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "audio/mpeg"
            putExtra(Intent.EXTRA_STREAM, audio)
            clipData = ClipData.newUri(contentResolver, "MP3", audio)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "اشتراک‌گذاری صدا"))
    }

    private fun shareAudioAndText(audio: Uri, result: ResultDetails) {
        val text = runCatching { AudioExport.prepareText(this, structuredText(result), fileTitle(result)) }.getOrNull()
        if (text == null) {
            toast("آماده‌سازی متن برای اشتراک‌گذاری انجام نشد.")
            return
        }
        launch(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_SUBJECT, result.title)
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(audio, text))
            clipData = ClipData("آوانویس", arrayOf("audio/mpeg", "text/plain"), ClipData.Item(audio)).apply {
                addItem(ClipData.Item(text))
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "اشتراک‌گذاری متن و صوت"))
    }

    private fun prepareAudio(source: Uri, name: String, onReady: (Uri) -> Unit) {
        if (preparingAudio) return
        preparingAudio = true
        toast("در حال آماده‌سازی فایل MP3")
        val context = applicationContext
        EXPORTS.execute {
            val prepared = runCatching { AudioExport.prepare(context, source, safeFileName(name)) }.getOrNull()
            runOnUiThread {
                preparingAudio = false
                if (isDestroyed) return@runOnUiThread
                if (prepared != null) onReady(prepared)
                else toast("آماده‌سازی MP3 انجام نشد. دسترسی فایل و فضای گوشی را بررسی کنید.")
            }
        }
    }

    private fun saveAudio(source: Uri, name: String) {
        prepareAudio(source, name.removeSuffix(".mp3")) { uri ->
            audioExportUri = uri
            if (!launchForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "audio/mpeg"
                    putExtra(Intent.EXTRA_TITLE, uri.lastPathSegment)
                }, WRITE_AUDIO)) audioExportUri = null
        }
    }

    private fun audioTitle(result: ResultDetails) = result.saved?.originalTitle ?: result.title

    private fun chooseExport(result: ResultDetails) {
        val dialog = popup("قالب خروجی", MobileIcon.DOWN)
        for (kind in Export.entries) {
            dialog.choice(kind.label, MobileIcon.FILE) {
                exportId = result.id
                exportKind = kind
                exportConversation = result.separated
                launchForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = kind.type
                    putExtra(Intent.EXTRA_TITLE, "${fileTitle(result)}.${kind.extension}")
                }, WRITE_DOCUMENT)
            }
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun saveExport(uri: Uri, kind: Export, result: ResultDetails) {
        val context = applicationContext
        val language = result.saved?.language ?: store.snapshot().language
        EXPORTS.execute {
            val saved = runCatching {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                    when (kind) {
                        Export.MARKDOWN -> stream.write(TranscriptExport.markdown(result.text).toByteArray(Charsets.UTF_8))
                        Export.PDF -> TranscriptPdf.write(context, stream, result.text)
                        Export.WORD -> TranscriptExport.word(stream, result.text, language)
                    }
                }
            }.isSuccess
            store.diagnostics.event("export", if (saved) "completed" else "failed", "request", format = kind.extension)
            runOnUiThread {
                if (!isDestroyed) toast(if (saved) "فایل خروجی ذخیره شد." else "ذخیرهٔ فایل خروجی انجام نشد.")
            }
        }
    }

    private fun fileTitle(result: ResultDetails): String {
        val name = if (result.saved == null || (result.saved.kind == InputKind.FILE && result.saved.originalTitle == result.title))
            result.title.substringBeforeLast('.')
            else result.title
        return safeFileName(if (result.separated) "${name.take(86)} - تفکیک گویندگان" else name)
    }

    private fun safeFileName(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .trim().trim('.').take(110).ifBlank { "آوانویس" }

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
            "تفکیک گویندگان" to "در تنظیمات بستهٔ تفکیک را نصب کنید و تفکیک فایل‌های فارسی را روشن کنید. در نمای گفت‌وگو، گفته‌ها را بازشنوی کنید و نام و متن هر ردیف را ویرایش کنید.",
            "ضبط میکروفون و تبدیل در لحظه" to "بعد از پایان ضبط، برای صوت و متن نام بگذارید. فایل MP3 از صفحهٔ نتیجه قابل دریافت است.",
            "ضبط صدای سیستم" to "در اندروید ۱۰ به بالا، آوانویس صدای پخش‌هایی را تبدیل می‌کند که اجازهٔ ضبط دارند. بعضی برنامه‌های تماس یا کلاس آنلاین ضبط را محدود می‌کنند. افزودن میکروفون اختیاری و وابسته به دسترسی اندروید است.",
            "تایپ صوتی در کیبورد" to "در تنظیمات آوانویس، تایپ صوتی را فعال کنید. در کادر متن از فهرست کیبوردها به آوانویس بروید و «شروع گفتار» را بزنید. از اندروید ۱۱ به بالا می‌توانید میانبر شناور را هم فعال کنید.",
            "تاریخچه و خروجی" to "متن و صوت از تاریخچه در دسترس‌اند. می‌توانید آن‌ها را با هم یا جداگانه به اشتراک بگذارید یا صداهای ضبط‌شده را جدا از متن حذف کنید."
        )
        val dialog = popup("راهنمای استفاده", MobileIcon.FILE)
        for ((title, message) in instructions) {
            dialog.body.addView(style.text(title, 15, emphasis = true).apply { markHeading() })
            dialog.message(message)
            with(style) { dialog.body.space(12) }
        }
        dialog.primary("بستن", onClick = dialog::dismiss)
        showDialog(dialog)
    }

    private fun showWhatsNew() {
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val dialog = popup("تازه‌های آوانویس", MobileIcon.HISTORY)
        val cards = listOf(
            Triple(MobileIcon.QUEUE, "تفکیک گویندگان هر فایل", "پس از آماده‌شدن مدل، تفکیک را از کارت هر فایل در صف روشن یا خاموش کنید. نوبت‌ها در نمای گفت‌وگو در دسترس‌اند."),
            Triple(MobileIcon.MIC, "تایپ صوتی در کیبورد", "با مدل آوا در پیام‌رسان‌ها و برنامه‌های دیگر حرف بزنید تا متن در کادر فعال نوشته شود."),
            Triple(MobileIcon.SPEAKER, "ضبط صدای سیستم", "صدای پخشِ برنامه‌های سازگار را ضبط و هم‌زمان تبدیل کنید. افزودن میکروفون اختیاری است."),
            Triple(MobileIcon.EDIT, "پنجره‌های آوانویس", "نام‌گذاری ضبط، گزارش فنی و انتخاب فایل‌های صوتی ظاهر یکپارچه دارند. حجم هر فایل در فهرست حذف دیده می‌شود."),
        )
        dialog.body.addView(style.status("نسخهٔ ${fa(version)}"), LinearLayout.LayoutParams(WRAP, WRAP))
        with(style) { dialog.body.space(10) }
        cards.forEachIndexed { index, (icon, label, text) ->
            val feature = style.column().apply {
                background = style.shape(MobileColors.raised, 17)
                val pad = style.dp(13)
                setPadding(pad, pad, pad, pad)
                addView(style.text(label, 16, MobileColors.mint, true).apply {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(style.glyph(icon, MobileColors.mint), null, null, null)
                    compoundDrawablePadding = style.dp(8)
                })
                with(style) { space(4) }
                addView(style.text(text, 14))
            }
            dialog.body.addView(feature)
            if (index < cards.lastIndex) with(style) { dialog.body.space(10) }
        }
        dialog.primary("بستن", onClick = dialog::dismiss)
        dialog.secondary("تنظیم تایپ صوتی") {
            dialog.dismiss()
            navigate(Page.SETTINGS)
            scroll.post { scroll.scrollTo(0, 0) }
        }
        showDialog(dialog)
    }

    private fun drawUpdates(snapshot: AppSnapshot) {
        heading("به‌روزرسانی اندروید")
        gap(10)
        val panel = style.card()
        val state = updater.state
        val release = state.release
        panel.addView(style.text("نسخهٔ نصب‌شده  ${fa(updater.version)}", 15, MobileColors.muted))
        if (release != null) panel.addView(style.text("نسخهٔ ${fa(release.version)} آماده است", 19, emphasis = true))
        with(style) { panel.space(9) }
        panel.addView(style.text("پس از انتخاب نصب، اندروید آوانویس را می‌بندد و نسخهٔ جدید را روی همین برنامه نصب می‌کند. تاریخچه و مدل‌ها می‌مانند.", 14))
        panel.addView(style.text("پس از نصب، آوانویس تلاش می‌کند نسخهٔ جدید را خودکار باز کند. اگر گوشی تأیید نصب خواست، آن را تأیید کنید. اگر برنامه باز نشد، از اعلان یا آیکون آوانویس آن را باز کنید.", 14, MobileColors.muted))
        with(style) { panel.space(11) }
        val busy = snapshot.active || snapshot.recording || snapshot.dictating || snapshot.live != null || snapshot.model.downloading ||
            snapshot.speakers.installing != null ||
            snapshot.queue.any { it.status == JobStatus.IMPORTING }
        if (state.checking) panel.addView(style.text("در حال بررسی گیت‌هاب…", 14, MobileColors.muted))
        when (state.stage) {
            AndroidUpdates.Stage.IDLE -> if (release != null) {
                panel.addView(style.button("دانلود به‌روزرسانی", ButtonStyle.PRIMARY, MobileIcon.DOWN,
                    enabled = !state.checking) { updater.download() })
            }
            AndroidUpdates.Stage.DOWNLOAD -> {
                updateProgress = progress(panel, "دانلود فایل نصب", state.percent)
                updateBarStage = state.stage
            }
            AndroidUpdates.Stage.READY -> {
                panel.addView(style.button("نصب به‌روزرسانی", ButtonStyle.PRIMARY, MobileIcon.PLAY,
                    enabled = !busy && !state.checking) { requestUpdateInstallation() })
                if (busy) panel.addView(style.text("پس از پایان ضبط، تبدیل یا دریافت مدل می‌توانید نصب کنید.", 13, MobileColors.muted))
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    with(style) { panel.space(7) }
                    panel.addView(style.button("فعال‌کردن اعلان پایان نصب", ButtonStyle.SECONDARY) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), SHOW_UPDATE_NOTIFICATION)
                    })
                }
            }
            AndroidUpdates.Stage.INSTALL -> panel.addView(style.text("در حال نصب به‌روزرسانی…", 15, MobileColors.mint))
        }
        state.message?.let { panel.addView(style.text(it, 14, MobileColors.muted)) }
        if (state.stage != AndroidUpdates.Stage.INSTALL && state.stage != AndroidUpdates.Stage.DOWNLOAD) {
            with(style) { panel.space(8) }
            panel.addView(style.button("بررسی دوباره", ButtonStyle.SECONDARY, enabled = !state.checking) { updater.check() })
        }
        add(panel)
    }

    private fun refreshUpdate() {
        showInstallerConfirmation()
        if (detailId != null || page !in listOf(Page.TRANSCRIBE, Page.UPDATES)) return
        if (page == Page.UPDATES && updateBarStage == AndroidUpdates.Stage.DOWNLOAD &&
            updater.state.stage == updateBarStage) {
            updateProgress?.let { updateProgress(it, updater.state.percent) }
            return
        }
        pageOffsets[page] = scroll.scrollY
        render(keepDetailOffset = true)
    }

    private fun requestUpdateInstallation() {
        if (packageManager.canRequestPackageInstalls()) {
            updater.install()
        } else {
            toast("اجازهٔ نصب از این منبع را برای آوانویس فعال کنید.")
            launchForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                ALLOW_UPDATE_INSTALL)
        }
    }

    private fun showInstallerConfirmation() {
        if (resumed) updater.takeConfirmation()?.let(::launch)
    }

    private fun maybeNameRecording() {
        if (!resumed || activeDialog != null || isFinishing || isDestroyed) return
        val id = store.pendingRecordingName ?: return
        val recording = store.savedRecordings().firstOrNull { it.id == id } ?: return
        showRecordingNames(recording, newRecording = true)
    }

    private fun showRecordingNames(recording: SavedRecording, newRecording: Boolean) {
        val dialog = popup(recording.kind.label, if (recording.kind == InputKind.SYSTEM) MobileIcon.SPEAKER else MobileIcon.MIC)
        fun field(label: String, value: String): EditText {
            dialog.body.addView(style.text(label, 13, MobileColors.muted))
            return style.editor(value).apply {
                contentDescription = label
                filters = arrayOf(android.text.InputFilter.LengthFilter(100))
                dialog.body.addView(this, LinearLayout.LayoutParams(MATCH, WRAP))
            }
        }
        val audio = field("نام فایل صوتی", recording.audioTitle)
        with(style) { dialog.body.space(10) }
        val transcript = field("نام متن تبدیل‌شده", recording.textTitle)
        val start = newRecording && store.snapshot().queue.any { it.id == recording.id && it.status == JobStatus.WAITING }
        val error = dialog.formError()
        dialog.primary(if (start) "ذخیره و تبدیل" else "ذخیره") {
            if (!store.nameRecording(recording.id, audio.text.toString(), transcript.text.toString())) {
                showFormError(error, "ذخیرهٔ نام‌ها انجام نشد.")
            } else {
                dialog.dismiss()
                if (start) startTranscription(recording.id)
            }
        }
        showDialog(dialog) {
            if (newRecording && !isChangingConfigurations) store.dismissRecordingName(recording.id)
        }
    }

    private fun showReport() {
        val report = store.diagnostics.report()
        val dialog = popup("ارسال اختیاری گزارش فنی", MobileIcon.FILE)
        dialog.message("می‌توانید پیش از ارسال، محتوای گزارش را بررسی کنید.")
        with(style) { dialog.body.space(8) }
        dialog.body.addView(style.text(report, 12).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
            setTextIsSelectable(true)
            background = style.shape(MobileColors.background, 13, MobileColors.border)
            val inset = style.dp(12)
            setPadding(inset, inset, inset, inset)
        })
        dialog.primary("تأیید و ارسال") {
            dialog.dismiss()
            sendReport(report, true)
        }
        dialog.secondary("ذخیره") {
            dialog.dismiss()
            launchForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "AvaNevis-Android-report.json")
            }, WRITE_REPORT)
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun showFeedback() {
        val dialog = popup("ارسال نظر و پیشنهاد", MobileIcon.EDIT)
        val entry = style.editor(placeholder = "متن نظر", lines = 4).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
        }
        dialog.body.addView(entry)
        val error = dialog.formError()
        dialog.primary("تأیید و ارسال") {
            val text = entry.text.toString()
            if (text.isBlank()) showFormError(error, "نظر را وارد کنید.")
            else {
                dialog.dismiss()
                sendReport(store.diagnostics.feedback(text), false)
            }
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun sendReport(report: String, technical: Boolean) {
        EXPORTS.execute {
            val sent = runCatching { MobileSupport.send(report) }.isSuccess
            if (sent && technical) store.diagnostics.sent(report)
            runOnUiThread { if (!isDestroyed) toast(if (sent) "ارسال شد." else "ارسال انجام نشد.") }
        }
    }

    private fun guideKey(guide: InputGuide) = "hide_input_guide.${guide.name}"

    private fun guideHidden(guide: InputGuide) = getPreferences(MODE_PRIVATE).getBoolean(guideKey(guide), false)

    private fun addGuidePreference(dialog: MobileDialog, guide: InputGuide) {
        dialog.selection("دیگر نمایش نده") { hidden ->
            getPreferences(MODE_PRIVATE).edit().putBoolean(guideKey(guide), hidden).apply()
        }
    }

    private fun guideInput(guide: InputGuide, start: () -> Unit) {
        if (guideHidden(guide)) {
            start()
            return
        }
        val dialog = popup("راهنمای ${guide.title}", guide.icon)
        dialog.message(guide.explanation)
        addGuidePreference(dialog, guide)
        dialog.primary("ادامه") {
            dialog.dismiss()
            start()
        }
        dialog.secondary("انصراف")
        showDialog(dialog)
    }

    private fun requestRecording(live: Boolean = false) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            CaptureService.start(this, live)
            requestNotificationsForActiveWork(captureRequested = true)
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), if (live) RECORD_LIVE else RECORD_AUDIO)
        }
    }

    private fun chooseSystemAudio() {
        if (Build.VERSION.SDK_INT < 29) {
            val dialog = popup("ضبط صدای سیستم", MobileIcon.SPEAKER)
            dialog.message("ضبط صدای سیستم به اندروید ۱۰ یا جدیدتر نیاز دارد. می‌توانید فایل ضبط‌شده را برای تبدیل انتخاب کنید.")
            dialog.primary("بستن", onClick = dialog::dismiss)
            showDialog(dialog)
            return
        }
        if (!store.snapshot().model.ready) {
            toast("برای ضبط و تبدیل صدای سیستم، ابتدا مدل آوا را دریافت کنید.")
            return
        }
        val guide = InputGuide.SYSTEM
        val showGuide = !guideHidden(guide)
        val dialog = popup(if (showGuide) "راهنمای ضبط سیستم" else "تنظیم ضبط سیستم", MobileIcon.SPEAKER)
        if (showGuide) {
            dialog.message(guide.explanation)
            with(style) { dialog.body.space(6) }
        }
        dialog.message("آوانویس صدای پخش‌های مجاز دستگاه را روی گوشی تبدیل می‌کند. در پنجرهٔ بعدی، اندروید اجازهٔ اشتراک صفحه می‌خواهد. آوانویس تصویر صفحه را دریافت نمی‌کند.")
        with(style) { dialog.body.space(6) }
        dialog.message("بعضی برنامه‌های تماس یا کلاس آنلاین اجازهٔ ضبط صدا نمی‌دهند. پیش از ضبط جلسه، اجازهٔ شرکت‌کنندگان را بگیرید.")
        val microphone = dialog.selection("افزودن صدای میکروفون",
            "میکروفون آوانویس برای این ضبط جداگانه روشن می‌شود. بی‌صدا کردن میکروفون در برنامهٔ دیگر آن را خاموش نمی‌کند. اندروید ممکن است هنگام تماس دسترسی را قطع کند.")
        if (showGuide) addGuidePreference(dialog, guide)
        dialog.primary("ادامه و دریافت اجازه") {
            projectionMicrophone = microphone.isChecked
            dialog.dismiss()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                requestProjectionConsent()
            } else {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_SYSTEM_AUDIO)
            }
        }
        dialog.secondary("انصراف")
        showDialog(dialog)
    }

    private fun requestProjectionConsent() {
        if (projectionMicrophone == null || Build.VERSION.SDK_INT < 29) return
        val intent = runCatching { getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent() }.getOrNull()
        if (intent == null) {
            projectionMicrophone = null
            store.reportCaptureFailure(systemAudio = true)
        } else if (!launchForResult(intent, SYSTEM_AUDIO_CONSENT)) projectionMicrophone = null
    }

    private fun startTranscription(recordingId: String? = null) {
        store.start(recordingId)
        requestNotificationsForActiveWork()
    }

    private fun requestNotificationsForActiveWork(captureRequested: Boolean = false) {
        if (!captureRequested && !store.snapshot().active) return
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
        if (requestCode == RECORD_AUDIO || requestCode == RECORD_LIVE) {
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                requestRecording(requestCode == RECORD_LIVE)
            }
            else toast("برای ضبط صدا، دسترسی میکروفون لازم است.")
        }
        if (requestCode == RECORD_SYSTEM_AUDIO) {
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestProjectionConsent()
            else {
                projectionMicrophone = null
                toast("اندروید برای دریافت صدای سیستم اجازهٔ ضبط صدا می‌خواهد.")
            }
        }
        if (requestCode == VOICE_PERMISSION) {
            if (microphoneGranted()) enableVoice()
            else toast("برای تایپ صوتی، اجازهٔ میکروفون را در مجوزهای آوانویس فعال کنید.")
        }
        if (requestCode == SHOW_UPDATE_NOTIFICATION && page == Page.UPDATES) render()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            SYSTEM_AUDIO_CONSENT -> {
                val microphone = projectionMicrophone
                projectionMicrophone = null
                if (resultCode == RESULT_OK && data != null && microphone != null) {
                    CaptureService.startSystem(this, data, microphone)
                    requestNotificationsForActiveWork(captureRequested = true)
                } else if (microphone != null) toast("ضبط صدای سیستم آغاز نشد.")
            }
            PICK_MEDIA -> if (resultCode == RESULT_OK && data != null) {
                store.addMedia((clipUris(data.clipData) + listOfNotNull(data.data)).distinct())
            }
            PICK_MODEL -> if (resultCode == RESULT_OK) data?.data?.let { store.downloadModel(it) }
            PICK_SPEAKER_MODEL -> if (resultCode == RESULT_OK) data?.data?.let { store.installSpeakers(it) }
            WRITE_REPORT -> if (resultCode == RESULT_OK) data?.data?.let { target ->
                val bytes = store.diagnostics.report().toByteArray(Charsets.UTF_8)
                writeDocument(target) { output -> output.write(bytes) }
            }
            WRITE_AUDIO -> {
                val source = audioExportUri
                val target = data?.data
                if (resultCode == RESULT_OK && source != null && target != null) {
                    val context = applicationContext
                    writeDocument(target) { output -> requireNotNull(context.contentResolver.openInputStream(source)).use { it.copyTo(output) } }
                }
                audioExportUri = null
            }
            ALLOW_UPDATE_INSTALL -> if (packageManager.canRequestPackageInstalls()) updater.install()
            WRITE_DOCUMENT -> {
                val id = exportId
                val kind = exportKind
                val separate = exportConversation
                exportId = null
                exportKind = null
                exportConversation = false
                val uri = data?.data
                if (resultCode == RESULT_OK && id != null && kind != null && uri != null) {
                    val latest = result(store.snapshot(), id)
                    val transcript = if (separate) latest?.saved?.conversation?.let {
                        latest.copy(text = it.text(true), separated = true)
                    } else latest
                    if (transcript == null) toast("متن برای خروجی در دسترس نیست.") else saveExport(uri, kind, transcript)
                }
            }
        }
    }

    private fun writeDocument(uri: Uri, write: (java.io.OutputStream) -> Unit) {
        val context = applicationContext
        EXPORTS.execute {
            val done = runCatching { requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use(write) }.isSuccess
            runOnUiThread { if (!isDestroyed) toast(if (done) "فایل ذخیره شد." else "ذخیرهٔ فایل انجام نشد.") }
        }
    }

    private fun launch(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast("برنامه‌ای برای باز کردن این درخواست پیدا نشد.")
        }
    }

    private fun launchForResult(intent: Intent, request: Int): Boolean {
        return try {
            startActivityForResult(intent, request)
            true
        } catch (_: ActivityNotFoundException) {
            toast("مدیریت فایل روی این گوشی در دسترس نیست.")
            false
        }
    }

    private fun confirm(title: String, message: String, action: String, destructive: Boolean = false, onConfirm: () -> Unit) {
        val dialog = popup(title, if (destructive) MobileIcon.DELETE else MobileIcon.SETTINGS)
        dialog.message(message)
        dialog.primary(action, warning = destructive) {
            dialog.dismiss()
            onConfirm()
        }
        dialog.secondary("بازگشت")
        showDialog(dialog)
    }

    private fun popup(title: String, icon: MobileIcon? = null) = MobileDialog(this, style, title, icon)

    private fun showDialog(dialog: MobileDialog, afterClose: () -> Unit = {}) {
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            afterClose()
            if (resumed && !isDestroyed && !isFinishing) window.decorView.post { maybeNameRecording() }
        }
        dialog.show()
    }

    private fun showFormError(label: TextView, message: String) {
        label.text = message
        label.visibility = View.VISIBLE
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

    private fun dates(time: Long): String {
        val value = Date(time)
        val solar = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("fa-IR-u-ca-persian")).format(value)
        val gregorian = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("fa-IR-u-ca-gregory")).format(value)
        val clock = android.icu.text.SimpleDateFormat("HH:mm", Locale.forLanguageTag("fa-IR")).format(value)
        return "شمسی: $solar  ·  میلادی: $gregorian  ·  ساعت $clock"
    }

    private fun duration(millis: Long): String {
        val seconds = millis / 1000
        val formatted = if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        return fa(formatted)
    }

    private fun fa(value: Any): String = value.toString().map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private companion object {
        val EXPORTS = Executors.newSingleThreadExecutor()
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val PICK_MEDIA = 221
        const val WRITE_DOCUMENT = 222
        const val RECORD_AUDIO = 223
        const val RECORD_LIVE = 225
        const val PICK_MODEL = 226
        const val WRITE_REPORT = 227
        const val WRITE_AUDIO = 228
        const val ALLOW_UPDATE_INSTALL = 229
        const val SHOW_UPDATE_NOTIFICATION = 230
        const val SHOW_STATUS = 224
        const val RECORD_SYSTEM_AUDIO = 231
        const val SYSTEM_AUDIO_CONSENT = 232
        const val VOICE_PERMISSION = 233
        const val PICK_SPEAKER_MODEL = 234
    }
}
