package org.avanevis.mobile

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout

internal val Context.voicePreferences get() = getSharedPreferences("voice-typing", Context.MODE_PRIVATE)
internal const val VOICE_ACTIVE = "enabled"
internal fun Context.voiceActive() = voicePreferences.getBoolean(VOICE_ACTIVE, false)
internal fun Context.voiceId() = ComponentName(this, VoiceKeyboard::class.java).flattenToShortString()
internal fun Context.voiceEnabled() = getSystemService(InputMethodManager::class.java)
    .enabledInputMethodList.any { it.id == voiceId() }
internal fun Context.microphoneGranted() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

internal fun canDictate(type: Int): Boolean {
    if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
    return when (type and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> false
        else -> true
    }
}

class VoiceKeyboard : InputMethodService() {
    private val store by lazy { AppStore.get(this) }
    private val options by lazy { KeyboardOptions(this) }
    private val clipMonitor by lazy {
        KeyboardClipMonitor(this) { if (::clips.isInitialized) clips.clipboardChanged() }
    }
    private val screenshots by lazy {
        KeyboardScreenshot(this) { if (activeView) renderBar() }
    }
    private var platformSubtype: String? = null
    private val lexicon by lazy { KeyboardLexicon(this) }
    private val typing by lazy { KeyboardTyping(lexicon, options) }
    private val selection = KeyboardSelection()
    private var restartingSelection: KeyboardSelection.Restart? = null
    private val enter = KeyboardEnter()
    private val loader = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val warmed = mutableSetOf<Language>()
    private lateinit var style: MobileStyle
    private lateinit var root: KeyboardSurface
    private lateinit var clips: KeyboardClipboard
    private lateinit var extras: KeyboardExtras
    private lateinit var recorder: KeyboardRecorder
    private lateinit var question: LinearLayout
    private var draft = KeyboardDictation()
    private var initialSelection = ""
    private var composed = false
    private lateinit var column: LinearLayout
    private lateinit var grid: KeyboardGrid
    private lateinit var bar: KeyboardBar
    private lateinit var voiceRow: LinearLayout
    private lateinit var mic: Button
    private var field = KeyboardField(0, 0, true)
    private var language = Language.PERSIAN
    private var page = KeyPage.LETTERS
    private var panel = KeyboardPanel.KEYS
    private var shift = 0
    private var lastShift = 0L
    private var extend = false
    private var showingWords = false
    private var message = ""
    private var capture: LiveCapture? = null
    private var editor: InputConnection? = null
    private var preview = ""
    private var activeView = false
    private val clearMessage = Runnable {
        message = ""
        if (activeView) renderBar()
    }
    private val preferencesChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SCREENSHOT_SINCE && activeView && !field.privateEditor) {
            screenshots.start()
            renderBar()
        }
        if (key == CLIP_HISTORY) {
            clipMonitor.observe(options.flag(CLIP_HISTORY))
            if (::clips.isInitialized) clips.clipboardChanged()
        }
        if (key == VOICE_ACTIVE && !voiceActive()) {
            store.forgetPending()
            store.keyboardCapture?.let { store.finishKeyboard(it, partial = true) }
            abandon()
            if (activeView) open(KeyboardPanel.KEYS)
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_OFF) return
            KeyboardGifPicker.clear()
            screenshots.stop()
            if (::clips.isInitialized) { clips.clearSession(); extras.clearSession() }
            abandon(screenOff = true)
            typing.reset()
            if (activeView) {
                field = KeyboardField(field.type, field.options, true)
                open(KeyboardPanel.KEYS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        voicePreferences.registerOnSharedPreferenceChangeListener(preferencesChanged)
        clipMonitor.observe(options.flag(CLIP_HISTORY))
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenOff, filter)
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        if (::grid.isInitialized) {
            clearEditor()
            clips.clearSession()
            extras.clearSession()
        }
        style = MobileStyle(this)
        root = KeyboardSurface(this, ::press).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addOnLayoutChangeListener { view, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft && activeView && view === root) {
                    post { if (activeView && view === root) drawKeys() }
                }
            }
            if (Build.VERSION.SDK_INT >= 35) {
                // Include the gesture bar in the IME's first wrap-content measurement.
                // Otherwise switching from another IME can clip the space row until
                // the editor changes and the window gets measured again.
                val manager = getSystemService(android.view.WindowManager::class.java)
                val bars = WindowInsets.Type.navigationBars() or WindowInsets.Type.tappableElement()
                val initialBottom = manager.currentWindowMetrics.windowInsets.getInsets(bars).bottom
                var bottomInset = initialBottom
                setPadding(0, 0, 0, initialBottom)
                fun fitBottom() {
                    if (height == 0 || !isAttachedToWindow) return
                    val location = IntArray(2)
                    getLocationInWindow(location)
                    // A tablet can reserve only part of its taller taskbar.
                    val reserved = (rootView.height - location[1] - height).coerceAtLeast(0)
                    val metrics = manager.currentWindowMetrics
                    val bottom = maxOf(bottomInset, metrics.windowInsets.getInsets(bars).bottom - reserved)
                    if (paddingBottom != bottom) setPadding(paddingLeft, 0, paddingRight, bottom)
                }
                // A rotation can finish the taskbar animation after the IME's first layout.
                val settled = Runnable { fitBottom() }
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    fitBottom()
                    removeCallbacks(settled)
                    postDelayed(settled, 400)
                }
                setOnApplyWindowInsetsListener { _, insets ->
                    val edges = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                    bottomInset = edges.bottom
                    if (paddingLeft != edges.left || paddingRight != edges.right) {
                        setPadding(edges.left, 0, edges.right, paddingBottom)
                        post { if (activeView && this === root) drawKeys() }
                    }
                    // The initial inset dispatch can transiently contain zeroes.
                    if (height == 0) setPadding(edges.left, 0, edges.right, maxOf(initialBottom, bottomInset))
                    else fitBottom()
                    insets
                }
            }
        }
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, LinearLayout.LayoutParams(-1, -2))
        bar = KeyboardBar(this, style, ::press)
        column.addView(bar, LinearLayout.LayoutParams(-1, style.dp(if (resources.configuration.screenHeightDp < 420) 40 else 46)))
        question = style.row().apply { visibility = View.GONE }
        column.addView(question, LinearLayout.LayoutParams(-1, -2))
        recorder = KeyboardRecorder(this, style, ::press)
        column.addView(recorder, LinearLayout.LayoutParams(-1, style.dp(46)))
        grid = KeyboardGrid(this, ::press).apply {
            onGlide = ::glide
            onGlidePreview = ::previewGlide
            languagePreview = { direction -> nextLanguage(direction).label }
        }
        column.addView(grid, LinearLayout.LayoutParams(-1, -2))
        voiceRow = style.row().apply {
            val gap = style.dp(8)
            setPadding(gap, 0, gap, gap)
            visibility = View.GONE
        }
        mic = style.button("شروع گفتار", ButtonStyle.PRIMARY, MobileIcon.MIC) { press("#mic") }
        voiceRow.addView(mic, LinearLayout.LayoutParams(0, -2, 2f))
        voiceRow.addView(style.button("حروف", ButtonStyle.SECONDARY) { press("#keys") },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = style.dp(8) })
        column.addView(voiceRow, LinearLayout.LayoutParams(-1, -2))
        clips = KeyboardClipboard(this, style, ::press, ::insertClip).apply {
            selectedText = { currentInputConnection?.getSelectedText(0) }
        }
        extras = KeyboardExtras(this, style, ::press).apply { visibility = View.GONE }
        column.addView(clips, LinearLayout.LayoutParams(-1, -2))
        column.addView(extras, LinearLayout.LayoutParams(-1, -2))
        return root
    }

    private fun locked() = getSystemService(KeyguardManager::class.java).isDeviceLocked

    private fun warm() {
        if (!field.suggest || !(options.flag("suggestions") || options.flag("glide"))) return
        val target = language
        if (!warmed.add(target)) return
        val view = root
        loader.execute {
            lexicon.warm(target)
            view.post {
                if (activeView && target == language && field.suggest && panel == KeyboardPanel.KEYS) {
                    typing.refresh(language)
                    words()
                }
            }
        }
    }

    private fun drawKeys() {
        val config = resources.configuration
        val dark = options.dark(config)
        val google = options.skin == KeyboardSkin.GOOGLE
        val color = when {
            options.flag("contrast") -> 0xff000000
            google -> if (dark) 0xff1d2025 else 0xffe9eef6
            dark -> 0xff000000
            else -> 0xffe7e8ed
        }
        root.setBackgroundColor(color.toInt())
        val density = resources.displayMetrics.density
        val available = root.width - root.paddingLeft - root.paddingRight
        val width = if (available > 0) (available / density).toInt() else config.screenWidthDp
        val count = if (field.page == KeyPage.LETTERS && options.numbers) 5 else 4
        val dimensions = KeyboardDimensions.compute(width, config.screenHeightDp, count, options.height, options.side)
        fun size(view: View, dp: Int) {
            val params = view.layoutParams
            val h = style.dp(dp)
            if (params.height != h) { params.height = h; view.layoutParams = params }
        }
        column.setPadding(style.dp(dimensions.left), 0, style.dp(dimensions.right), 0)
        size(bar, dimensions.toolbar)
        size(recorder, dimensions.toolbar)
        val panelHeight = dimensions.row * count + dimensions.toolbar
        val extrasOpen = panel == KeyboardPanel.EMOJI || panel == KeyboardPanel.TOOLS
        val specialized = extrasOpen || panel == KeyboardPanel.CLIPS
        val compact = panel == KeyboardPanel.VOICE
        grid.visibility = if (compact || specialized) View.GONE else View.VISIBLE
        voiceRow.visibility = if (compact && capture == null) View.VISIBLE else View.GONE
        if (!extrasOpen) extras.hide()
        if (panel != KeyboardPanel.CLIPS) clips.hide()
        if (extrasOpen) {
            size(extras, panelHeight)
            extras.show(panel, options, field, dark, language)
        }
        if (panel == KeyboardPanel.CLIPS) {
            size(clips, panelHeight)
            clips.show(options.skin, dark)
        }
        if (compact || specialized) {
            grid.cancelTouches()
            return
        }
        val rows = when (panel) {
            KeyboardPanel.EDIT -> KeyboardPanels.edit(extend, field.privateEditor)
            KeyboardPanel.LANGUAGES -> KeyboardPanels.languages(language)
            else -> KeyboardLayout.rows(language, options.skin, page, shift, options.numbers,
                options.flag("nativeDigits") && !field.ascii, field.type, field.enterLabel,
                allowEditing = !field.privateEditor && capture == null)
        }
        grid.highContrast = options.flag("contrast")
        grid.glideEnabled = field.suggest && capture == null && panel == KeyboardPanel.KEYS &&
            page == KeyPage.LETTERS && options.flag("glide")
        grid.display(rows, options.skin, dark, dimensions.row * count / rows.size, options.flag("haptics"),
            options.flag("preview") && !field.privateEditor)
    }

    private fun renderBar() {
        val job = capture
        root.microphone = null
        showingWords = false
        if (question.visibility == View.VISIBLE) {
            bar.visibility = View.GONE
            recorder.hide()
            return
        }
        if (job != null) {
            bar.visibility = View.GONE
            recorder.show(job, options.dark(resources.configuration))
            return
        }
        recorder.hide()
        if (panel == KeyboardPanel.CLIPS || panel == KeyboardPanel.TOOLS || panel == KeyboardPanel.EMOJI) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val title = message.ifEmpty {
            when (panel) {
                KeyboardPanel.VOICE -> trf("آوانویس · {0}", tr(language.label))
                KeyboardPanel.EDIT -> "ویرایش متن"
                KeyboardPanel.LANGUAGES -> "زبان تایپ و گفتار"
                else -> ""
            }
        }
        val shot = screenshots.offer?.takeIf { activeView && !field.privateEditor && !locked() && message.isEmpty() }
        showingWords = shot == null && panel == KeyboardPanel.KEYS && title.isEmpty() && typing.candidates.isNotEmpty()
        bar.render(options.skin, options.dark(resources.configuration), panel, field, showingWords,
            if (shot != null && panel == KeyboardPanel.VOICE) "" else title, shot, language) { paste ->
            val info = currentInputEditorInfo
            val input = currentInputConnection
            if (shot != null && info != null && input != null && activeView && !locked() && !field.privateEditor &&
                capture == null && question.visibility != View.VISIBLE) screenshots.act(shot, paste, info, input)
        }
        root.microphone = if (panel == KeyboardPanel.VOICE && voiceRow.isShown) mic else bar.microphone
        root.directStart = field.voice && voiceActive() && microphoneGranted()
        if (showingWords) bar.showWords(typing.candidates)
    }

    private fun words() {
        if (panel != KeyboardPanel.KEYS || capture != null) return
        if (message.isNotEmpty()) {
            root.removeCallbacks(clearMessage)
            message = ""
            renderBar()
        } else if (showingWords != typing.candidates.isNotEmpty()) renderBar()
        else if (showingWords) bar.showWords(typing.candidates)
    }

    private fun tell(text: String) {
        message = text
        root.removeCallbacks(clearMessage)
        renderBar()
        root.postDelayed(clearMessage, 2200)
    }

    private fun open(next: KeyboardPanel, nextPage: KeyPage = field.page) {
        selection.cancel()
        enter.reset()
        root.removeCallbacks(clearMessage)
        message = ""
        if (panel != KeyboardPanel.KEYS || next != KeyboardPanel.KEYS || page == nextPage) typing.reset()
        panel = next
        page = nextPage
        extend = false
        drawKeys()
        renderBar()
    }

    private fun setLanguage(next: Language) {
        if (field.options and EditorInfo.IME_FLAG_FORCE_ASCII != 0 && next != Language.ENGLISH) {
            tell("این کادر به حروف انگلیسی نیاز دارد.")
            return
        }
        language = next
        options.rememberLanguage(currentInputEditorInfo?.packageName, field, next)
        shift = initialShift()
        warm()
        open(KeyboardPanel.KEYS)
    }

    private fun initialShift(): Int {
        if (!field.suggest || language != Language.ENGLISH || !options.flag("autoCaps")) return 0
        val flags = field.type and (InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_CAP_WORDS or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        return when {
            flags and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS != 0 -> 2
            flags != 0 && (currentInputConnection?.getCursorCapsMode(flags) ?: 0) != 0 -> 1
            else -> 0
        }
    }

    private fun previewGlide(path: KeyboardGlideTrace?) {
        if (activeView && panel == KeyboardPanel.KEYS && field.suggest && capture == null) {
            typing.previewGlide(path, language, shift)
            words()
        }
    }

    private fun glide(path: KeyboardGlideTrace) {
        if (!activeView || !grid.glideEnabled || !field.suggest || capture != null) return
        val input = currentInputConnection ?: return
        if (!typing.glide(input, path, language, shift)) return tell("واژه تشخیص داده نشد.")
        options.rememberLanguage(currentInputEditorInfo?.packageName, field, language)
        if (shift == 1) { shift = 0; drawKeys() }
        words()
    }

    private fun settings(action: String) {
        if (locked()) return
        startActivity(Intent(this, MainActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    private fun press(code: String) {
        if (!activeView || question.visibility == View.VISIBLE) return
        selection.cancel()
        if (code != "#enter") enter.reset()
        val input = currentInputConnection ?: return
        capture?.let { return dictateKey(code, input, it) }
        if (options.flag("sound")) getSystemService(android.media.AudioManager::class.java)
            .playSoundEffect(android.media.AudioManager.FX_KEYPRESS_STANDARD)
        if (code.length <= 1 || !code.startsWith('#')) {
            options.rememberLanguage(currentInputEditorInfo?.packageName, field, language)
            if (field.raw && code.length == 1) sendKeyChar(code[0])
            else typing.insert(input, code, language, field)
            enter.typed(page, code)
            if (shift == 1 && (code.firstOrNull()?.isLetter() == true || language != Language.ENGLISH)) { shift = 0; drawKeys() }
            words()
            return
        }
        when (code) {
            "#back" -> {
                if (!typing.backspace(input, language)) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                words()
            }
            "#space" -> {
                if (field.raw) sendDownUpKeyEvents(KeyEvent.KEYCODE_SPACE)
                else {
                    val period = typing.space(input, language, field)
                    if (language == Language.ENGLISH && shift != 2 && field.suggest && options.flag("autoCaps") &&
                        (period || field.type and InputType.TYPE_TEXT_FLAG_CAP_WORDS != 0)) { shift = 1; drawKeys() }
                }
                words()
            }
            "#enter" -> {
                typing.reset()
                words()
                val restore = enter.press(input, field, currentInputEditorInfo) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                }
                if (restore && activeView && input === currentInputConnection) open(KeyboardPanel.KEYS)
            }
            "#shift" -> {
                val now = android.os.SystemClock.uptimeMillis()
                shift = when {
                    now - lastShift < 350 && shift != 2 -> 2
                    shift == 0 -> 1
                    else -> 0
                }
                lastShift = if (shift == 2) 0 else now
                drawKeys()
            }
            "#picker" -> {
                abandon()
                open(KeyboardPanel.KEYS)
                getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            }
            "#previous" -> previous()
            "#hide" -> requestHideSelf(0)
            "#mic" -> toggle()
            "#keys" -> {
                if (panel == KeyboardPanel.VOICE) options.setFlag("voiceOnly", false)
                open(if (options.voiceOnly && field.voice) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
            }
            "#options" -> settings(OPTIONS)
            "#language", "#prevLanguage" -> {
                val next = nextLanguage(if (code == "#language") 1 else -1)
                if (language == next) open(KeyboardPanel.LANGUAGES) else setLanguage(next)
            }
            "#fa", "#en", "#ar" -> setLanguage(Language.entries.first { code == "#" + it.code })
            "#languages" -> open(KeyboardPanel.LANGUAGES)
            "#symbols" -> open(KeyboardPanel.KEYS, KeyPage.SYMBOLS)
            "#more" -> open(KeyboardPanel.KEYS, KeyPage.MORE)
            "#numbers" -> open(KeyboardPanel.KEYS, KeyPage.NUMBERS)
            "#letters" -> open(KeyboardPanel.KEYS)
            "#tools" -> open(KeyboardPanel.TOOLS)
            "#edit" -> if (!field.secret) open(KeyboardPanel.EDIT)
            "#extend" -> { extend = !extend; drawKeys() }
            "#emoji" -> if (!field.secret) open(KeyboardPanel.EMOJI)
            "#contrast" -> { options.setFlag("contrast", !options.flag("contrast")); open(KeyboardPanel.KEYS) }
            "#translate", "#share" -> selectedAction(input, code == "#translate")
            "#gif", "#continueGif" -> if (!field.privateEditor && field.page == KeyPage.LETTERS && !locked()) {
                val info = currentInputEditorInfo ?: return
                open(KeyboardPanel.KEYS)
                if (code == "#gif" || KeyboardGifPicker.ready(info)) KeyboardGifPicker.choose(this, info, input)
            }
            "#skin" -> {
                options.skin = if (options.skin == KeyboardSkin.GOOGLE) KeyboardSkin.SAMSUNG else KeyboardSkin.GOOGLE
                open(KeyboardPanel.KEYS)
            }
            "#theme" -> {
                options.theme = if (options.dark(resources.configuration)) 1 else 2
                open(KeyboardPanel.KEYS)
            }
            "#numbersToggle" -> { options.setFlag(options.numberOption, !options.numbers); open(KeyboardPanel.KEYS) }
            "#sideLeft", "#center", "#sideRight" -> {
                options.side = when (code) { "#sideLeft" -> -1; "#sideRight" -> 1; else -> 0 }
                open(KeyboardPanel.KEYS)
            }
            "#learn" -> if (field.suggest && typing.learn(language)) tell("به واژه‌نامهٔ شخصی افزوده شد.")
            "#clips" -> if (!field.privateEditor) open(KeyboardPanel.CLIPS)
            else -> when {
                code.startsWith("#suggest") && field.suggest -> {
                    if (typing.choose(input, code.last().digitToInt())) words() else tell("واژه تغییر کرده است.")
                }
                else -> edit(input, code)
            }
        }
    }

    private fun edit(input: InputConnection, code: String) {
        typing.reset()
        words()
        val key = when (code) {
            "#up" -> KeyEvent.KEYCODE_DPAD_UP
            "#down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "#right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "#left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "#home" -> KeyEvent.KEYCODE_MOVE_HOME
            "#end" -> KeyEvent.KEYCODE_MOVE_END
            "#delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            else -> null
        }
        if (key != null) {
            if (!extend || code == "#delete") sendDownUpKeyEvents(key)
            else {
                val time = android.os.SystemClock.uptimeMillis()
                val event = KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0,
                    KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
                input.sendKeyEvent(event)
                input.sendKeyEvent(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))
            }
            return
        }
        if (code in listOf("#paste", "#copyAll", "#all", "#copy", "#cut")) {
            if (!typing.editText(input, field, code, locked())) tell("این فرمان در این برنامه در دسترس نیست.")
            return
        }
        if (field.secret) return
        val action = when (code) {
            "#undo" -> android.R.id.undo
            "#redo" -> android.R.id.redo
            else -> return
        }
        if (!input.performContextMenuAction(action)) tell("این فرمان در این برنامه در دسترس نیست.")
    }

    private fun nextLanguage(direction: Int): Language {
        val list = options.enabledLanguages
        val index = list.indexOf(language)
        return list[if (index < 0) 0 else (index + direction + list.size) % list.size]
    }

    private fun insertClip(text: String) {
        if (!activeView || field.privateEditor || locked() || panel != KeyboardPanel.CLIPS) return
        typing.reset()
        currentInputConnection?.commitText(text, 1)
    }

    private fun selectedAction(input: InputConnection, translate: Boolean, retryAllowed: Boolean = true) {
        if (field.privateEditor || locked()) return
        val info = currentInputEditorInfo ?: return
        open(KeyboardPanel.KEYS)
        selection.request(input, field, current = {
            if (activeView && isInputViewShown && currentInputEditorInfo === info &&
                info.inputType == field.type && info.imeOptions == field.options &&
                !field.privateEditor && !locked() && capture == null) currentInputConnection else null
        }, defer = {
            selection.remember(currentInputBinding, info, translate)
            root.postDelayed(it, 64)
        }, retryAllowed = retryAllowed) { text -> shareSelection(text, translate) }
    }

    private fun shareSelection(text: String?, translate: Boolean) {
        if (text.isNullOrBlank()) return tell("اول متن را انتخاب کنید.")
        if (text.length > 32_000) return tell("متن کوتاه‌تری را انتخاب کنید.")
        val intent = if (translate) {
            Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
                .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        } else Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(intent, tr(if (translate) "انتخاب برنامهٔ ترجمه" else "اشتراک‌گذاری متن"))
        runCatching { startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { tell("برنامهٔ سازگار پیدا نشد.") }
    }

    private fun dictateKey(code: String, input: InputConnection, job: LiveCapture) {
        if (!current(job)) return
        if (job.action == LiveCapture.Action.SAVE) return
        when (code) {
            "#stop", "#enter", "#mic" -> {
                store.finishKeyboard(job)
                renderBar()
            }
            "#cancel" -> ask("صدا و گفتار حذف شود؟", "حذف") {
                if (current(job)) {
                    abandon(discard = true)
                    open(if (options.voiceOnly && field.voice) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
                }
            }
            "#close", "#keys" -> {
                abandon(closing = true)
                open(if (options.voiceOnly && field.voice) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
            }
            "#pause" -> {
                store.pauseKeyboard(job)
                renderBar()
            }
            "#shift" -> { shift = if (shift == 0) 1 else 0; drawKeys() }
            "#symbols", "#letters", "#more", "#numbers" -> {
                page = when (code) {
                    "#symbols" -> KeyPage.SYMBOLS
                    "#more" -> KeyPage.MORE
                    "#numbers" -> KeyPage.NUMBERS
                    else -> KeyPage.LETTERS
                }
                drawKeys()
            }
            else -> {
                val key = when {
                    code == "#space" -> " "
                    code == "#back" -> if (preview.isEmpty()) return else code
                    code.length <= 1 || !code.startsWith('#') -> code
                    else -> return
                }
                val next = draft.key(key)
                compose(input, next)
                if (shift == 1) { shift = 0; drawKeys() }
            }
        }
    }

    private fun compose(input: InputConnection, next: String) {
        if (preview == next) return
        if (input.setComposingText(next, 1)) {
            composed = true
            preview = next
        }
        else abandon("این کادر از تایپ صوتی پشتیبانی نمی‌کند.")
    }

    private fun hideQuestion() {
        if (::question.isInitialized) {
            question.visibility = View.GONE
            question.removeAllViews()
        }
    }

    private fun ask(label: String, yes: String, decline: () -> Unit = {}, accept: () -> Unit) {
        root.removeCallbacks(clearMessage)
        root.resetGesture()
        hideQuestion()
        question.visibility = View.VISIBLE
        question.layoutDirection = UiPrefs.direction
        val width = (column.width - column.paddingLeft - column.paddingRight).takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val stack = width < style.dp(420) && (width < style.dp(300) || tr(label).length > 32)
        question.orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        val original = currentInputConnection
        val ink = if (options.dark(resources.configuration)) 0xfff0f3f5.toInt() else 0xff212833.toInt()
        question.addView(style.text(label, 13, ink).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(style.dp(5), style.dp(4), style.dp(6), style.dp(4))
        }, if (stack) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
        val actions = if (stack) style.row().also {
            question.addView(it, LinearLayout.LayoutParams(-1, -2))
        } else question
        fun choice(title: String, confirm: Boolean, action: () -> Unit) {
            actions.addView(style.button(title, if (confirm) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY) {
                hideQuestion()
                if (activeView && !locked() && original === currentInputConnection) {
                    renderBar()
                    action()
                }
            }, LinearLayout.LayoutParams(if (stack) 0 else -2, -2, if (stack) 1f else 0f)
                .apply { marginStart = style.dp(4) })
        }
        choice(yes, true, accept)
        choice("بازگشت", false, decline)
        renderBar()
    }

    private fun offerPending() {
        if (!activeView || locked() || !field.voice || field.privateEditor || capture != null ||
            question.visibility == View.VISIBLE || !voiceActive()) return
        val owner = currentInputEditorInfo?.packageName?.takeIf { it.isNotBlank() } ?: return
        if (store.pendingFor(owner) == null) return
        val questionText = if (store.pendingIsFull()) "گفتار اصلاح شد. کل متن درج شود؟"
            else "صفحه قفل شد، اما گفتار ادامه داشت. آیا درج شود؟"
        ask(questionText, "درج", store::forgetPending) {
            if (owner == currentInputEditorInfo?.packageName && !field.privateEditor) {
                store.pendingFor(owner)?.let { pending ->
                    if (runCatching { currentInputConnection?.commitText(pending, 1) }.getOrNull() == true) {
                        store.forgetPending()
                    } else tell("درج انجام نشد. تا پایان مهلت، با باز کردن دوبارهٔ کیبورد تلاش کنید.")
                }
            }
        }
    }

    private fun toggle() {
        if (!field.voice || locked()) return
        if (!voiceActive() || !microphoneGranted()) return settings(SETUP)
        val model = AvaModel(this)
        if (!model.selected.supports(language)) return tell("برای عربی، مدل آوا را در تنظیمات انتخاب کنید.")
        if (!model.ready(language)) {
            android.widget.Toast.makeText(this, trf("مدل {0} برای زبان {1} را دریافت کنید.", tr(model.selected.label), tr(language.label)),
                android.widget.Toast.LENGTH_LONG).show()
            return settings(SETUP)
        }
        val input = currentInputConnection ?: return
        val background = KeyboardCaptureService.canNotify(this) && voicePreferences.getBoolean("backgroundVoice", true)
        val archive = options.flag("archiveDictation")
        val notice = when {
            archive -> if (background) "archiveLocked070" else "archiveNotice070"
            background -> "temporaryLocked"
            else -> "temporaryNotice"
        }
        if (!field.privateEditor && !voicePreferences.getBoolean(notice, false)) {
            val label = tr(if (archive) "صدا و گفتار با نام برنامه روی گوشی ذخیره می‌شود."
                else "صدا و گفتار در تاریخچه ذخیره نمی‌شود.") + " " +
                tr(if (background) "هنگام قفل، ضبط تا ۱۰ ثانیه سکوت ادامه دارد." else "هنگام قفل ضبط پایان می‌یابد.")
            return ask(label, "شروع") {
                voicePreferences.edit().putBoolean(notice, true).apply()
                toggle()
            }
        }
        val session = if (field.privateEditor) null else
            KeyboardSession.create(this, currentInputEditorInfo?.packageName.orEmpty(), background, archive)
        val job = LiveCapture(session?.file?.nameWithoutExtension ?: "ime", null).apply { keyboard = session }
        capture = job
        editor = input
        preview = ""
        draft = KeyboardDictation()
        val started = store.dictate(job, update = { text ->
            if (current(job) && text.isNotBlank()) {
                compose(input, draft.recognize(text))
                if (capture === job && composed) session?.displayed = text
            }
        }, done = { result ->
            if (current(job)) {
                val text = draft.recognize(result.text)
                val inserted = text.isNotEmpty() && input.commitText(text, 1)
                if (!inserted && composed) input.finishComposingText()
                clearDraft()
                open(if (options.voiceOnly) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
                when {
                    result.interrupted -> tell("ضبط قطع شد. میکروفون را بررسی کنید.")
                    text.isBlank() -> tell("گفتاری تشخیص داده نشد.")
                    !inserted -> tell("درج متن ممکن نیست.")
                    options.voiceOnly -> previous()
                }
            }
            if (session?.detached == true) offerPending()
        }, target = language)
        if (!started) return abandon("میکروفون یا مدل مشغول است.")
        // The target editor may block on IPC. Capture already owns the microphone request
        // before asking for the selected text and rebuilding the keys.
        val selected = input.getSelectedText(0)
        if (selected != null && selected.length > 32_000) {
            abandon(discard = true)
            return tell("پیش از گفتار، انتخاب متن بلند را بردارید.")
        }
        initialSelection = selected?.toString().orEmpty()
        KeyboardCaptureService.keepAlive(this, job)
        root.removeCallbacks(clearMessage)
        message = ""
        typing.reset()
        if (panel != KeyboardPanel.VOICE && panel != KeyboardPanel.KEYS) open(KeyboardPanel.KEYS)
        else {
            drawKeys()
            voiceRow.visibility = View.GONE
            renderBar()
        }
    }

    private fun clearDraft() {
        hideQuestion()
        composed = false
        capture = null
        preview = ""
        initialSelection = ""
        draft = KeyboardDictation()
        editor = null
        if (::recorder.isInitialized) recorder.hide()
    }

    private fun current(job: LiveCapture): Boolean {
        if (capture !== job) return false
        if (!voiceActive() || !microphoneGranted() || editor !== currentInputConnection || !isInputViewShown ||
            !field.voice || locked() || job.keyboard?.wantsBackground(this) == true) {
            abandon("گفتار متوقف شد.")
            return false
        }
        return true
    }

    private fun abandon(reason: String? = null, discard: Boolean = false, screenOff: Boolean = false,
                        closing: Boolean = false) {
        capture?.let { job ->
            val session = job.keyboard
            when {
                discard -> job.action = LiveCapture.Action.CANCEL
                session != null && job.action == LiveCapture.Action.RECORD && !closing &&
                    voiceActive() && microphoneGranted() && session.foreground && session.allowLocked &&
                    (screenOff || session.wantsBackground(this)) -> {
                    session.detached = true
                }
                else -> store.finishKeyboard(job, partial = !closing && job.action != LiveCapture.Action.SAVE)
            }
        }
        capture = null
        if (composed && editor === currentInputConnection) {
            if (discard) editor?.setComposingText(draft.cancel(initialSelection), 1)
            editor?.finishComposingText()
        }
        clearDraft()
        if (reason != null && activeView) {
            open(if (options.voiceOnly && field.voice) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
            tell(reason)
        }
    }

    @Suppress("DEPRECATION")
    private fun previous() {
        val manager = getSystemService(InputMethodManager::class.java)
        val switched = runCatching {
            if (Build.VERSION.SDK_INT >= 28) switchToPreviousInputMethod()
            else manager.switchToLastInputMethod(window.window?.attributes?.token)
        }.getOrDefault(false)
        if (!switched) manager.showInputMethodPicker()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        val retry = selection.restart(currentInputBinding, attribute, restarting)
        clearEditor()
        super.onStartInput(attribute, restarting)
        restartingSelection = retry
        clipMonitor.privateEditor = KeyboardField(attribute?.inputType ?: 0, attribute?.imeOptions ?: 0, locked()).privateEditor
    }

    override fun onCurrentInputMethodSubtypeChanged(subtype: android.view.inputmethod.InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(subtype)
        val code = subtype?.languageTag?.substringBefore('-') ?: return
        // Android may announce the unchanged system subtype each time a window opens.
        val changed = platformSubtype != null && platformSubtype != code
        platformSubtype = code
        if (!changed || !activeView || capture != null || field.ascii || field.page != KeyPage.LETTERS) return
        options.enabledLanguages.firstOrNull { it.code == code && it != language }?.let(::setLanguage)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!::grid.isInitialized) return
        abandon()
        activeView = true
        mic.text = tr("شروع گفتار")
        (voiceRow.getChildAt(1) as Button).text = tr("حروف")
        voiceRow.layoutDirection = UiPrefs.direction
        field = KeyboardField(info?.inputType ?: 0, info?.imeOptions ?: 0, locked())
        selection.update(info?.initialSelStart ?: -1, info?.initialSelEnd ?: -1)
        if (field.privateEditor) screenshots.stop() else screenshots.start()
        clipMonitor.privateEditor = field.privateEditor
        clips.observe(!field.privateEditor)
        clipMonitor.capture()
        language = options.languageFor(info?.packageName, field)
        platformSubtype = getSystemService(InputMethodManager::class.java).currentInputMethodSubtype
            ?.languageTag?.substringBefore('-')
        shift = initialShift()
        lastShift = 0L
        open(if (options.voiceOnly && field.voice) KeyboardPanel.VOICE else KeyboardPanel.KEYS)
        typing.reset(info?.let { minOf(it.initialSelStart, it.initialSelEnd) } ?: -1)
        warm()
        if (!locked()) {
            store.keyboardCapture?.takeIf { it.keyboard?.detached == true }?.let { store.finishKeyboard(it) }
            offerPending()
        }
        if (info != null && !field.privateEditor && KeyboardGifPicker.ready(info))
            tell(GIF_CONTINUE)
        val retry = restartingSelection
        restartingSelection = null
        if (retry != null && retry.matches(currentInputBinding, info, restarting) &&
            question.visibility != View.VISIBLE && !field.privateEditor && !locked()) {
            currentInputConnection?.let { selectedAction(it, retry.translate, retryAllowed = false) }
        }
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (!activeView) return
        selection.update(newSelStart, newSelEnd)
        val moved = oldSelStart != newSelStart || oldSelEnd != newSelEnd
        val unexpected = if (composed && preview.isNotEmpty())
            candidatesEnd < 0 || newSelStart != candidatesEnd || newSelEnd != candidatesEnd
        else !composed && moved && oldSelStart >= 0
        if (capture != null && unexpected) {
            abandon("مکان‌نما تغییر کرد. گفتار متوقف شد.")
        } else if (capture == null && field.suggest && panel == KeyboardPanel.KEYS) {
            val hadWords = typing.candidates.isNotEmpty()
            typing.selection(newSelStart, newSelEnd)
            if (hadWords && typing.candidates.isEmpty()) words()
        }
    }

    private fun clearEditor() {
        activeView = false
        restartingSelection = null
        enter.reset()
        selection.cancel()
        selection.update(-1, -1)
        val hadScreenshot = screenshots.offer != null
        screenshots.stop()
        if (hadScreenshot && ::bar.isInitialized) bar.removeAllViews()
        abandon()
        typing.reset()
        if (::grid.isInitialized) {
            grid.cancelTouches()
            clips.observe(false)
            extras.hide()
            root.resetGesture()
            root.microphone = null
            root.removeCallbacks(clearMessage)
            if (showingWords) bar.showWords(emptyList())
            if (panel == KeyboardPanel.CLIPS) {
                panel = KeyboardPanel.KEYS
                drawKeys()
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clearEditor()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        clearEditor()
        clipMonitor.privateEditor = false
        super.onFinishInput()
    }

    override fun onWindowHidden() {
        clearEditor()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        clearEditor()
        clipMonitor.observe(false)
        screenshots.close()
        loader.shutdownNow()
        if (::clips.isInitialized) { clips.clearSession(); extras.clearSession() }
        KeyboardGifPicker.clear()
        voicePreferences.unregisterOnSharedPreferenceChangeListener(preferencesChanged)
        unregisterReceiver(screenOff)
        super.onDestroy()
    }

    companion object {
        const val SETUP = "org.avanevis.mobile.VOICE_SETUP"
        const val OPTIONS = "org.avanevis.mobile.KEYBOARD_OPTIONS"
    }
}
