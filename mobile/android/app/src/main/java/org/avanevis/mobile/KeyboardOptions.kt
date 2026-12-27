package org.avanevis.mobile

import android.content.Context
import android.content.res.Configuration
import android.text.InputType
import android.view.inputmethod.EditorInfo

internal class KeyboardOptions(context: Context) {
    private val saved = context.voicePreferences
    var skin: KeyboardSkin
        get() = if (flag("samsung")) KeyboardSkin.SAMSUNG else KeyboardSkin.GOOGLE
        set(value) = setFlag("samsung", value == KeyboardSkin.SAMSUNG)

    var language: Language
        get() = Language.entries.firstOrNull { it.code == saved.getString("language", "fa") } ?: Language.PERSIAN
        set(value) = saved.edit().putString("language", value.code).apply()

    private fun appKey(owner: String?) = owner?.takeIf { it.isNotBlank() }?.let { "typingLanguage:$it" }

    fun languageFor(owner: String?, field: KeyboardField): Language {
        if (field.ascii) return Language.ENGLISH
        val enabled = enabledLanguages
        if (!field.privateEditor && field.page == KeyPage.LETTERS) {
            val remembered = appKey(owner)?.let { saved.getString(it, null) }
            enabled.firstOrNull { it.code == remembered }?.let { return it }
        }
        return language.takeIf { it in enabled } ?: enabled.first()
    }

    fun rememberLanguage(owner: String?, field: KeyboardField, next: Language) {
        if (field.privateEditor || field.ascii || field.page != KeyPage.LETTERS) return
        val key = appKey(owner) ?: return
        if (saved.getString(key, null) == next.code || next !in enabledLanguages) return
        saved.edit().putString(key, next.code).apply()
    }

    var theme: Int
        get() = saved.getInt("theme", 0).coerceIn(0, 2)
        set(value) = saved.edit().putInt("theme", value).apply()

    var height: Int
        get() = saved.getInt("height", 0).coerceIn(-1, 1)
        set(value) = saved.edit().putInt("height", value).apply()

    var side: Int
        get() = saved.getInt("side", 0).coerceIn(-1, 1)
        set(value) = saved.edit().putInt("side", value).apply()

    val numberOption get() = if (skin == KeyboardSkin.SAMSUNG) "samsungNumbers" else "googleNumbers"
    val numbers get() = flag(numberOption)
    val voiceOnly get() = flag("voiceOnly") && flag(VOICE_ACTIVE)
    val enabledLanguages get() = Language.entries.filter { flag("lang_" + it.code) }.ifEmpty { listOf(Language.PERSIAN) }

    fun flag(name: String) = saved.getBoolean(name, name in DEFAULTS)
    fun setFlag(name: String, on: Boolean) = saved.edit().putBoolean(name, on).apply()

    fun dark(config: Configuration) = flag("contrast") || theme == 2 ||
        (theme == 0 && (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)

    companion object {
        private val DEFAULTS = setOf("samsungNumbers", "googleNumbers", "archiveDictation",
            "lang_fa", "lang_en", "lang_ar", "nativeDigits",
            "haptics", "preview", "suggestions", "autoCaps", "doubleSpace", "glide")
    }
}

internal data class KeyboardField(val type: Int, val options: Int, val locked: Boolean) {
    private val category = type and InputType.TYPE_MASK_CLASS
    private val variation = type and InputType.TYPE_MASK_VARIATION
    val raw = category == InputType.TYPE_NULL
    val secret = locked || raw ||
        (category == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) ||
        (category == InputType.TYPE_CLASS_TEXT && !canDictate(type))
    val voice = !locked && canDictate(type)
    val ascii = (options and EditorInfo.IME_FLAG_FORCE_ASCII) != 0 ||
        (category == InputType.TYPE_CLASS_TEXT && (secret || variation in setOf(
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_URI)))
    val privateEditor = secret || (options and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
    val suggest = !privateEditor && !ascii && category == InputType.TYPE_CLASS_TEXT &&
        type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0 && variation != InputType.TYPE_TEXT_VARIATION_FILTER
    val page = when (category) {
        InputType.TYPE_CLASS_NUMBER -> KeyPage.NUMBERS
        InputType.TYPE_CLASS_PHONE -> KeyPage.PHONE
        InputType.TYPE_CLASS_DATETIME -> KeyPage.DATE
        else -> KeyPage.LETTERS
    }
    val action = if (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) EditorInfo.IME_ACTION_NONE
        else options and EditorInfo.IME_MASK_ACTION
    val enterLabel = when (action) {
        EditorInfo.IME_ACTION_GO -> "برو"
        EditorInfo.IME_ACTION_SEARCH -> "جست‌وجو"
        EditorInfo.IME_ACTION_SEND -> "ارسال"
        EditorInfo.IME_ACTION_NEXT -> "بعدی"
        EditorInfo.IME_ACTION_DONE -> "تأیید"
        EditorInfo.IME_ACTION_PREVIOUS -> "قبلی"
        else -> "↵"
    }
}
