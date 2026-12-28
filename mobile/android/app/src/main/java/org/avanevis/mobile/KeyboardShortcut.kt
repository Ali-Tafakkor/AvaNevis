package org.avanevis.mobile

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageButton
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

// The optional shortcut uses window insets and never requests editor contents.
@TargetApi(30)
class KeyboardShortcut : AccessibilityService() {
    private val manager by lazy { getSystemService(WindowManager::class.java) }
    private val style by lazy { MobileStyle(this) }
    private var anchor: View? = null
    private var button: ImageButton? = null
    private val prefs by lazy { getSharedPreferences("voice-shortcut", MODE_PRIVATE) }

    private val preferenceChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == VOICE_ACTIVE) sync()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        voicePreferences.registerOnSharedPreferenceChangeListener(preferenceChanged)
        sync()
    }

    private fun sync() {
        if (!voiceActive()) return clear()
        if (anchor != null) return
        // Use a single transparent, touch-through column. Insets are relative to the
        // observing window, so it must span the display height, even in landscape.
        val observer = View(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val params = LayoutParams(1, LayoutParams.MATCH_PARENT, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_ALT_FOCUSABLE_IM, PixelFormat.TRANSLUCENT)
        params.gravity = Gravity.TOP or Gravity.START
        params.setFitInsetsTypes(0)
        observer.setOnApplyWindowInsetsListener { _, insets ->
            observer.post { if (anchor === observer) refresh() }
            insets
        }
        runCatching { manager.addView(observer, params) }.onSuccess { anchor = observer }
    }

    private fun refresh() {
        val insets = anchor?.rootWindowInsets ?: return hide()
        val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
        if (!voiceActive() || !microphoneGranted() || !insets.isVisible(WindowInsets.Type.ime()) || keyboard <= 0 ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == voiceId() ||
            !voiceEnabled()) return hide()
        val size = style.dp(48)
        val bounds = manager.currentWindowMetrics.bounds
        val width = (bounds.width() - size).coerceAtLeast(1)
        val height = (bounds.height() - keyboard - size - style.dp(4)).coerceAtLeast(0)
        val params = LayoutParams(size, size, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            // Touch coordinates and the persisted position are physical pixels from the left.
            gravity = Gravity.TOP or Gravity.LEFT
            setFitInsetsTypes(0)
            x = (width * prefs.getFloat("position", .02f)).roundToInt().coerceIn(0, width)
            y = height
        }
        val icon = button ?: ImageButton(this).apply {
            contentDescription = getString(R.string.voice_name)
            background = style.touch(MobileColors.deepGreen, 24, MobileColors.mint)
            setImageDrawable(style.glyph(MobileIcon.MIC, MobileColors.mint, 24))
            alpha = .92f
            setOnClickListener {
                if (!voiceActive() || getSystemService(KeyguardManager::class.java).isKeyguardLocked) return@setOnClickListener
                if (runCatching { softKeyboardController.switchToInputMethod(voiceId()) }.getOrDefault(false)) hide()
                else Toast.makeText(context, tr("تایپ صوتی را از فهرست صفحه‌کلیدها انتخاب کنید."), Toast.LENGTH_SHORT).show()
            }
        }
        var down = 0f
        var downY = 0f
        var left = 0
        var moved = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        icon.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down = e.rawX; downY = e.rawY; left = params.x; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - down
                    if (abs(dx) > slop || abs(e.rawY - downY) > slop) moved = true
                    if (moved) {
                        params.x = (left + dx).roundToInt().coerceIn(0, width)
                        runCatching { manager.updateViewLayout(v, params) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putFloat("position", params.x.toFloat() / width).apply()
                    else if (abs(e.rawX - down) <= slop && abs(e.rawY - downY) <= slop) v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> if (moved) {
                    params.x = left
                    runCatching { manager.updateViewLayout(v, params) }
                }
            }
            true
        }
        runCatching {
            if (button == null) manager.addView(icon, params) else manager.updateViewLayout(icon, params)
            button = icon
        }.onFailure { hide() }
    }

    private fun hide() {
        button?.let { runCatching { manager.removeViewImmediate(it) } }
        button = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = hide()

    private fun clear() {
        hide()
        anchor?.let { runCatching { manager.removeViewImmediate(it) } }
        anchor = null
    }

    override fun onUnbind(intent: Intent?): Boolean {
        voicePreferences.unregisterOnSharedPreferenceChangeListener(preferenceChanged)
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        voicePreferences.unregisterOnSharedPreferenceChangeListener(preferenceChanged)
        clear()
        super.onDestroy()
    }
}
