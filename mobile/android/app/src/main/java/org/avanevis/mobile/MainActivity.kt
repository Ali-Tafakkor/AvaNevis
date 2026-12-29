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
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
class MainActivity : Activity() {
    private enum class Page(val label: String, val icon: MobileIcon) {
        TRANSCRIBE("تبدیل", MobileIcon.QUEUE),
        HISTORY("تاریخچه", MobileIcon.HISTORY),
        SETTINGS("تنظیمات", MobileIcon.SETTINGS),
        KEYBOARD("کیبورد آوانویس", MobileIcon.MIC),
        MODELS("مدل‌ها و زبان گفتار", MobileIcon.QUEUE),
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
            "می‌توانید ضبط را مکث کنید و ادامه دهید. پس از «پایان ضبط»، نام دلخواه را وارد کنید و زمان تبدیل را انتخاب کنید."),
        LIVE("تبدیل در لحظه", MobileIcon.MIC,
            "این گزینه صدای میکروفون را به متن تبدیل می‌کند. برای تبدیل صدای در حال پخش روی گوشی، حتی وقتی هدفون وصل است، «ضبط سیستم» را انتخاب کنید."),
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
    private var keyboardStyleButton: Button? = null
    private val keyboardPreferenceChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "samsung") keyboardStyleButton?.text = keyboardStyleTitle()
    }
    private var audioToSave: AudioExport.Output? = null
    private var exportWork: CompletableFuture<AudioExport.Prepared>? = null
    private var reportToSave: String? = null
    private var activeDialog: MobileDialog? = null
    private var projectionMicrophone: Boolean? = null
    private var selectingHistory = false
    private var historySection = HistorySection.CONVERSIONS
    private var browser = HistoryBrowser()
    private data class RetainedWork(
        val export: CompletableFuture<AudioExport.Prepared>?,
        val browser: HistoryBrowser,
        val draft: EditorDraft?,
        val selection: Set<String>?,
    )
    private val selectedHistory = linkedSetOf<String>()
    private var lastLayoutState: AppSnapshot? = null
    private var lastResult: ResultDetails? = null
    private val subPages = setOf(Page.KEYBOARD, Page.MODELS, Page.UPDATES)
    private var page = Page.TRANSCRIBE

    override fun onCreate(savedInstanceState: Bundle?) {
        UiPrefs.read(this)
        if (UiPrefs.light) setTheme(R.style.Theme_AvaLight)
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
        savedInstanceState?.getString("audioExportUri")?.let {
            val kind = savedInstanceState.getString("audioKind")?.let(InputKind::valueOf) ?: InputKind.FILE
            audioToSave = AudioExport.Output(Uri.parse(it), savedInstanceState.getString("originalUri")?.let(Uri::parse),
                kind, AudioExport.Action.SAVE)
        }
        reportToSave = savedInstanceState?.getString("reportToSave")
        val retained = lastNonConfigurationInstance as? RetainedWork
        exportWork = retained?.export
        retained?.browser?.let { browser = it }
        exportWork?.let(::observeExport)
        projectionMicrophone = savedInstanceState?.takeIf { it.containsKey("projectionMicrophone") }
            ?.getBoolean("projectionMicrophone")
        selectingHistory = retained?.selection != null
        historySection = HistorySection.entries.firstOrNull { it.name == savedInstanceState?.getString("historySection") }
            ?: HistorySection.CONVERSIONS
        retained?.selection?.let(selectedHistory::addAll)
        liveScrollId = savedInstanceState?.getString("liveScrollId")
        liveScrollPosition = savedInstanceState?.getInt("liveScrollPosition", -1)?.takeIf { it >= 0 }
        revealedLiveId = savedInstanceState?.getString("revealedLiveId")
        pageOffsets[page] = savedInstanceState?.getInt("pageOffset") ?: 0
        pendingKeyboardEnable = savedInstanceState?.getBoolean("pendingKeyboardEnable") == true
        if (savedInstanceState == null && isKeyboardSettings(intent)) page = Page.KEYBOARD
        createShell()
        if (savedInstanceState == null && intent.action == KeyboardCaptureService.HISTORY) openKeyboardHistory()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }
        render()
        if (savedInstanceState == null) importShare(intent)
        val info = packageManager.getPackageInfo(packageName, 0)
        val settings = getPreferences(MODE_PRIVATE)
        val build = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (retained?.draft != null) {
            restoreDraft(retained.draft)
        } else if (!isKeyboardSettings(intent) && info.lastUpdateTime > info.firstInstallTime && settings.getLong("seenBuild", -1L) != build) {
            showWhatsNew()
            settings.edit().putLong("seenBuild", build).apply()
        }
    }

    override fun onStart() {
        super.onStart()
        voicePreferences.registerOnSharedPreferenceChangeListener(keyboardPreferenceChanged)
        removeListener = store.addListener(::refresh)
        removeUpdateListener = updater.addListener(::refreshUpdate)
        refresh()
        updater.check(automatic = true)
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        if (pendingKeyboardEnable) {
            pendingKeyboardEnable = false
            if (voiceEnabled() && microphoneGranted()) setVoiceActive(true)
            else toast("فعال‌سازی کامل نشد. تایپ صوتی خاموش است.")
        } else if (page == Page.KEYBOARD && detailId == null) {
            pageOffsets[page] = scroll.scrollY
            render()
        }
        showInstallerConfirmation()
        maybeNameRecording()
        deliverExport()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        voicePreferences.unregisterOnSharedPreferenceChangeListener(keyboardPreferenceChanged)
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

    private fun isKeyboardSettings(intent: Intent) = intent.action == VoiceKeyboard.SETUP ||
        intent.action == VoiceKeyboard.OPTIONS || intent.component?.className == "$packageName.KeyboardSetup"

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == CaptureService.OPEN) navigate(Page.TRANSCRIBE)
        if (intent.action == KeyboardCaptureService.HISTORY) openKeyboardHistory()
        if (isKeyboardSettings(intent)) {
            navigate(Page.KEYBOARD)
            scroll.post { scroll.scrollTo(0, 0) }
        }
        importShare(intent)
    }

    override fun onRetainNonConfigurationInstance(): Any = RetainedWork(
        exportWork, browser, activeDialog?.takeIf { it.isShowing }?.captureDraft?.invoke(),
        selectedHistory.toSet().takeIf { selectingHistory },
    )

    private fun restoreDraft(draft: EditorDraft) {
        val saved = store.snapshot().history.firstOrNull { it.id == draft.id }
        when (draft.form) {
            EditorDraft.Form.TRANSCRIPT -> saved?.let { editResult(it, draft) }
            EditorDraft.Form.RENAME -> saved?.let { renameResult(it, draft.audio != null, draft) }
            EditorDraft.Form.RECORDING -> store.savedRecordings().firstOrNull { it.id == draft.id }?.let {
                showRecordingNames(it, draft.checked, draft)
            }
            EditorDraft.Form.ROW -> saved?.conversation?.let { conversation ->
                conversation.rows.firstOrNull { it.id == draft.rowId }?.let {
                    editConversationRow(saved.id, conversation, it, draft)
                }
            }
            EditorDraft.Form.SPEAKER -> saved?.conversation?.let { conversation ->
                if (draft.option in conversation.visibleSpeakers()) renameSpeaker(saved.id, conversation, draft.option, draft)
            }
            EditorDraft.Form.FEEDBACK -> showFeedback(draft)
            EditorDraft.Form.SEARCH -> showHistorySearch(draft)
        }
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
        outState.putString("audioExportUri", audioToSave?.uri?.toString())
        outState.putString("originalUri", audioToSave?.original?.toString())
        outState.putString("audioKind", audioToSave?.kind?.name)
        outState.putString("reportToSave", reportToSave)
        projectionMicrophone?.let { outState.putBoolean("projectionMicrophone", it) }
        outState.putString("historySection", historySection.name)
        outState.putString("liveScrollId", liveScrollId)
        outState.putInt("liveScrollPosition", liveScrollPosition ?: -1)
        outState.putString("revealedLiveId", revealedLiveId)
        outState.putBoolean("pendingKeyboardEnable", pendingKeyboardEnable)
        outState.putInt("pageOffset", if (detailId == null) scroll.scrollY else pageOffsets[page] ?: 0)
        super.onSaveInstanceState(outState)
    }

    // Android 13 and newer use the OnBackInvokedDispatcher registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) goBack()
    }

    private fun goBack() {
        when {
            detailId != null -> {
                detailId = null
                render()
            }
            page in subPages -> navigate(Page.SETTINGS)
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
            window.isNavigationBarContrastEnforced = !UiPrefs.light
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        window.decorView.layoutDirection = UiPrefs.direction
        // A recreated Activity can reuse a window which still has the previous theme's icon flags.
        fun applyBarContrast() {
            if (Build.VERSION.SDK_INT >= 30) {
                val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (UiPrefs.light) mask else 0, mask)
            } else {
                val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                val visibility = window.decorView.systemUiVisibility
                window.decorView.systemUiVisibility = if (UiPrefs.light) visibility or mask else visibility and mask.inv()
            }
        }
        applyBarContrast()
        val root = style.column().apply { background = GardenBackground(resources, UiPrefs.light) }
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
            setBackgroundColor(MobileColors.surface(MobileColors.panel))
        }
        body.addView(navigator, LinearLayout.LayoutParams(MATCH, WRAP))
        setContentView(root)
        root.post { if (!isDestroyed) applyBarContrast() }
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
        if (page == Page.HISTORY && destination != Page.HISTORY) {
            selectingHistory = false
            selectedHistory.clear()
            browser.applyQuery()
        }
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
        // Replacing a focused editor tears down its InputConnection and cancels dictation.
        // The store already rejects conflicting model operations while the mic is busy.
        if (page == Page.KEYBOARD && currentFocus is EditText &&
            lastLayoutState?.copy(dictating = snapshot.dictating, dictationId = snapshot.dictationId,
                history = snapshot.history) == layoutState(snapshot)) return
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
        keyboardStyleButton = null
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
            if (page in subPages) {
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
                Page.KEYBOARD -> drawKeyboardSettings()
                Page.MODELS -> drawModels(snapshot)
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
        val name = style.text("آوانویس", 23, emphasis = true)
        val badge = if (page == Page.TRANSCRIBE) style.status("پردازش روی گوشی") else null
        val available = style.dp(minOf(resources.configuration.screenWidthDp, 700) - 91)
        if (badge != null) {
            name.measure(0, 0)
            badge.measure(0, 0)
        }
        if (badge != null && name.measuredWidth + style.dp(8) + badge.measuredWidth > available) {
            toolbar.addView(style.column().apply {
                addView(name)
                addView(badge, LinearLayout.LayoutParams(WRAP, WRAP))
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        } else {
            toolbar.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (badge != null) toolbar.addView(badge)
        }
    }

    private fun drawNavigation() {
        navigator.visibility = View.VISIBLE
        Page.entries.filter { it !in subPages }.forEach { destination ->
            val selected = destination == page
            val color = if (selected) MobileColors.mint else MobileColors.muted
            val tab = style.button(destination.label, ButtonStyle.PLAIN) { navigate(destination) }.apply {
                val available = style.dp((minOf(resources.configuration.screenWidthDp, 700) - 24) / 3 - 16)
                if (destination == Page.TRANSCRIBE && UiPrefs.language == "en" && paint.measureText(text.toString()) > available) {
                    contentDescription = text
                    text = tr("خانه")
                }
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
            banner.addView(style.text(trf("نسخهٔ {0} آوانویس آماده است", fa(release.version)), 16, emphasis = true))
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
        heading("صف تبدیل", if (snapshot.queue.isEmpty()) null else trf("{0} فایل", fa(snapshot.queue.size)))
        gap(8)
        if (snapshot.queue.isEmpty()) {
            empty("صف خالی است", "فایل‌های اضافه‌شده و وضعیت تبدیل آن‌ها اینجا نمایش داده می‌شوند.", MobileIcon.FILE)
            return
        }

        val waiting = snapshot.queue.count { it.status == JobStatus.WAITING }
        val importing = snapshot.queue.any { it.status == JobStatus.IMPORTING }
        val controls = style.buttonRow()
        if (snapshot.active) {
            controls.addView(
                style.button("توقف تبدیل", ButtonStyle.SECONDARY, MobileIcon.STOP) { stopTranscription() },
                LinearLayout.LayoutParams(0, WRAP, 1f)
            )
        } else if (waiting > 0 || importing) {
            val label = when {
                importing -> "در حال افزودن فایل‌ها"
                !snapshot.model.ready -> trf("ابتدا مدل {0} را دریافت کنید", tr(snapshot.speechModel.label))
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
            add(style.button("آماده‌سازی مدل تفکیک گویندگان", ButtonStyle.PLAIN, MobileIcon.SETTINGS) { navigate(Page.MODELS) })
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
                intArrayOf(MobileColors.surface(MobileColors.green), MobileColors.surface(MobileColors.panel))).apply {
                cornerRadius = style.dp(25).toFloat()
                setStroke(style.dp(1), MobileColors.border)
            }
            clipToOutline = true
        }
        val intro = style.column().apply { setPadding(style.dp(17), style.dp(15), style.dp(17), 0) }
        val headline = style.text("صدا به متن", 30, emphasis = true).apply { markHeading() }
        intro.addView(headline)
        intro.addView(style.text(trf("تبدیل فایل صوتی و ویدیویی با مدل {0}", tr(snapshot.speechModel.label)), 14, MobileColors.muted))
        hero.addView(intro)

        hero.addView(AvaWave(this), LinearLayout.LayoutParams(MATCH, style.dp(71)))

        val actions = style.column().apply { setPadding(style.dp(14), 0, style.dp(14), style.dp(14)) }
        val capturing = snapshot.recording || snapshot.live != null
        val idle = !capturing && !snapshot.active && !snapshot.dictating && !snapshot.model.downloading &&
            snapshot.speakers.installing == null
        if (!snapshot.model.ready) {
            if (snapshot.model.downloading) {
                modelProgress = progress(actions, trf("دریافت مدل {0}", tr(snapshot.speechModel.label)), snapshot.model.progress)
                actions.addView(style.button("لغو دریافت مدل", ButtonStyle.PLAIN) { store.cancelDownload() })
            } else {
                actions.addView(style.button(trf("دریافت مدل {0}", tr(snapshot.speechModel.label)), ButtonStyle.PRIMARY, MobileIcon.DOWN,
                    enabled = idle) { store.downloadModel() },
                    LinearLayout.LayoutParams(MATCH, WRAP))
            }
            snapshot.model.error?.let {
                actions.addView(style.text(it, 13, MobileColors.warning))
                if (idle) actions.addView(style.button("نصب مدل از ZIP", ButtonStyle.PLAIN, onClick = ::pickModel))
            }
            with(style) { actions.space(9) }
        }
        fun inputRow(right: Button, left: Button) {
            val row = style.buttonRow()
            row.addView(right, LinearLayout.LayoutParams(0, MATCH, 1f).apply { marginEnd = style.dp(12) })
            row.addView(left, LinearLayout.LayoutParams(0, MATCH, 1f))
            actions.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }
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
            val paused = snapshot.recordingPaused
            val header = style.row()
            header.addView(style.text(if (paused) "ضبط در حالت مکث است." else "در حال ضبط میکروفون", 15,
                MobileColors.mint, true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            header.addView(android.widget.Chronometer(this).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                typeface = style.face(true)
                textSize = 17f
                setTextColor(MobileColors.text)
                base = android.os.SystemClock.elapsedRealtime() - store.recordedMillis()
                if (!paused) start()
            })
            status.addView(header)
            if (!paused) {
                status.addView(RecordingMeter(this, store::microphoneLevel), LinearLayout.LayoutParams(MATCH, style.dp(39)))
                status.addView(style.text("ضبط با خروج از صفحه یا خاموش شدن نمایشگر ادامه دارد. از اعلان یا همین‌جا آن را پایان دهید.", 13, MobileColors.muted))
            }
            with(style) { status.space(8) }
            val controls = style.buttonRow()
            addAction(controls, if (paused) "ادامه" else "مکث", if (paused) MobileIcon.MIC else MobileIcon.PAUSE) {
                store.toggleRecordingPause()
            }
            addAction(controls, "لغو ضبط", MobileIcon.STOP) {
                confirm("لغو ضبط", "صدای این ضبط ذخیره نمی‌شود.", "لغو ضبط", destructive = true) { store.stopRecording(false) }
            }
            status.addView(controls)
            actions.addView(status)
        }
        actions.addView(style.button(trf("زبان تبدیل   ·   {0}", tr(snapshot.language.label)), ButtonStyle.PLAIN,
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
        if (live != null && !live.paused && !live.finishing) live.systemAudio?.let { audio ->
            val warning = audio.playback.needsAttention
            card.addView(style.text(audio.playback.label, 14, if (warning) MobileColors.warning else MobileColors.mint, true))
            if (warning) {
                card.addView(style.text("پخش را در برنامهٔ مبدأ بررسی کنید. اگر آن برنامه اجازهٔ ضبط نمی‌دهد، فایل صوتی را وارد کنید.",
                    13, MobileColors.muted))
            }
            card.addView(style.text(audio.microphone.label, 13, MobileColors.muted))
        }
        if (live == null && saved != null) {
            card.addView(style.text(saved.title, 15, emphasis = true, literal = true))
            card.addView(style.text(dates(saved.createdAt), 13, MobileColors.muted))
            card.addView(style.text(resultMetadata(saved), 13, MobileColors.muted))
        }
        val viewport = LiveTranscriptView(this, style)
        liveText = viewport
        val height = (resources.configuration.screenHeightDp * .34f).toInt().coerceIn(150, 320)
        card.addView(viewport, LinearLayout.LayoutParams(MATCH, style.dp(height)).apply { topMargin = style.dp(10) })
        viewport.showText(live?.text?.ifBlank { tr("متن با شروع گفتار نمایش داده می‌شود.") } ?: saved?.text.orEmpty(),
            restore = true, position = liveScrollPosition)
        if (live == null && saved != null) {
            card.addView(style.button("مشاهدهٔ متن و صوت", ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(saved.id) })
        } else if (live != null && !live.finishing) {
            if (live.kind == InputKind.SYSTEM) {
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
            val controls = style.buttonRow()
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
        card.addView(style.text(saved?.title ?: item.title, 14, MobileColors.muted, literal = true))
        if (item.status == JobStatus.WAITING && item.supportsSpeakerSeparation && defaultSeparation != null) {
            val label = "تفکیک گویندگان این فایل"
            val toggle = Switch(this).apply {
                text = tr(label)
                contentDescription = "${tr(label)} · ${item.title}"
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
                val label = if (item.source == null) "مشاهدهٔ متن" else "مشاهدهٔ متن و صوت"
                controls.addView(style.button(label, ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(item.id) })
            } else if (item.status == JobStatus.WAITING) {
                val hasPrior = !active && queue.waitingNeighbor(index, -1) != null
                val hasNext = !active && queue.waitingNeighbor(index, 1) != null
                controls.addView(style.iconButton(MobileIcon.UP, trf("جابه‌جایی {0} به بالا", item.title), hasPrior) { store.move(item.id, -1) })
                controls.addView(style.iconButton(MobileIcon.DOWN, trf("جابه‌جایی {0} به پایین", item.title), hasNext) { store.move(item.id, 1) })
            }
            if (item.text.isBlank() && item.kind != InputKind.FILE && item.source != null) {
                controls.addView(style.iconButton(MobileIcon.DOWN, trf("ذخیره یا اشتراک‌گذاری صدای {0}", item.title)) {
                    recordingActions(item.source, item.title, item.kind)
                })
            }
            controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            if (!active) controls.addView(style.iconButton(MobileIcon.DELETE, trf("حذف {0} از صف", item.title)) { store.remove(item.id) })
            card.addView(controls, LinearLayout.LayoutParams(MATCH, WRAP))
            if (!active && item.source != null && item.status in setOf(JobStatus.FAILED, JobStatus.PARTIAL)) {
                if (item.status == JobStatus.PARTIAL && item.text.isNotBlank()) {
                    card.addView(style.text("با تبدیل دوباره، متن قبلی در تاریخچه می‌ماند.", 13, MobileColors.muted))
                }
                card.addView(style.button("تبدیل دوباره", ButtonStyle.PLAIN) { store.retry(item.id) })
            }
        }
        add(card)
    }

    private fun syncProgress(snapshot: AppSnapshot) {
        modelProgress?.let { updateProgress(it, snapshot.model.progress) }
        for (item in snapshot.queue) jobProgress[item.id]?.let { updateProgress(it, item.progress) }
        snapshot.live?.let { state ->
            val text = state.text.ifBlank { tr("متن با شروع گفتار نمایش داده می‌شود.") }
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
            contentDescription = tr(name)
        }
        parent.addView(indicator, LinearLayout.LayoutParams(MATCH, style.dp(7)).apply { topMargin = style.dp(5) })
        return ProgressViews(indicator, label).also { updateProgress(it, value) }
    }

    private fun updateProgress(views: ProgressViews, value: Int) {
        val progress = value.coerceIn(0, 100)
        if (views.bar.progress != progress) views.bar.progress = progress
        val label = trf("{0}٪", fa(progress))
        if (views.label.text != label) views.label.text = tr(label)
    }

    private fun openKeyboardHistory() = showHistorySection(HistorySection.KEYBOARD)

    private fun showHistorySection(section: HistorySection) {
        if (page != Page.HISTORY && detailId == null) pageOffsets[page] = scroll.scrollY
        page = Page.HISTORY
        detailId = null
        historySection = section
        browser.applyQuery()
        pageOffsets[Page.HISTORY] = 0
        finishHistorySelection()
    }

    private fun showHistorySearch(draft: EditorDraft? = null) {
        val dialog = popup("جست‌وجو در تاریخچه", MobileIcon.SEARCH)
        val entry = style.editor(browser.query.text, "نام، متن یا گوینده").apply {
            contentDescription = tr("نام، متن یا گوینده")
            filters = arrayOf(android.text.InputFilter.LengthFilter(120))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        dialog.body.addView(entry)
        with(style) { dialog.body.space(10) }
        val filters = HistoryFilter.entries.filter {
            it != HistoryFilter.CONVERSATION || historySection == HistorySection.CONVERSIONS
        }
        val picker = android.widget.Spinner(this).apply {
            contentDescription = tr("نوع نتیجه")
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                filters.map { tr(it.label) })
            setSelection((draft?.option ?: filters.indexOf(browser.query.filter)).coerceIn(filters.indices))
        }
        dialog.body.addView(picker, LinearLayout.LayoutParams(MATCH, style.dp(48)))
        dialog.captureDraft = { EditorDraft(EditorDraft.Form.SEARCH, field = EditorDraft.Field(entry),
            option = picker.selectedItemPosition) }
        dialog.setOnShowListener { draft?.field?.restore(entry) }
        val submit = dialog.primary("نمایش نتایج") {
            dialog.dismiss()
            applyHistoryQuery(HistoryQuery(entry.text.toString().trim(), filters[picker.selectedItemPosition]))
        }
        entry.setOnEditorActionListener { _, action, _ ->
            action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH && submit.performClick()
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun applyHistoryQuery(query: HistoryQuery) {
        browser.applyQuery(query)
        pageOffsets[Page.HISTORY] = 0
        finishHistorySelection()
    }

    private fun historyPager() {
        if (browser.lastPage == 0) return
        fun turn(delta: Int) {
            browser.showPage(browser.page + delta)
            pageOffsets[Page.HISTORY] = 0
            render()
        }
        val pager = style.row()
        pager.addView(style.button("قبلی", ButtonStyle.PLAIN, enabled = browser.page > 0) { turn(-1) })
        pager.addView(style.text(trf("{0} از {1}", fa(browser.page + 1), fa(browser.lastPage + 1)), 14,
            MobileColors.muted).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP, 1f))
        pager.addView(style.button("بعدی", ButtonStyle.PLAIN, enabled = browser.page < browser.lastPage) { turn(1) })
        add(pager)
    }

    private fun drawHistory(snapshot: AppSnapshot) {
        val history = browser.find(snapshot.history, historySection)
        val files = store.savedRecordings().filter { historySection.includes(it.kind) && it.id != snapshot.dictationId }
        val busyIds = buildSet<String> {
            snapshot.live?.let { add(it.id) }
            snapshot.dictationId?.let { add(it) }
            if (snapshot.active) snapshot.queue.forEach { add(it.id) }
        }
        val eligible = history.mapNotNull { it.id.takeUnless(busyIds::contains) }.toSet()
        val keyboard = historySection == HistorySection.KEYBOARD
        heading("تاریخچه", trf("{0} متن", fa(history.size)))
        gap(8)
        val tabs = style.buttonRow().apply {
            background = style.shape(MobileColors.panel, 19, MobileColors.border)
            val inset = style.dp(4)
            setPadding(inset, inset, inset, inset)
        }
        for (section in HistorySection.entries) {
            val current = section == historySection
            val theme = if (current) ButtonStyle.PRIMARY else ButtonStyle.PLAIN
            tabs.addView(style.button(section.label, theme, section.icon) {
                if (!current) showHistorySection(section)
            }.apply {
                isSelected = current
                contentDescription = tr(if (section == HistorySection.KEYBOARD) "تاریخچهٔ تایپ صوتی کیبورد" else "تاریخچهٔ تبدیل‌ها")
                setPaddingRelative(style.dp(7), 0, style.dp(7), 0)
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        add(tabs)
        gap(10)
        val controls = style.buttonRow()
        var selection: HistorySelection? = null
        if (selectingHistory) {
            val delete = style.button("حذف انتخاب‌ها", ButtonStyle.SECONDARY, MobileIcon.DELETE, enabled = false) {
                val ids = selectedHistory.toSet()
                confirm("حذف از تاریخچه", trf("{0} متن از این بخش حذف می‌شود. فایل‌های صوتی در فهرست ضبط‌ها می‌مانند.", fa(ids.size)),
                    "حذف", destructive = true) {
                    if (store.deleteTranscripts(ids)) finishHistorySelection()
                    else toast("حذف انجام نشد. پس از پایان تبدیل دوباره تلاش کنید.")
                }
            }
            selection = HistorySelection(style, delete, selectedHistory, eligible)
            controls.addView(delete, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            addAction(controls, "انصراف", MobileIcon.BACK) { finishHistorySelection() }
        } else {
            addAction(controls, "جست‌وجو و فیلتر", MobileIcon.SEARCH) { showHistorySearch() }
            val canManageFiles = files.isNotEmpty() && !browser.query.active
            controls.addView(style.button("مدیریت", ButtonStyle.SECONDARY, MobileIcon.SETTINGS,
                enabled = eligible.isNotEmpty() || canManageFiles) {
                val dialog = popup("مدیریت تاریخچه", MobileIcon.HISTORY)
                if (eligible.isNotEmpty()) dialog.choice(
                    if (browser.query.active) "حذف از نتایج جست‌وجو" else "حذف تاریخچه", MobileIcon.DELETE
                ) {
                    selectingHistory = true
                    pageOffsets[page] = 0
                    render()
                }
                if (canManageFiles) dialog.choice("حذف فایل‌ها", MobileIcon.DELETE) { chooseRecordingsToDelete(files) }
                dialog.secondary("بستن")
                showDialog(dialog)
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        add(controls)
        if (browser.query.active) {
            val description = listOf(tr(browser.query.filter.label), browser.query.text)
                .filter(String::isNotEmpty).joinToString("  ·  ")
            add(style.text(description, 14, MobileColors.mint, literal = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (selection == null) add(style.button("پاک کردن فیلتر", ButtonStyle.PLAIN) { applyHistoryQuery(HistoryQuery()) })
        }
        if (selection != null) {
            add(selection.all)
        } else if (!browser.query.active) {
            gap(10)
            if (files.isNotEmpty()) {
                add(style.button(trf("صداهای ضبط‌شده  ·  {0}", fa(files.size)), ButtonStyle.SECONDARY, MobileIcon.SPEAKER) {
                    val dialog = popup("صداهای ضبط‌شده", MobileIcon.SPEAKER)
                    dialog.message("برای ذخیره یا اشتراک‌گذاری، یک ضبط را انتخاب کنید. ضبط‌های بدون متن هم اینجا هستند.")
                    for (file in files) {
                        val size = store.recordingBytes(file)?.let { fa(Formatter.formatShortFileSize(this, it)) }.orEmpty()
                        dialog.choice("${file.audioTitle}\n${tr(file.kind.label)}  ·  $size", MobileIcon.SPEAKER) {
                            recordingActions(file.source, file.audioTitle, file.kind)
                        }
                    }
                    dialog.secondary("بستن")
                    showDialog(dialog)
                })
                gap(10)
            }
        }
        if (history.isEmpty()) {
            if (browser.query.active) empty("نتیجه‌ای پیدا نشد", "عبارت جست‌وجو یا نوع نتیجه را تغییر دهید.", MobileIcon.SEARCH)
            else if (keyboard && files.isNotEmpty()) empty("متنی در این بخش نیست",
                "صداهای کیبورد را از «صداهای ضبط‌شده» باز کنید. می‌توانید آن‌ها را ذخیره یا ارسال کنید.", MobileIcon.SPEAKER)
            else if (keyboard) empty("هنوز تایپ صوتی ذخیره نشده است",
                if (KeyboardOptions(this).flag("archiveDictation"))
                    "با میکروفون کیبورد آوانویس صحبت کنید. هر متن با نام برنامه، تاریخ و ساعت ذخیره می‌شود."
                else "ذخیرهٔ دیکته در تنظیمات کیبورد خاموش است.", MobileIcon.MIC)
            else empty("هنوز متنی ذخیره نشده است", "نتیجهٔ کامل یا بخش آمادهٔ تبدیل ناتمام، خودکار اینجا ذخیره می‌شود.", MobileIcon.HISTORY)
            return
        }
        historyPager()
        val available = buildSet {
            files.forEach { add(it.id) }
            snapshot.queue.filter { it.source != null }.forEach { add(it.id) }
        }
        for (record in browser.visible) {
            val card = style.card()
            val title = style.text(record.kind.label, 17, emphasis = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val top = style.row()
            if (selection != null) {
                val check = CheckBox(this).apply {
                    contentDescription = trf("انتخاب {0}", record.title)
                    minHeight = style.dp(48)
                    minWidth = style.dp(48)
                    buttonTintList = ColorStateList.valueOf(MobileColors.mint)
                }
                selection.bind(record.id, check)
                top.addView(check)
                if (check.isEnabled) card.setOnClickListener { check.toggle() }
            }
            top.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            val dictating = record.id == snapshot.dictationId
            if (dictating) top.addView(style.status("در حال دیکته"))
            else if (record.partial) top.addView(style.status("متن ناتمام", MobileColors.warning))
            card.addView(top)
            card.addView(style.text(dates(record.createdAt), 13, MobileColors.muted))
            card.addView(style.text(record.title, 15, emphasis = true, literal = true))
            card.addView(style.text(resultMetadata(record), 13, MobileColors.muted))
            card.addView(style.text(browser.query.preview(record), 14, MobileColors.muted, literal = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (!selectingHistory && !dictating) {
                val label = if (record.recordingSource == null && record.id !in available) "مشاهدهٔ متن" else "مشاهدهٔ متن و صوت"
                card.addView(style.button(label, ButtonStyle.PLAIN, MobileIcon.FILE) { openResult(record.id) })
            }
            add(card)
            gap(9)
        }
        historyPager()
    }

    private fun finishHistorySelection() {
        selectingHistory = false
        selectedHistory.clear()
        render()
    }

    private fun chooseRecordingsToDelete(files: List<SavedRecording>) {
        if (files.isEmpty()) {
            toast("صدای ضبط‌شده‌ای برای حذف وجود ندارد.")
            return
        }
        val selected = linkedSetOf<String>()
        val dialog = popup("حذف فایل‌های صوتی", MobileIcon.DELETE)
        dialog.message(if (historySection == HistorySection.KEYBOARD) "فقط صداهای تایپ صوتی کیبورد" else "ضبط‌های بخش تبدیل‌ها")
        val proceed = dialog.primary("ادامه", enabled = false) {
            dialog.dismiss()
            confirm("حذف صدای ضبط‌شده",
                trf("{0} فایل ضبط‌شده از فضای آوانویس پاک می‌شود. متن‌ها در تاریخچه می‌مانند.", fa(selected.size)),
                "حذف فایل‌ها", destructive = true) {
                if (store.deleteRecordings(selected)) {
                    // A recording may have neither a queue entry nor a transcript to trigger a redraw.
                    render()
                    toast("فایل‌های انتخاب‌شده حذف شدند.")
                } else toast("حذف انجام نشد. پس از پایان ضبط یا تبدیل دوباره تلاش کنید.")
            }
        }
        dialog.secondary("انصراف")
        val selection = HistorySelection(style, proceed, selected, files.map(SavedRecording::id).toSet())
        dialog.body.addView(selection.all)
        for (file in files) {
            val size = store.recordingBytes(file)?.let { fa(Formatter.formatShortFileSize(this, it)) } ?: "نامشخص"
            selection.bind(file.id, dialog.selection(file.audioTitle, file.kind.label, size))
        }
        showDialog(dialog)
    }

    private fun setVoiceActive(active: Boolean) {
        if (!active) {
            store.forgetPending()
            store.keyboardCapture?.let { store.finishKeyboard(it, partial = true) }
        }
        voicePreferences.edit().putBoolean(VOICE_ACTIVE, active).apply()
        if (page == Page.KEYBOARD && detailId == null) {
            pageOffsets[page] = scroll.scrollY
            render()
        }
    }

    private fun enableVoice() {
        when {
            !microphoneGranted() -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_PERMISSION)
            !voiceEnabled() -> confirm("افزودن کیبورد آوانویس",
                "در فهرست صفحه‌کلیدهای اندروید، «کیبورد آوانویس» را روشن کنید و به برنامه برگردید.",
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

    private fun keyboardStyleTitle() = tr("چیدمان و ظاهر") + "  ·  " +
        if (KeyboardOptions(this).skin == KeyboardSkin.GOOGLE) "Gboard" else "Samsung"

    private fun switchRow(title: String, on: Boolean, change: (Boolean) -> Unit = {}) =
        Switch(this).apply {
            text = tr(title)
            typeface = style.face(true)
            textSize = 14f
            minHeight = style.dp(50)
            switchPadding = style.dp(10)
            setTextColor(MobileColors.text)
            isChecked = on
            setOnClickListener { change(isChecked) }
        }

    private fun drawKeyboardSettings() {
        val options = KeyboardOptions(this)
        val systemEnabled = voiceEnabled()
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == voiceId()
        val setup = style.card()
        with(setup) {
            val header = style.row()
            header.addView(style.text("کیبورد آوانویس", 19, emphasis = true), LinearLayout.LayoutParams(0, WRAP, 1f))
            header.addView(style.status(when {
                selected -> "پیش‌فرض"
                systemEnabled -> "فعال"
                else -> "اختیاری"
            }))
            addView(header)
            addView(style.text("برای تایپ عادی به مجوز میکروفون و دسترس‌پذیری نیازی نیست. کیبورد فعلی‌تان را هم می‌توانید روشن نگه دارید.", 13, MobileColors.muted))
            with(style) { space(9) }
            addView(style.button(if (systemEnabled) "انتخاب کیبورد" else "فعال‌سازی در اندروید", ButtonStyle.PRIMARY) {
                if (systemEnabled) getSystemService(android.view.inputmethod.InputMethodManager::class.java).showInputMethodPicker()
                else confirm("فعال‌سازی کیبورد", "در صفحهٔ بعد، «کیبورد آوانویس» را روشن کنید. سپس به اینجا برگردید و «انتخاب کیبورد» را بزنید.", "باز کردن تنظیمات") {
                    openKeyboardSettings(Settings.ACTION_INPUT_METHOD_SETTINGS)
                }
            })
            if (selected) {
                with(style) { space(9) }
                addView(style.editor(placeholder = "اینجا کیبورد را امتحان کنید").apply {
                    isSaveEnabled = false
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                })
            }
        }
        add(setup)
        gap(12)
        val speech = style.card()
        with(speech) {
            addView(style.text("دیکته و حریم خصوصی", 17, emphasis = true))
            val enabled = voiceActive() && systemEnabled && microphoneGranted()
            addView(switchRow("تایپ صوتی در کیبورد", enabled).apply {
                // The permission and setup flow must finish before the switch stays on.
                setOnClickListener {
                    if (isChecked) {
                        isChecked = false
                        enableVoice()
                    } else setVoiceActive(false)
                }
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(switchRow("ذخیرهٔ صدا و متن دیکته", options.flag("archiveDictation")) { on ->
                options.setFlag("archiveDictation", on)
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(style.text("این انتخاب از دیکتهٔ بعدی اعمال می‌شود. با خاموش کردن آن، صدا و متن جدید در تاریخچه نمی‌مانند. موارد قبلی حذف نمی‌شوند.", 13, MobileColors.muted))
            if (voiceActive() && systemEnabled && microphoneGranted()) {
                if (KeyboardCaptureService.canNotify(this@MainActivity)) {
                    addView(Switch(this@MainActivity).apply {
                        text = tr("ادامهٔ ضبط هنگام قفل صفحه")
                        typeface = style.face(true)
                        textSize = 14f
                        minHeight = style.dp(48)
                        setTextColor(MobileColors.text)
                        isChecked = voicePreferences.getBoolean("backgroundVoice", true)
                        setOnCheckedChangeListener { _, enabled ->
                            voicePreferences.edit().putBoolean("backgroundVoice", enabled).apply()
                            if (!enabled) store.keyboardCapture?.let { store.finishKeyboard(it, partial = true) }
                        }
                    }, LinearLayout.LayoutParams(MATCH, WRAP))
                    addView(style.text("با قفل شدن گوشی، ضبط تا ۱۰ ثانیه سکوت ادامه دارد. از اعلان هم می‌توانید ضبط را تمام کنید.", 13, MobileColors.muted))
                } else {
                    addView(style.button("فعال‌سازی اعلان برای ضبط هنگام قفل", ButtonStyle.SECONDARY) {
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                            !getPreferences(MODE_PRIVATE).getBoolean("askedKeyboardNotification", false)) {
                            getPreferences(MODE_PRIVATE).edit().putBoolean("askedKeyboardNotification", true).apply()
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), SHOW_STATUS)
                        } else runCatching {
                            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                        }.onFailure { toast("اعلان‌های آوانویس را در تنظیمات گوشی روشن کنید.") }
                    })
                }
            }
        }
        add(speech)
        gap(12)
        val clipboard = style.card()
        with(clipboard) {
            addView(style.text("کلیپ‌بورد", 17, emphasis = true))
            addView(switchRow("تاریخچهٔ کلیپ‌بورد", options.flag(CLIP_HISTORY)) {
                options.setFlag(CLIP_HISTORY, it)
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(style.text(CLIP_NOTICE, 13, MobileColors.muted))
            with(style) { space(8) }
            addView(View(this@MainActivity).apply { setBackgroundColor(MobileColors.border) },
                LinearLayout.LayoutParams(MATCH, style.dp(1)))
            val active = voicePreferences.getLong(SCREENSHOT_SINCE, 0) > 0 && canReadScreenshots()
            addView(switchRow(SCREENSHOT_TITLE, active).apply {
                setOnClickListener {
                    if (!isChecked || canReadScreenshots()) {
                        enableScreenshots(isChecked)
                    } else {
                        isChecked = false
                        requestPermissions(screenshotPermissions(), SCREENSHOT_PERMISSION)
                    }
                }
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(style.text(SCREENSHOT_NOTICE, 13, MobileColors.muted))
            if (!canReadScreenshots() && voicePreferences.getBoolean("askedPhotos", false)) {
                addView(style.button("دسترسی عکس‌ها در تنظیمات گوشی", ButtonStyle.PLAIN) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }.onFailure { toast("دسترسی به عکس‌ها را از تنظیمات گوشی فعال کنید.") }
                })
            }
        }
        add(clipboard)
        gap(12)
        val typing = style.card()
        with(typing) {
            addView(style.text("شخصی‌سازی کیبورد", 17, emphasis = true))
            with(style) { space(9) }
            addView(style.button(keyboardStyleTitle(), ButtonStyle.SECONDARY, MobileIcon.SETTINGS) {
                keyboardOptions()
            }.also { keyboardStyleButton = it })
            with(style) { space(7) }
            addView(style.button("زبان‌ها و تایپ", ButtonStyle.SECONDARY, MobileIcon.EDIT) { keyboardOptions(true) })
            with(style) { space(10) }
            addView(style.text("میانبرهای ردیف اعداد", 14, MobileColors.mint, true))
            addView(style.text("کلید را نگه دارید. ۱ برای صفحهٔ اعداد، ۷ برای انتخاب همه، ۸ برای کپی همه و ۹ برای چسباندن.", 13, MobileColors.muted))
        }
        add(typing)
        if (systemEnabled) {
            gap(12)
            val system = style.card()
            with(system) {
                if (voiceActive() && microphoneGranted() && Build.VERSION.SDK_INT >= 30) {
                    addView(style.button("میانبر روی کیبوردهای دیگر", ButtonStyle.PLAIN, MobileIcon.MIC) {
                        confirm("میانبر اختیاری", tr(shortcutDescription) + " " +
                            tr("برای روشن یا خاموش کردن، «میانبر تایپ صوتی آوانویس» را در دسترس‌پذیری انتخاب کنید."), "باز کردن تنظیمات") {
                            openKeyboardSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        }
                    })
                }
                addView(style.button("مدیریت صفحه‌کلیدهای اندروید", ButtonStyle.PLAIN) {
                    openKeyboardSettings(Settings.ACTION_INPUT_METHOD_SETTINGS)
                })
            }
            add(system)
        }
    }

    private fun keyboardOptions(typing: Boolean = false) {
        val options = KeyboardOptions(this)
        val dialog = popup(if (typing) "زبان‌ها و تایپ" else "چیدمان و ظاهر", MobileIcon.SETTINGS)
        fun section(title: String) {
            with(style) { dialog.body.space(10) }
            dialog.body.addView(style.text(title, 15, emphasis = true))
        }
        fun choices(names: List<String>, current: Int, change: (Int) -> Unit) {
            val row = style.buttonRow()
            fun mark(index: Int) {
                for (i in names.indices) {
                    val button = row.getChildAt(i) as Button
                    val selected = index == i
                    button.isSelected = selected
                    button.setTextColor(if (selected) MobileColors.background else MobileColors.text)
                    button.background = style.touch(if (selected) MobileColors.mint else MobileColors.raised, 12)
                }
            }
            names.forEachIndexed { index, name ->
                row.addView(style.button(name, ButtonStyle.SECONDARY) {
                    mark(index)
                    change(index)
                }.apply {
                    textSize = 13f
                    setPadding(style.dp(3), 0, style.dp(3), 0)
                }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (index > 0) marginStart = style.dp(5) })
            }
            mark(current)
            dialog.body.addView(row)
        }
        fun option(title: String, key: String, details: String? = null): CheckBox {
            val box = dialog.selection(title, details)
            box.isChecked = options.flag(key)
            box.setOnCheckedChangeListener { _, checked -> options.setFlag(key, checked) }
            return box
        }
        if (!typing) {
            dialog.message("چیدمان آشنا را انتخاب کنید. تنظیمات بلافاصله ذخیره می‌شوند.")
            lateinit var numbers: CheckBox
            section("سبک کلیدها")
            choices(listOf("Gboard", "Samsung"), options.skin.ordinal) {
                options.skin = KeyboardSkin.entries[it]
                numbers.isChecked = options.numbers
            }
            section("ظاهر")
            choices(listOf("سیستم", "روشن", "تیره"), options.theme) { options.theme = it }
            section("ارتفاع کلیدها")
            choices(listOf("کوتاه", "معمولی", "بلند"), options.height + 1) { options.height = it - 1 }
            section("جای کیبورد")
            choices(listOf("چپ", "تمام عرض", "راست"), options.side + 1) { options.side = it - 1 }
            option("کنتراست زیاد", "contrast")
            numbers = dialog.selection("ردیف اعداد").apply {
                isChecked = options.numbers
                setOnCheckedChangeListener { _, checked -> options.setFlag(options.numberOption, checked) }
            }
        } else {
            section("زبان‌های کیبورد")
            dialog.message("در سبک سامسونگ روی کلید فاصله به چپ یا راست بکشید. در سبک گوگل کرهٔ زمین را بزنید.")
            for (language in Language.entries) {
                val key = "lang_" + language.code
                val check = dialog.selection(language.label)
                check.isChecked = options.flag(key)
                check.setOnCheckedChangeListener { _, checked ->
                    if (!checked && options.enabledLanguages.size <= 1) {
                        check.isChecked = true
                        toast("دست‌کم یک زبان را روشن بگذارید.")
                    } else {
                        options.setFlag(key, checked)
                        if (options.language !in options.enabledLanguages) options.language = options.enabledLanguages.first()
                    }
                }
            }
            section("تایپ")
            option("ارقام فارسی و عربی", "nativeDigits")
            option("لرزش کلیدها", "haptics")
            option("صدای کلیدها", "sound")
            option("نمایش کلید لمس‌شده", "preview")
            option("حرف بزرگ انگلیسی در آغاز جمله", "autoCaps")
            option("نقطه با دو بار فاصله", "doubleSpace")
            option("پیشنهاد واژه‌ها", "suggestions", "برای افزودن واژهٔ خودتان، پیشنهاد اول را نگه دارید.")
            option("اصلاح خودکار", "correct", "با فاصله اعمال می‌شود. بلافاصله با پس‌بر بازگردانید.")
            option("تایپ کشیدنی", "glide", "روی حروف بکشید و برای ثبت واژه و فاصله انگشت را بردارید. برای اتصال ادامهٔ واژه، نیم‌فاصله را بزنید.")
            option("فقط تایپ صوتی", "voiceOnly", "وقتی تایپ صوتی روشن است، پنل کوچک گفتار را نشان می‌دهد و پس از درج متن به کیبورد قبلی برمی‌گردد.")
            dialog.choice("پاک کردن واژه‌های شخصی", MobileIcon.DELETE) {
                confirm("حذف واژه‌ها", "واژه‌هایی که به فرهنگ شخصی اضافه کرده‌اید پاک شوند؟", "پاک کردن", destructive = true) {
                    KeyboardLexicon(applicationContext).clearWords()
                }
            }
        }
        dialog.primary("انجام شد", onClick = dialog::dismiss)
        showDialog(dialog) {
            if (!isDestroyed && !isFinishing && page == Page.KEYBOARD) {
                pageOffsets[page] = scroll.scrollY
                render()
            }
        }
    }

    private fun drawSettings(snapshot: AppSnapshot) {
        heading("تنظیمات")
        gap(10)
        val appearance = style.card()
        appearance.addView(style.text("نمایش و زبان", 18, emphasis = true))
        fun options(label: String, names: List<String>, current: Int, select: (Int) -> Unit) {
            with(style) { appearance.space(10) }
            appearance.addView(style.text(label, 13, MobileColors.muted))
            with(style) { appearance.space(4) }
            val row = style.buttonRow()
            names.forEachIndexed { index, name ->
                val selected = index == current
                val button = style.button(name, if (selected) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY) {
                    if (!selected) {
                        select(index)
                        recreate()
                    }
                }.apply {
                    if (label == "زبان برنامه") text = name
                    isSelected = selected
                    setPadding(style.dp(3), style.dp(5), style.dp(3), style.dp(5))
                    textSize = 14f
                }
                row.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                    if (index > 0) marginStart = style.dp(6)
                })
            }
            appearance.addView(row)
        }
        options("تم برنامه", listOf("خودکار", "روشن", "تیره"), UiPrefs.theme) {
            UiPrefs.save(this, mode = it)
        }
        val locales = listOf("fa", "en", "ar")
        options("زبان برنامه", listOf("فارسی", "English", "العربية"), locales.indexOf(UiPrefs.language)) {
            UiPrefs.save(this, locale = locales[it])
        }
        add(appearance)
        gap(12)
        val tools = style.card()
        fun setting(title: String, detail: String, icon: MobileIcon, target: Page) {
            val row = style.row().apply {
                background = style.touch(Color.TRANSPARENT, 14)
                minimumHeight = style.dp(70)
                setOnClickListener { navigate(target) }
            }
            row.addView(ImageView(this).apply {
                background = style.shape(MobileColors.deepGreen, 13)
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(style.glyph(icon, MobileColors.mint, 22))
            }, LinearLayout.LayoutParams(style.dp(42), style.dp(42)))
            val labels = style.column()
            labels.addView(style.text(title, 16, emphasis = true))
            labels.addView(style.text(detail, 13, MobileColors.muted))
            row.addView(labels, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = style.dp(12) })
            row.addView(ImageView(this).apply {
                setImageDrawable(style.glyph(MobileIcon.BACK, MobileColors.muted))
                rotation = 180f
            })
            tools.addView(row)
        }
        setting("کیبورد آوانویس", "تایپ، دیکته و ذخیرهٔ تاریخچه", MobileIcon.EDIT, Page.KEYBOARD)
        tools.addView(View(this).apply { setBackgroundColor(MobileColors.border) }, LinearLayout.LayoutParams(MATCH, style.dp(1)))
        setting("مدل‌ها و زبان گفتار", tr(snapshot.speechModel.label) + "  ·  " + tr(snapshot.language.label),
            MobileIcon.MIC, Page.MODELS)
        add(tools)
        gap(12)
        val actions = style.card()
        actions.addView(style.text("راهنما و پشتیبانی", 17, emphasis = true))
        val settingsActions = listOf(
            "تازه‌های نسخه" to ::showWhatsNew,
            "بررسی به‌روزرسانی" to { navigate(Page.UPDATES) },
            "پیش‌نمایش گزارش فنی" to ::showReport,
            "ارسال نظر و پیشنهاد" to { showFeedback() },
            "راهنمای استفاده" to ::showGuide,
        )
        settingsActions.forEachIndexed { index, (label, action) ->
            if (index != 0) actions.addView(View(this).apply { setBackgroundColor(MobileColors.border) }, LinearLayout.LayoutParams(MATCH, style.dp(1)))
            actions.addView(style.button(label, ButtonStyle.PLAIN, onClick = action).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, style.glyph(MobileIcon.FORWARD, MobileColors.muted), null)
                compoundDrawablePadding = style.dp(8)
            })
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
        about.addView(style.text(trf("نسخهٔ {0} اندروید", fa(updater.version)), 14, MobileColors.muted))
        add(about)
    }

    private fun drawModels(snapshot: AppSnapshot) {
        heading("مدل‌ها و زبان گفتار")
        gap(10)
        val modelIdle = !snapshot.active && !snapshot.recording && !snapshot.dictating &&
            snapshot.live == null && !snapshot.model.downloading && snapshot.speakers.installing == null
        val model = style.card()
        val top = style.row()
        top.addView(style.text("مدل تبدیل", 19, emphasis = true), LinearLayout.LayoutParams(0, WRAP, 1f))
        top.addView(style.status(if (snapshot.model.ready) "آماده" else "نیاز به دریافت"))
        model.addView(top)
        val models = style.buttonRow()
        SpeechModel.entries.forEach { choice ->
            val selected = choice == snapshot.speechModel
            val button = style.button(choice.label, if (selected) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
                enabled = modelIdle) { store.setSpeechModel(choice) }
            button.isSelected = selected
            models.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(4) })
        }
        model.addView(models)
        model.addView(style.text("مدل انتخاب‌شده برای فایل‌ها، ضبط، گفتار زنده و کیبورد استفاده می‌شود. برای عربی، آوا را انتخاب کنید.", 13, MobileColors.muted))
        with(style) { model.space(8) }
        model.addView(style.text("زبان تبدیل", 14, MobileColors.muted))
        val languages = style.buttonRow()
        for (language in Language.entries) {
            val selected = language == snapshot.language
            val button = style.button(language.label, if (selected) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
                enabled = modelIdle && snapshot.speechModel.supports(language)) { store.setLanguage(language) }
            button.isSelected = selected
            languages.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(4) })
        }
        model.addView(languages)
        if (modelIdle) {
            model.addView(style.button("نصب مدل از ZIP", ButtonStyle.PLAIN, onClick = ::pickModel))
        }
        with(style) { model.space(10) }
        when {
            snapshot.model.downloading -> {
                modelProgress = progress(model, trf("دریافت مدل {0}", tr(snapshot.speechModel.label)), snapshot.model.progress)
                model.addView(style.button("لغو دریافت مدل", ButtonStyle.PLAIN) { store.cancelDownload() })
            }
            !snapshot.model.ready -> model.addView(style.button(trf("دریافت مدل {0}", tr(snapshot.speechModel.label)), ButtonStyle.SECONDARY, MobileIcon.DOWN,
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
    }

    private fun drawSpeakerSettings(state: SpeakerStatus, idle: Boolean) {
        val card = style.card()
        card.addView(style.text("تفکیک گویندگان", 19, emphasis = true))
        card.addView(style.text("پس از تبدیل فایل فارسی، نوبت‌های گفت‌وگو با Nemotron و ERes2Net روی گوشی مشخص می‌شوند. تا هشت گوینده.", 14, MobileColors.muted))
        if (state.ready) {
            val toggle = Switch(this).apply {
                text = tr("پیش‌فرض تفکیک فایل‌های فارسی")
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
            val source = record.recordingSource ?: item?.source ?: store.savedRecordings().firstOrNull { it.id == id }?.source
            return ResultDetails(id, record.title, record.text, record.partial, record, source,
                id != snapshot.live?.id && (!snapshot.active || item == null))
        }
        if (item == null || item.text.isBlank()) return null
        return ResultDetails(id, item.title, item.text, item.status != JobStatus.COMPLETE, null, item.source, false)
    }

    private fun drawResult(result: ResultDetails) {
        heading("متن تبدیل‌شده")
        gap(7)
        val card = style.card()
        val headline = style.row()
        result.saved?.let { record ->
            headline.addView(style.iconButton(MobileIcon.EDIT, "تغییر نام") {
                val recording = store.savedRecordings().firstOrNull { it.id == result.id }
                if (recording != null) showRecordingNames(recording, newRecording = false)
                else renameResult(record, result.media != null)
            })
        }
        headline.addView(style.text(result.title, 18, emphasis = true, literal = true),
            LinearLayout.LayoutParams(0, WRAP, 1f))
        card.addView(headline)
        val metadata = style.row()
        metadata.addView(style.text(result.saved?.let { "${tr(it.language.label)}\n${dates(it.createdAt)}" }.orEmpty(),
            13, MobileColors.muted), LinearLayout.LayoutParams(0, WRAP, 1f))
        if (result.partial) metadata.addView(style.status("متن ناتمام", MobileColors.warning))
        card.addView(metadata)
        result.saved?.let {
            card.addView(style.text(resultMetadata(it), 13, MobileColors.muted))
        }
        with(style) { card.space(12) }
        val conversation = result.saved?.conversation
        val showConversation = conversation != null && conversationShown
        if (conversation != null) {
            val views = style.buttonRow()
            listOf(true to "گفت‌وگو", false to "متن ساده").forEach { (show, label) ->
                views.addView(style.button(label, if (show == showConversation) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY) {
                    conversationShown = show
                    render(keepDetailOffset = true)
                }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            }
            card.addView(views)
            with(style) { card.space(8) }
        }
        val topActions = style.buttonRow()
        result.media?.let { uri ->
            addAction(topActions, "ذخیرهٔ صدا", MobileIcon.DOWN) {
                chooseAudioFormat(uri, audioTitle(result), audioKind(result), AudioExport.Action.SAVE)
            }
        }
        addAction(topActions, "اشتراک‌گذاری", MobileIcon.SHARE) { chooseTextVersion(result, MobileIcon.SHARE, ::chooseShare) }
        card.addView(topActions)
        with(style) { card.space(7) }
        val more = style.buttonRow()
        addAction(more, "ذخیره متن", MobileIcon.DOWN) { chooseTextVersion(result, MobileIcon.DOWN, ::chooseExport) }
        if (result.saved != null && !showConversation) addAction(more, "ویرایش متن", MobileIcon.EDIT) { editResult(result.saved) }
        card.addView(more)
        add(card)
        gap(12)
        result.media?.let { uri ->
            val preview = MediaPreview(this, uri, style, audioTitle(result))
            mediaPreview = preview
            if (showConversation) preview.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                // Opening the timeline must not move the replay button out from under the user's finger.
                val delta = (bottom - top) - (oldBottom - oldTop)
                if (oldBottom > oldTop && delta > 0 && preview.replaying) {
                    scroll.post { if (mediaPreview === preview) scroll.scrollBy(0, delta) }
                }
            }
            add(preview)
            gap(10)
        }
        add(style.button("کپی متن", ButtonStyle.SECONDARY, MobileIcon.COPY) {
            copy(if (showConversation) conversation!!.text(false) else result.text)
        })
        gap(8)
        if (showConversation) drawConversation(result.id, requireNotNull(conversation))
        else add(style.card().apply {
            addView(style.text(result.text, 17, literal = true).apply {
                layoutDirection = if (result.saved?.language == Language.ENGLISH)
                    View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
                gravity = Gravity.START or Gravity.TOP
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
        val actions = style.buttonRow()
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
            top.addView(style.text(conversation.name(row.speaker), 16, MobileColors.mint, true, literal = true),
                LinearLayout.LayoutParams(0, WRAP, 1f))
            top.addView(style.text(fa(speakerTime(row.start)), 13, MobileColors.muted).apply {
                textDirection = View.TEXT_DIRECTION_LTR
            })
            card.addView(top)
            if (row.flags != 0 || row.reviewed) {
                val reasons = listOf(1 to "هم‌پوشانی", 2 to "شباهت امتیازها", 4 to "اطمینان کم", 8 to "گویندهٔ نامشخص")
                    .filter { row.flags and it.first != 0 }.joinToString(" · ") { tr(it.second) }
                card.addView(style.text(if (row.reviewed) "بازبینی شد" else reasons, 12, MobileColors.warning))
            }
            card.addView(style.text(row.text, 16, literal = true).apply { setTextIsSelectable(true) })
            val buttons = style.buttonRow()
            if (player != null) {
                lateinit var replay: Button
                fun display(playing: Boolean) {
                    replay.isSelected = playing
                    replay.text = tr(if (playing) "توقف" else "بازشنوی")
                    val icon = if (playing) MobileIcon.STOP else MobileIcon.PLAY
                    replay.setCompoundDrawablesRelativeWithIntrinsicBounds(style.glyph(icon, MobileColors.text), null, null, null)
                }
                replay = style.button("بازشنوی", ButtonStyle.SECONDARY, MobileIcon.PLAY) {
                    if (replay.isSelected) player.pausePlayback()
                    else {
                        display(true)
                        player.replay(row) { display(false) }
                    }
                }
                buttons.addView(replay, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = style.dp(6) })
            }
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
            pager.addView(style.text(trf("{0} از {1}", fa(conversationPage + 1), fa(lastPage + 1)), 14, MobileColors.muted).apply {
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

    private fun editConversationRow(id: String, conversation: Conversation, row: Conversation.Row, draft: EditorDraft? = null) {
        mediaPreview?.pausePlayback()
        val dialog = popup("ویرایش گفته", MobileIcon.EDIT)
        val choices = conversation.visibleSpeakers().map { it as Int? } + listOf(null)
        val index = choices.indexOf(conversation.speaker(row.speaker)).coerceAtLeast(0)
        val picker = android.widget.Spinner(this)
        picker.contentDescription = tr("گویندهٔ گفته")
        picker.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, choices.map(conversation::name))
        picker.setSelection(draft?.option?.takeIf { it in choices.indices } ?: index)
        dialog.body.addView(picker, LinearLayout.LayoutParams(MATCH, style.dp(48)))
        val entry = style.editor(row.text, lines = 4).apply { contentDescription = tr("متن گفته") }
        dialog.body.addView(entry)
        val reviewed = dialog.selection("بازبینی شد").apply { isChecked = draft?.checked ?: row.reviewed }
        dialog.captureDraft = {
            EditorDraft(EditorDraft.Form.ROW, id, EditorDraft.Field(entry), rowId = row.id,
                option = picker.selectedItemPosition, checked = reviewed.isChecked)
        }
        dialog.setOnShowListener { draft?.field?.restore(entry) }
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

    private fun renameSpeaker(id: String, conversation: Conversation, speaker: Int, draft: EditorDraft? = null) {
        val dialog = popup("نام گوینده", MobileIcon.EDIT)
        val entry = style.editor(conversation.name(speaker)).apply { contentDescription = tr("نام گوینده") }
        dialog.body.addView(entry)
        dialog.captureDraft = { EditorDraft(EditorDraft.Form.SPEAKER, id, EditorDraft.Field(entry), option = speaker) }
        dialog.setOnShowListener { draft?.field?.restore(entry) }
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            val name = entry.text.toString().trim()
            if (name.length !in 1..100 || name.any(Char::isISOControl)) {
                showFormError(error, "نام گوینده را در یک خط و حداکثر ۱۰۰ نویسه وارد کنید.")
            } else if (name == conversation.name(speaker) || saveConversation(id, conversation,
                    conversation.copy(speakers = conversation.speakers + (speaker to name)))) {
                dialog.dismiss()
            }
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun manageSpeakers(id: String, conversation: Conversation) {
        val dialog = popup("مدیریت گویندگان", MobileIcon.EDIT)
        val keys = conversation.visibleSpeakers()
        keys.forEach { speaker ->
            dialog.choice(trf("تغییر نام {0}", conversation.name(speaker)), MobileIcon.EDIT) {
                renameSpeaker(id, conversation, speaker)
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
        append(tr(record.modelLabel))
        record.durationMillis?.let { append(trf("   ·   مدت صوت {0}", duration(it))) }
        record.elapsedMillis?.let {
            val label = when (record.kind) {
                InputKind.KEYBOARD, InputKind.LIVE, InputKind.SYSTEM -> "مدت نشست"
                else -> "زمان تبدیل گفتار"
            }
            append("   ·   ${tr(label)} ${duration(it)}")
        }
        record.speakerElapsedMillis?.let { append("   ·   ${tr("زمان تفکیک")} ${duration(it)}") }
    }

    private fun EditText.watchName(changed: (String) -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable) = changed(s.toString())
        })
    }

    private fun nameFields(dialog: MobileDialog, audioTitle: String?, textTitle: String,
                           id: String, form: EditorDraft.Form, draft: EditorDraft?, newRecording: Boolean = false): Pair<EditText?, EditText> {
        val names = ResultNames(audioTitle, textTitle)
        fun field(label: String, value: String): EditText {
            dialog.body.addView(style.text(label, 13, MobileColors.muted))
            return style.editor(value).apply {
                contentDescription = tr(label)
                // A pasted filename may already contain an extension. Preserve IME spans
                // for normal edits and let a user type dotted names such as meeting.v2.
                val filenamePaste = android.text.InputFilter { source, start, end, dest, _, replaceEnd ->
                    if (end - start < 2 || replaceEnd != dest.length) null else {
                        val input = source.subSequence(start, end).toString()
                        ResultNames.stem(input).takeIf { it != input }
                    }
                }
                filters = arrayOf(filenamePaste, android.text.InputFilter.LengthFilter(100))
                setOnFocusChangeListener { _, focused ->
                    if (!focused) {
                        val current = text.toString()
                        val baseName = ResultNames.stem(current)
                        if (baseName != current) setText(baseName)
                    }
                }
            }
        }
        val audio = names.audio?.let { stem ->
            val editor = field("نام فایل صوتی", stem)
            // Keep the export suffix visible and out of the editable text, even in RTL.
            val row = style.row().apply {
                background = editor.background
                editor.background = null
                addView(editor, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(style.text(".mp3", 14, MobileColors.mint, literal = true).apply {
                    textDirection = View.TEXT_DIRECTION_LTR
                    setPaddingRelative(0, 0, style.dp(12), 0)
                })
            }
            dialog.body.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            with(style) { dialog.body.space(10) }
            editor
        }
        val transcript = field("نام متن تبدیل‌شده", names.transcript)
        dialog.body.addView(transcript, LinearLayout.LayoutParams(MATCH, WRAP))
        if (audio != null) {
            transcript.watchName(names::transcriptChanged)
            audio.watchName { value ->
                names.audioChanged(value)?.let { if (it != transcript.text.toString()) transcript.setText(it) }
            }
        }
        dialog.captureDraft = {
            EditorDraft(form, id, EditorDraft.Field(transcript), audio?.let { EditorDraft.Field(it) },
                option = if (names.linked) 1 else 0, checked = newRecording)
        }
        if (draft != null) dialog.setOnShowListener {
            if (draft.option == 0) names.unlink()
            if (audio != null) draft.audio?.restore(audio)
            draft.field.restore(transcript)
        }
        return audio to transcript
    }

    private fun renameResult(record: Transcript, hasAudio: Boolean = false, draft: EditorDraft? = null) {
        val dialog = popup("نام نتیجه", MobileIcon.EDIT)
        val (audio, entry) = nameFields(dialog, record.originalTitle.takeIf { hasAudio }, record.title,
            record.id, EditorDraft.Form.RENAME, draft)
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            if (store.renameTranscript(record.id, entry.text.toString(), audio?.text?.toString())) dialog.dismiss()
            else showFormError(error, "نام نتیجه ذخیره نشد. نام حداکثر ۱۰۰ نویسه باشد.")
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun editResult(record: Transcript, draft: EditorDraft? = null) {
        val dialog = popup("ویرایش متن", MobileIcon.EDIT)
        val entry = style.editor(record.text, lines = 4).apply {
            contentDescription = tr("متن تبدیل‌شده")
            layoutDirection = if (record.language == Language.ENGLISH) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        }
        dialog.captureDraft = { EditorDraft(EditorDraft.Form.TRANSCRIPT, record.id, EditorDraft.Field(entry)) }
        dialog.setOnShowListener { draft?.field?.restore(entry) }
        dialog.body.addView(entry)
        val error = dialog.formError()
        dialog.primary("ذخیره") {
            val text = entry.text.toString()
            if (text.isBlank()) {
                showFormError(error, "متن نمی‌تواند خالی باشد.")
            } else if (store.updateTranscript(record.id, text)) {
                dialog.dismiss()
            } else showFormError(error, "ذخیرهٔ تغییرات ممکن نبود. فضای آزاد دستگاه را بررسی کنید.")
        }
        dialog.secondary("لغو")
        showDialog(dialog)
    }

    private fun copy(text: String) {
        try {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(tr("آوانویس"), text))
            if (Build.VERSION.SDK_INT <= 32) toast("متن کپی شد.")
        } catch (_: RuntimeException) {
            toast("متن کپی نشد. ذخیرهٔ متن یا اشتراک‌گذاری را امتحان کنید.")
        }
    }

    private fun chooseShare(result: ResultDetails) {
        val media = result.media
        val dialog = popup("اشتراک‌گذاری", MobileIcon.SHARE)
        dialog.choice("متن تبدیل‌شده", MobileIcon.FILE) { shareText(result) }
        if (media != null) {
            dialog.choice("فایل صوتی", MobileIcon.SPEAKER) {
                chooseAudioFormat(media, audioTitle(result), audioKind(result), AudioExport.Action.SHARE)
            }
            dialog.choice("متن و فایل صوتی", MobileIcon.SHARE) {
                chooseAudioFormat(media, audioTitle(result), audioKind(result), AudioExport.Action.SHARE_TEXT, result)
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
        appendLine(trf("فایل صوتی: {0}", audioTitle(result)))
        append(tr("تبدیل‌شده با آوانویس"))
    }

    private fun shareText(result: ResultDetails) {
        if (exportWork != null || audioToSave != null) {
            toast("خروجی قبلی هنوز در حال آماده‌سازی است.")
            return
        }
        val context = applicationContext
        val text = structuredText(result)
        val name = fileTitle(result)
        val title = result.title
        observeExport(CompletableFuture.supplyAsync({
            try {
                AudioExport.Prepared(null, textShare = AudioExport.shareTranscript(context, text, name, title))
            } catch (_: Exception) {
                AudioExport.Prepared(null, "اشتراک‌گذاری متن انجام نشد. ذخیرهٔ متن را امتحان کنید.")
            }
        }, EXPORTS))
    }

    private fun audioKind(result: ResultDetails) = result.saved?.kind
        ?: store.snapshot().queue.firstOrNull { it.id == result.id }?.kind ?: InputKind.FILE

    private fun recordingActions(source: Uri, name: String, kind: InputKind) {
        val dialog = popup("فایل ضبط‌شده", MobileIcon.SPEAKER)
        dialog.body.addView(style.text(name, 14, MobileColors.muted, literal = true))
        val keyboardPlayer = if (kind == InputKind.KEYBOARD) MediaPreview(this, source, style, name) else null
        if (keyboardPlayer != null) {
            with(style) { dialog.body.space(8) }
            dialog.body.addView(keyboardPlayer)
            mediaPreview = keyboardPlayer
        }
        dialog.choice("ذخیرهٔ صدا", MobileIcon.DOWN) {
            chooseAudioFormat(source, name, kind, AudioExport.Action.SAVE)
        }
        dialog.choice("اشتراک‌گذاری صدا", MobileIcon.SHARE) {
            chooseAudioFormat(source, name, kind, AudioExport.Action.SHARE)
        }
        dialog.secondary("بستن")
        showDialog(dialog) {
            if (mediaPreview === keyboardPlayer) mediaPreview = null
        }
    }

    private fun chooseAudioFormat(source: Uri, name: String, kind: InputKind, action: AudioExport.Action,
        result: ResultDetails? = null) {
        fun start(useOriginal: Boolean) {
            if (exportWork != null || audioToSave != null) {
                toast("خروجی قبلی هنوز در حال آماده‌سازی است.")
                return
            }
            if (!useOriginal) toast("در حال آماده‌سازی فایل MP3")
            val context = applicationContext
            val diagnostics = store.diagnostics
            val text = result?.let(::structuredText)
            val textName = result?.let(::fileTitle)
            observeExport(CompletableFuture.supplyAsync({
                AudioExport.prepareOutput(context, diagnostics, source, name, kind, action, useOriginal,
                    text, textName, result?.title)
            }, EXPORTS))
        }
        val original = AudioExport.original(this, source, name) ?: return start(false)
        val format = original.lastPathSegment!!.substringAfterLast('.').uppercase()
        val dialog = popup("قالب فایل صوتی", MobileIcon.SPEAKER)
        dialog.choice("حجم کمتر  ·  \u2066MP3\u2069", MobileIcon.SPEAKER) { start(false) }
        dialog.choice(trf("فایل اصلی {0}  ·  بدون تبدیل", "\u2066$format\u2069"), MobileIcon.FILE) { start(true) }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    // The work survives rotation. Never launch a picker or a share sheet from a stopped Activity.
    private fun observeExport(work: CompletableFuture<AudioExport.Prepared>) {
        exportWork = work
        work.whenComplete { _, _ -> runOnUiThread { deliverExport() } }
    }

    private fun deliverExport() {
        val work = exportWork ?: return
        if (!resumed || !work.isDone || isDestroyed || isFinishing || activeDialog?.isShowing == true) return
        exportWork = null
        val prepared = try {
            work.join()
        } catch (_: java.util.concurrent.CompletionException) {
            toast("آماده‌سازی صدا انجام نشد. از تاریخچه، صداهای ضبط‌شده را باز کنید.")
            return
        }
        val output = prepared.output
        when {
            prepared.textShare != null -> {
                try {
                    startActivity(Intent.createChooser(prepared.textShare, tr("اشتراک‌گذاری متن")))
                } catch (_: RuntimeException) {
                    toast("اشتراک‌گذاری متن انجام نشد. ذخیرهٔ متن را امتحان کنید.")
                }
            }
            output == null -> toast(prepared.warning ?: "فایل صوتی ذخیره شد.")
            prepared.warning != null -> offerAudio(output, prepared.warning)
            else -> openAudio(output)
        }
    }

    private fun offerAudio(output: AudioExport.Output, message: String) {
        val dialog = popup("خروجی صدا", MobileIcon.SPEAKER)
        dialog.message(message)
        val label = output.format.uppercase()
        dialog.choice(trf("ذخیرهٔ {0}", tr(label)), MobileIcon.DOWN) {
            openAudio(output.copy(action = AudioExport.Action.SAVE, text = null))
        }
        val share = if (output.text == null) AudioExport.Action.SHARE else AudioExport.Action.SHARE_TEXT
        val shareLabel = if (output.text == null) trf("اشتراک‌گذاری {0}", tr(label)) else trf("اشتراک‌گذاری متن و {0}", tr(label))
        dialog.choice(shareLabel, MobileIcon.SHARE) { openAudio(output.copy(action = share)) }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun openAudio(output: AudioExport.Output) {
        val save = output.action == AudioExport.Action.SAVE
        val diagnostics = store.diagnostics
        try {
            AudioExport.file(this, output.uri)
            if (save) {
                audioToSave = output
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = AudioExport.mime(output.uri)
                    putExtra(Intent.EXTRA_TITLE, output.uri.lastPathSegment)
                }, WRITE_AUDIO)
            } else {
                val intent = AudioExport.shareIntent(output.uri, output.text, output.title)
                startActivity(Intent.createChooser(intent, tr("اشتراک‌گذاری")))
            }
            diagnostics.audioExport(output.kind, output.action, output.format, if (save) "started" else "ready", "request")
        } catch (failure: Exception) {
            audioToSave = null
            diagnostics.audioExport(output.kind, output.action, output.format, "failed", "request", failure)
            val original = output.original
            if (original != null && original != output.uri) {
                offerAudio(output.copy(uri = original), "باز کردن خروجی MP3 ممکن نشد. فایل اصلی را امتحان کنید.")
            } else toast(if (save) "فایل یا مدیریت فایل در دسترس نیست." else "اشتراک‌گذاری صدا ممکن نشد. ذخیرهٔ صدا را امتحان کنید.")
        }
    }

    private fun finishAudioSave(resultCode: Int, target: Uri?) {
        val output = audioToSave ?: return
        audioToSave = null
        val diagnostics = store.diagnostics
        if (resultCode != RESULT_OK || target == null) {
            val cancelled = resultCode == RESULT_CANCELED
            diagnostics.audioExport(output.kind, output.action, output.format, if (cancelled) "cancelled" else "failed", "request")
            if (!cancelled) toast("محل ذخیره در دسترس نیست.")
            return
        }
        val context = applicationContext
        observeExport(CompletableFuture.supplyAsync({
            try {
                AudioExport.save(context, output.uri, target)
                diagnostics.audioExport(output.kind, output.action, output.format, "completed", "transfer")
                AudioExport.Prepared(null)
            } catch (failure: Exception) {
                diagnostics.audioExport(output.kind, output.action, output.format, "failed", "transfer", failure)
                val alternative = if (output.original != null) output.copy(uri = output.original) else output
                val message = if (alternative.uri == output.uri) "ذخیره نشد. مقصد دیگری انتخاب کنید یا صدا را به اشتراک بگذارید."
                    else "ذخیرهٔ MP3 انجام نشد. می‌توانید فایل اصلی را در محل دیگری ذخیره کنید یا بفرستید."
                AudioExport.Prepared(alternative, message)
            }
        }, EXPORTS))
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
                DocumentOutput.open(context, uri).use { stream ->
                    when (kind) {
                        Export.MARKDOWN -> stream.write(TranscriptExport.markdown(result.text).toByteArray(Charsets.UTF_8))
                        Export.PDF -> TranscriptPdf.write(context, stream, result.text, language)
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
        val name = ResultNames.stem(result.title)
        if (!result.separated) return AudioExport.safeStem(name)
        val base = AudioExport.safeStem(name, maxChars = 86, maxBytes = 180)
        return AudioExport.safeStem(trf("{0} - تفکیک گویندگان", base))
    }

    private fun pickModel() = launchForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "application/zip"
    }, PICK_MODEL)

    private fun chooseFiles() = launchForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        type = "*/*"
        addCategory(Intent.CATEGORY_OPENABLE)
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }, PICK_MEDIA)

    private fun showGuide() {
        val instructions = listOf(
            "آماده‌سازی مدل" to "در تنظیمات، آوا یا شنوا ریزه را انتخاب و دریافت کنید. هر دو فارسی و انگلیسی را می‌شناسند. عربی به بستهٔ جداگانهٔ آوا نیاز دارد.",
            "تبدیل فایل" to "یک یا چند فایل انتخاب کنید یا آن‌ها را از برنامه‌ای دیگر با آوانویس به اشتراک بگذارید. در صف می‌توانید ترتیب فایل‌های در انتظار را عوض کنید.",
            "تفکیک گویندگان" to "در تنظیمات بستهٔ تفکیک را نصب کنید و تفکیک فایل‌های فارسی را روشن کنید. در نمای گفت‌وگو، گفته‌ها را بازشنوی کنید و نام و متن هر ردیف را ویرایش کنید.",
            "ضبط میکروفون و تبدیل در لحظه" to "پس از ضبط، می‌توانید MP3 یا فایل اصلی را ذخیره کنید یا بفرستید. در تاریخچه، «صداهای ضبط‌شده» حتی بدون متن در دسترس است.",
            "ضبط صدای سیستم" to "در اندروید ۱۰ به بالا، آوانویس صدای پخش‌هایی را تبدیل می‌کند که اجازهٔ ضبط دارند. بعضی برنامه‌های تماس یا کلاس آنلاین ضبط را محدود می‌کنند. افزودن میکروفون اختیاری و وابسته به دسترسی اندروید است.",
            "کیبورد آوانویس" to "کیبورد آوانویس را در تنظیمات اندروید روشن و انتخاب کنید. برای تغییر زبان در سبک گوگل کرهٔ زمین را بزنید و در سبک سامسونگ روی فاصله بکشید. برای جابه‌جایی مکان‌نما در سامسونگ، اول فاصله را نگه دارید و بعد بکشید. آیکون کیبورد کنار میکروفون فهرست کیبوردهای اندروید را باز می‌کند.",
            "تایپ صوتی" to "میکروفون را بزنید و به زبان کیبورد صحبت کنید. ذخیرهٔ صدا و متن اختیاری است.",
            "ضبط هنگام قفل" to "با اعلان فعال، ضبط کیبورد هنگام قفل تا ۱۰ ثانیه سکوت ادامه می‌یابد. برای درج ادامهٔ گفتار به همان برنامه برگردید. کادرهای خصوصی در تاریخچه ثبت نمی‌شوند.",
            "کلیپ‌بورد و GIF" to "ثبت موقت متن‌های کپی‌شده را در پنل کلیپ‌بورد روشن کنید. برای ارسال GIF ابتدا فایل را از گوشی انتخاب کنید، سپس در همان برنامه دوباره GIF را بزنید.",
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
            Triple(MobileIcon.SPEAKER, "ضبط با هدفون", "هنگام تغییر مسیر صدا، آوانویس برای اتصال دوباره تلاش می‌کند. در ضبط سیستم، وضعیت دریافت صدا را زیر موج ببینید."),
            Triple(MobileIcon.MIC, "تکرارها در گفتار", "تشخیص جمله‌های تکراری در فایل و تبدیل زنده بهبود یافته است."),
            Triple(MobileIcon.EDIT, "ادامهٔ تایپ با حروف", "بعد از تایپ نشانه و رفتن به خط بعد، کیبورد به حروف برمی‌گردد. اشتراک متن انتخابی هم بازبینی شده است."),
            Triple(MobileIcon.SETTINGS, "پس‌زمینه‌های تازه", "طرح گل‌وبوته با تم روشن و تیره و جهت صفحه هماهنگ می‌شود."),
        )
        dialog.body.addView(style.status(trf("نسخهٔ {0}", fa(version))), LinearLayout.LayoutParams(WRAP, WRAP))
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
        dialog.secondary("تاریخچه") {
            dialog.dismiss()
            navigate(Page.HISTORY)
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
        panel.addView(style.text(trf("نسخهٔ نصب‌شده  {0}", fa(updater.version)), 15, MobileColors.muted))
        if (release != null) panel.addView(style.text(trf("نسخهٔ {0} آماده است", fa(release.version)), 19, emphasis = true))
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

    private fun showRecordingNames(recording: SavedRecording, newRecording: Boolean, draft: EditorDraft? = null) {
        val dialog = popup(recording.kind.label, if (recording.kind == InputKind.SYSTEM) MobileIcon.SPEAKER else MobileIcon.MIC)
        val (audio, transcript) = nameFields(dialog, recording.audioTitle, recording.textTitle,
            recording.id, EditorDraft.Form.RECORDING, draft, newRecording)
        val snapshot = store.snapshot()
        val waiting = newRecording && snapshot.queue.any { it.id == recording.id && it.status == JobStatus.WAITING }
        val start = waiting && snapshot.model.ready
        if (waiting && !start) dialog.message("برای تبدیل، مدل را دریافت کنید و سپس صف را شروع کنید.")
        val error = dialog.formError()
        fun save(transcribe: Boolean) {
            if (!store.nameRecording(recording.id, requireNotNull(audio).text.toString(), transcript.text.toString())) {
                showFormError(error, "ذخیرهٔ نام‌ها انجام نشد.")
            } else {
                dialog.dismiss()
                if (transcribe) startTranscription(recording.id)
            }
        }
        dialog.primary(if (start) "ذخیره و تبدیل" else "ذخیره") { save(start) }
        if (start) dialog.secondary("ذخیره و تبدیل در فرصتی دیگر") { save(false) }
        if (!newRecording) dialog.secondary("لغو")
        showDialog(dialog) {
            if (newRecording && !isChangingConfigurations) store.dismissRecordingName(recording.id)
        }
    }

    private fun showReport() {
        val report = store.diagnostics.report()
        val dialog = popup("ارسال اختیاری گزارش فنی", MobileIcon.FILE)
        dialog.message("می‌توانید پیش از ارسال، محتوای گزارش را بررسی کنید.")
        with(style) { dialog.body.space(8) }
        dialog.body.addView(style.text(report, 12, literal = true).apply {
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
            reportToSave = report
            if (!launchForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "AvaNevis-Android-report.json")
            }, WRITE_REPORT)) reportToSave = null
        }
        dialog.secondary("بستن")
        showDialog(dialog)
    }

    private fun showFeedback(draft: EditorDraft? = null) {
        val dialog = popup("ارسال نظر و پیشنهاد", MobileIcon.EDIT)
        val entry = style.editor(placeholder = "متن نظر", lines = 4).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
        }
        dialog.captureDraft = { EditorDraft(EditorDraft.Form.FEEDBACK, field = EditorDraft.Field(entry)) }
        dialog.setOnShowListener { draft?.field?.restore(entry) }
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
            val delivery = runCatching { MobileSupport.send(report) }.getOrNull()
            if (delivery == ReportDelivery.COMPLETE && technical) store.diagnostics.sent(report)
            runOnUiThread { if (!isDestroyed) toast(when (delivery) {
                ReportDelivery.COMPLETE -> "ارسال شد."
                ReportDelivery.PARTIAL -> "بخش‌های سازگار گزارش ارسال شد. نسخهٔ کامل را می‌توانید از پیش‌نمایش ذخیره کنید."
                null -> "ارسال انجام نشد."
            }) }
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
        val dialog = popup(trf("راهنمای {0}", tr(guide.title)), guide.icon)
        if (guide == InputGuide.LIVE && Build.VERSION.SDK_INT < 29) {
            dialog.message("حرف بزنید تا متن آن را هم‌زمان ببینید. می‌توانید ضبط را موقتاً متوقف کنید یا با «اتمام و ذخیره»، صدا و متن را در تاریخچه نگه دارید.")
        } else dialog.message(guide.explanation)
        addGuidePreference(dialog, guide)
        dialog.primary(if (guide == InputGuide.LIVE) "شروع با میکروفون" else "ادامه") {
            dialog.dismiss()
            start()
        }
        if (guide == InputGuide.LIVE && Build.VERSION.SDK_INT >= 29) {
            dialog.secondary("ضبط سیستم") {
                dialog.dismiss()
                chooseSystemAudio()
            }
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
            toast("برای ضبط و تبدیل صدای سیستم، ابتدا مدل انتخابی را دریافت کنید.")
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
        with(style) { dialog.body.space(6) }
        dialog.message("اگر بعد از اتصال هدفون صدا قطع شد، پخش را در برنامهٔ مبدأ از سر بگیرید. برای اتصال دوبارهٔ ورودی، ضبط را مکث کنید و ادامه دهید.")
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
        if (requestCode == SCREENSHOT_PERMISSION) {
            voicePreferences.edit().putBoolean("askedPhotos", true).apply()
            enableScreenshots(canReadScreenshots())
            if (!canReadScreenshots()) toast("برای پیشنهاد اسکرین‌شات‌های جدید، دسترسی به همه عکس‌ها را انتخاب کنید.")
            if (page == Page.KEYBOARD) render()
            return
        }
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
                store.diagnostics.event("system_audio", "rejected", "permission", error = "permission_denied")
                toast("اندروید برای دریافت صدای سیستم اجازهٔ ضبط صدا می‌خواهد.")
            }
        }
        if (requestCode == VOICE_PERMISSION) {
            if (microphoneGranted()) enableVoice()
            else toast("برای تایپ صوتی، اجازهٔ میکروفون را در مجوزهای آوانویس فعال کنید.")
        }
        if (requestCode == SHOW_UPDATE_NOTIFICATION && page == Page.UPDATES) render()
        if (requestCode == SHOW_STATUS && page == Page.KEYBOARD) render()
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
                } else if (microphone != null) {
                    store.diagnostics.event("system_audio", if (resultCode == RESULT_CANCELED) "cancelled" else "failed",
                        "permission")
                    toast("ضبط صدای سیستم آغاز نشد.")
                }
            }
            PICK_MEDIA -> if (resultCode == RESULT_OK && data != null) {
                store.addMedia((clipUris(data.clipData) + listOfNotNull(data.data)).distinct())
            }
            PICK_MODEL -> if (resultCode == RESULT_OK) data?.data?.let { store.downloadModel(it) }
            PICK_SPEAKER_MODEL -> if (resultCode == RESULT_OK) data?.data?.let { store.installSpeakers(it) }
            WRITE_REPORT -> {
                val report = reportToSave
                reportToSave = null
                if (resultCode == RESULT_OK && report != null) data?.data?.let { target ->
                    writeDocument(target) { output -> output.write(report.toByteArray(Charsets.UTF_8)) }
                }
            }
            WRITE_AUDIO -> finishAudioSave(resultCode, data?.data)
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
            val done = runCatching { DocumentOutput.open(context, uri).use(write) }.isSuccess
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
            if (resumed && !isDestroyed && !isFinishing) window.decorView.post {
                maybeNameRecording()
                deliverExport()
            }
        }
        dialog.show()
    }

    private fun showFormError(label: TextView, message: String) {
        label.text = tr(message)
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
        val locale = when (UiPrefs.language) {
            "en" -> "en-US"
            "ar" -> "ar-EG"
            else -> "fa-IR"
        }
        val solar = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("$locale-u-ca-persian")).format(value)
        val gregorian = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("$locale-u-ca-gregory")).format(value)
        val clock = android.icu.text.SimpleDateFormat("HH:mm", Locale.forLanguageTag(locale)).format(value)
        return trf("شمسی: {0}  ·  میلادی: {1}  ·  ساعت {2}", solar, gregorian, clock)
    }

    private fun duration(millis: Long): String {
        val seconds = millis / 1000
        val formatted = if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        return fa(formatted)
    }

    private fun fa(value: Any): String = uiNumber(value)

    private fun toast(text: String) = Toast.makeText(this, tr(text), Toast.LENGTH_SHORT).show()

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
        const val SCREENSHOT_PERMISSION = 235
    }
}
