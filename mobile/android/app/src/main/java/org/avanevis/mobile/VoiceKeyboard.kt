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
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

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
    private lateinit var status: TextView
    private lateinit var mic: Button
    private var capture: LiveCapture? = null
    private var editor: InputConnection? = null
    private var preview = ""

    private val preferencesChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == VOICE_ACTIVE) {
            abandon()
            if (isInputViewShown) {
                reset()
                if (!voiceActive()) previous()
            }
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && capture != null) abandon("گفتار متوقف شد.")
        }
    }

    override fun onCreate() {
        super.onCreate()
        voicePreferences.registerOnSharedPreferenceChangeListener(preferencesChanged)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenOff, filter)
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        val style = MobileStyle(this)
        val root = style.column().apply {
            setBackgroundColor(MobileColors.background)
            val gap = style.dp(12)
            setPadding(gap, style.dp(9), gap, gap)
            if (Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { _, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.navigationBars())
                    setPadding(gap + bars.left, style.dp(9), gap + bars.right, gap + bars.bottom)
                    insets
                }
            }
        }
        val header = style.row()
        status = style.text("", 14, MobileColors.mint, true).apply {
            maxLines = 2
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        header.addView(style.iconButton(MobileIcon.BACK, "بازگشت به صفحه‌کلید قبلی") {
            abandon()
            reset()
            previous()
        })
        header.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(style.iconButton(MobileIcon.SETTINGS, "انتخاب صفحه‌کلید") {
            abandon()
            reset()
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        })
        root.addView(header)
        mic = style.button("شروع گفتار", ButtonStyle.PRIMARY, MobileIcon.MIC) { toggle() }
        root.addView(mic, LinearLayout.LayoutParams(-1, -2))
        return root
    }

    private fun allowed() = canDictate(currentInputEditorInfo?.inputType ?: 0) &&
        !getSystemService(KeyguardManager::class.java).isDeviceLocked && currentInputConnection != null

    private fun ready() = voiceActive() && microphoneGranted() && store.snapshot().model.ready

    private fun reset(message: String? = null) {
        if (!::mic.isInitialized) return
        val valid = allowed()
        mic.isEnabled = valid
        mic.alpha = if (valid) 1f else .45f
        mic.text = if (valid && !ready()) "آماده‌سازی در آوانویس" else "شروع گفتار"
        status.text = when {
            !valid -> "تایپ صوتی برای این کادر غیرفعال است."
            !voiceActive() -> "تایپ صوتی در تنظیمات آوانویس خاموش است."
            !ready() -> "مدل آوا و دسترسی میکروفون لازم است."
            else -> message ?: "آوانویس · " + store.snapshot().language.label
        }
    }

    private fun toggle() {
        val active = capture
        if (active != null) {
            active.action = LiveCapture.Action.SAVE
            status.text = "در حال تکمیل متن…"
            mic.isEnabled = false
            return
        }
        if (!allowed()) return reset()
        if (!ready()) {
            startActivity(Intent(this, MainActivity::class.java).setAction(SETUP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            return
        }
        val input = currentInputConnection ?: return
        val job = LiveCapture("ime", null)
        capture = job
        editor = input
        preview = ""
        status.text = "آماده‌سازی آوا…"
        mic.text = "پایان گفتار"
        val started = store.dictate(job, update = { text ->
            if (current(job)) {
                if (job.action == LiveCapture.Action.RECORD && status.text != "در حال شنیدن…") status.text = "در حال شنیدن…"
                if (text.isNotBlank() && preview != text) {
                    if (input.setComposingText(text, 1)) preview = text
                    else abandon("این کادر از تایپ صوتی پشتیبانی نمی‌کند.")
                }
            }
        }, done = { result ->
            if (current(job)) {
                val text = result.text.ifBlank { preview }
                val inserted = text.isNotBlank() && input.commitText(text, 1)
                if (!inserted && preview.isNotBlank()) input.finishComposingText()
                capture = null
                editor = null
                preview = ""
                reset(when {
                    result.interrupted -> "ضبط قطع شد. میکروفون را بررسی کنید."
                    text.isBlank() -> "گفتاری تشخیص داده نشد."
                    !inserted -> "درج متن ممکن نیست."
                    else -> null
                })
                if (inserted && !result.interrupted) previous()
            }
        })
        if (!started) abandon("میکروفون یا مدل مشغول است.")
    }

    private fun current(job: LiveCapture): Boolean {
        if (capture !== job) return false
        if (!voiceActive() || !microphoneGranted() || editor !== currentInputConnection || !isInputViewShown || !allowed()) {
            abandon()
            return false
        }
        return true
    }

    private fun abandon(message: String? = null) {
        capture?.action = LiveCapture.Action.CANCEL
        capture = null
        if (preview.isNotBlank() && editor === currentInputConnection) editor?.finishComposingText()
        preview = ""
        editor = null
        if (message != null) reset(message)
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
        abandon()
        super.onStartInput(attribute, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        abandon()
        reset()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (capture != null && preview.isNotEmpty() &&
            (candidatesEnd < 0 || newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
            abandon("مکان‌نما تغییر کرد. گفتار متوقف شد.")
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        abandon()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        abandon()
        super.onFinishInput()
    }

    override fun onWindowHidden() {
        abandon()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        abandon()
        voicePreferences.unregisterOnSharedPreferenceChangeListener(preferencesChanged)
        unregisterReceiver(screenOff)
        super.onDestroy()
    }

    companion object {
        const val SETUP = "org.avanevis.mobile.VOICE_SETUP"
    }
}
