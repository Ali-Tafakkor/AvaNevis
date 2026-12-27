package org.avanevis.mobile

import android.text.InputType

internal enum class KeyboardSkin { GOOGLE, SAMSUNG }

internal data class TypingKey(
    val code: String,
    val label: String = code,
    val weight: Float = 1f,
    val hint: String = "",
    val alternatives: List<String> = emptyList(),
    val description: String = label,
    val active: Boolean = false,
    val operatorIndex: Int = -1,
    val holdCommand: String? = null,
)

internal enum class KeyPage { LETTERS, SYMBOLS, MORE, NUMBERS, PHONE, DATE }

/** Key order is physical, from the left edge of the display, regardless of editor direction. */
internal object KeyboardLayout {
    private const val ASCII = "1234567890"
    private const val PERSIAN = "۱۲۳۴۵۶۷۸۹۰"
    private const val ARABIC = "١٢٣٤٥٦٧٨٩٠"

    private val englishLetters = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val persianLetters = listOf("ضصثقفغعهخحج", "شسیبلاتنمکگ", "ظطژزرذدپوچ")
    private val samsungPersian = listOf("صثقفعهخحجچ", "شسیبلاتنمپ", "طزردوکگ")
    private val persianShift = listOf("ضً@#غ%/-()", "َُئِّآ'\":!", "ظژ؛ذ،؟ء")
    private val samsungShortcuts = listOf("+×÷=/_<>[]", "!@#$%&*()", "-'\":;,?")
    private val arabicLetters = listOf("ضصثقفغعهخحج", "شسيبلاتنمكط", "ذءؤرىةوزظد")

    fun letterRows(language: Language, skin: KeyboardSkin = KeyboardSkin.GOOGLE): List<String> = when (language) {
        Language.ENGLISH -> englishLetters
        Language.PERSIAN -> if (skin == KeyboardSkin.SAMSUNG) samsungPersian else persianLetters
        Language.ARABIC -> arabicLetters
    }

    private val back = TypingKey("#back", "⌫", 1.5f, description = "پس‌بر")
    private val languageKey = TypingKey("#language", "◎", description = "تغییر زبان")
    private val spacer = TypingKey("#spacer", "", .5f)
    private val hide = TypingKey("#hide", "⌄", description = "بستن صفحه‌کلید")
    private val left = TypingKey("#left", "←", description = "حرکت به چپ")
    private val right = TypingKey("#right", "→", description = "حرکت به راست")
    private val vowels = "ًٌٍَُِّْٰ".map { it.toString() }
    private val halfSpace = TypingKey("\u200C", "⫶", alternatives = vowels, description = "نیم‌فاصله")

    // Long press choices are in priority order, so the common Persian آ is the default on ا.
    private val variants = mapOf(
        'a' to "áàâäæãåā", 'c' to "çćč", 'd' to "ďð", 'e' to "éèêëēėę",
        'i' to "íìîïīı", 'l' to "ł", 'n' to "ñń", 'o' to "óòôöœøõō",
        's' to "ßśš", 'u' to "úùûüū", 'y' to "ýÿ", 'z' to "žźż",
        'ز' to "ژ", 'و' to "ؤ", 'ک' to "ك", 'ی' to "ئيى", 'گ' to "ڭ",
        'ب' to "پ", 'ج' to "چ", 'ك' to "گک", 'ي' to "ئىی", 'ى' to "ئيی",
        'ت' to "ة", 'ف' to "ڤ", 'ق' to "ڨ", 'ع' to "ء",
    )
    private val alternatives = mapOf(
        '-' to "–—−", '+' to "±", '/' to "\\÷", '*' to "×•", '=' to "≠≈",
        '"' to "“”«»", '\'' to "‘’", '$' to "€£¥₹¢﷼", '%' to "٪‰", '٪' to "%‰",
        '!' to "¡", '?' to "؟¿", '؟' to "?¿", '؛' to ";", ';' to "؛",
        '[' to "〈", ']' to "〉", '<' to "≤«", '>' to "≥»", '«' to "“\"", '»' to "”\"",
        ':' to "؛;", 'π' to "Π", '×' to "*", '÷' to "/", '√' to "∛", '°' to "℃℉",
    )

    fun rows(language: Language, skin: KeyboardSkin, page: KeyPage, shift: Int,
        numberRow: Boolean, nativeDigits: Boolean, inputType: Int, enterLabel: String,
        allowEditing: Boolean = true): List<List<TypingKey>> {
        val enter = TypingKey("#enter", enterLabel, 1.5f,
            description = if (enterLabel == "↵") "خط جدید" else enterLabel)
        val digits = when {
            !nativeDigits -> ASCII
            language == Language.PERSIAN -> PERSIAN
            language == Language.ARABIC -> ARABIC
            else -> ASCII
        }
        if (page == KeyPage.NUMBERS || page == KeyPage.PHONE || page == KeyPage.DATE) {
            return keypad(page, language, digits, inputType, enter, skin)
        }
        val editing = allowEditing && canDictate(inputType)
        return buildList {
            if (page == KeyPage.LETTERS) {
                if (numberRow) add(digitRow(language, digits, editing))
                addAll(letters(language, skin, shift, if (numberRow) "" else digits))
            } else {
                addAll(symbols(language, skin, page, digits, editing))
            }
            add(bottom(language, skin, page, inputType, digits, enter))
        }
    }

    private fun letters(language: Language, skin: KeyboardSkin, shift: Int, hints: String): List<List<TypingKey>> {
        val upper = language == Language.ENGLISH && shift != 0
        val samsung = skin == KeyboardSkin.SAMSUNG
        val compact = samsung && language == Language.PERSIAN
        val swapped = compact && shift != 0
        fun row(chars: String, shortcuts: String = "", extraDigits: String = "", showHints: Boolean = true) = chars.mapIndexed { index, c ->
            val letter = if (upper) c.uppercase() else c.toString()
            val variant = when (c) {
                'ا' -> if (language == Language.PERSIAN) "آأإءٱ" else "أإآٱء"
                'ه' -> if (language == Language.PERSIAN) "ۀةە" else "ةۀ"
                'ل' -> "ـ"
                else -> variants[c].orEmpty()
            }
            val shortcut = shortcuts.getOrNull(index)?.toString()
            val code = if (swapped) requireNotNull(shortcut) else letter
            val extra = if (swapped) letter else shortcut
            val options = buildList {
                if (samsung && extra != null) add(extra)
                for (other in variant) {
                    val option = if (upper) other.uppercase() else other.toString()
                    if (option != code && option !in this) add(option)
                }
                if (!samsung && extra != null && extra !in this) add(extra)
                extraDigits.getOrNull(index)?.let { add(it.toString()) }
            }
            val label = if (code[0].category == CharCategory.NON_SPACING_MARK) "◌$code" else code
            TypingKey(code, label, hint = if (showHints) extra.orEmpty() else "", alternatives = options)
        }

        // Use the same character geometry as the glide decoder.
        val (first, second, third) = letterRows(language, skin)
        if (!compact && language != Language.ENGLISH) {
            return listOf(row(first, hints), row(second), row(third) + back.copy(weight = 1f))
        }
        val shiftKey = TypingKey("#shift", if (shift == 2) "⇪" else "⇧", 1.5f,
            description = when {
                compact -> if (swapped) "حروف اصلی" else "حروف و نشانه‌های بیشتر"
                shift == 2 -> "Caps lock"
                shift == 1 -> "Shift on"
                else -> "Shift"
            }, active = upper || swapped)
        if (compact) return listOf(
            row(first, persianShift[0], hints),
            row(second, persianShift[1]),
            listOf(shiftKey) + row(third, persianShift[2]) + back,
        )
        return listOf(
            if (samsung) row(first, samsungShortcuts[0], hints) else row(first, hints),
            listOf(spacer) + row(second, if (samsung) samsungShortcuts[1] else "@#$%&-*+!", showHints = samsung) + spacer,
            listOf(shiftKey) + row(third, if (samsung) samsungShortcuts[2] else "()'\":;?", showHints = samsung) + back,
        )
    }

    private fun digitRow(language: Language, digits: String, editing: Boolean) = digits.mapIndexed { index, c ->
        val other = if (digits != ASCII) ASCII else when (language) {
            Language.PERSIAN -> PERSIAN
            Language.ARABIC -> ARABIC
            Language.ENGLISH -> "¹²³⁴⁵⁶⁷⁸⁹⁰"
        }
        // Position follows the physical row independently of the displayed digit script.
        val shortcut = when (ASCII[index]) {
            '1' -> "#numbers"
            '7' -> if (editing) "#all" else null
            '8' -> if (editing) "#copyAll" else null
            '9' -> if (editing) "#paste" else null
            else -> null
        }
        TypingKey(c.toString(), alternatives = listOf(other[index].toString()), holdCommand = shortcut)
    }

    private fun symbolRow(chars: String) = chars.map { c ->
        TypingKey(c.toString(), alternatives = alternatives[c].orEmpty().map { it.toString() })
    }

    private fun symbols(language: Language, skin: KeyboardSkin, page: KeyPage, digits: String,
        editing: Boolean): List<List<TypingKey>> {
        val first = page == KeyPage.SYMBOLS
        val google = skin == KeyboardSkin.GOOGLE
        val latin = language == Language.ENGLISH
        val switch = TypingKey(if (first) "#more" else "#symbols",
            if (google) { if (first) "=\\<" else if (latin) "?123" else "؟" + digits.take(3) }
            else { if (first) "1/2" else "2/2" },
            weight = 1.5f, description = if (first) "نمادهای بیشتر" else "اعداد و نمادها")
        if (!google) {
            val top = if (first) samsungShortcuts[0] else "\u0060~\\|{}€£¥$"
            val middle = if (!first) "°•○●□■♤♡◇♧" else if (latin) "!@#$%^&*()" else "!@#﷼٪^&*()"
            val tail = if (!first) "☆▪¤《》¡¿" else if (latin) samsungShortcuts[2] else "-'\":؛،؟"
            return listOf(digitRow(language, if (first) digits else ASCII, editing), symbolRow(top),
                symbolRow(middle), listOf(switch) + symbolRow(tail) + back)
        }
        val top = if (first) digitRow(language, digits, editing) else symbolRow("~\u0060|•√π÷×§∆")
        val middle = if (!first) "£¥$¢^°={}\\" else if (latin) "@#$%&-*+()" else "@#﷼_&-+()،"
        val tail = if (!first) { if (latin) "_<>[]©®" else "٪©®™✓[]" }
            else if (latin) "!\"':;?/" else "/«»:؛!؟"
        return listOf(top, symbolRow(middle), listOf(switch) + symbolRow(tail) + back)
    }

    private fun alphabet(language: Language) = TypingKey("#letters", when (language) {
        Language.ENGLISH -> "ABC"
        Language.PERSIAN -> "اب‌پ"
        Language.ARABIC -> "أبج"
    }, 1.5f, description = "بازگشت به حروف")

    private fun bottom(language: Language, skin: KeyboardSkin, page: KeyPage, type: Int, digits: String,
        enter: TypingKey): List<TypingKey> {
        val google = skin == KeyboardSkin.GOOGLE
        val latin = language == Language.ENGLISH
        val punctuation = if (latin) listOf("?", "!", ",", "…", ":", ";")
            else listOf("؟", "!", "،", "…", ":", "؛")
        val variation = type and InputType.TYPE_MASK_VARIATION
        val web = variation == InputType.TYPE_TEXT_VARIATION_URI
        val email = variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        val emoji = canDictate(type)
        val comma = if (latin) "," else "،"
        val secondary = when {
            email -> TypingKey("@", alternatives = listOf("_", "-", "+"))
            web -> TypingKey("/", alternatives = listOf(":", "-", "_", "www."))
            google && !latin && page == KeyPage.MORE -> TypingKey("«", alternatives = listOf("<", "‹", "_"))
            google && page != KeyPage.LETTERS -> TypingKey(",", alternatives = punctuation)
            google && emoji -> TypingKey(comma, hint = "☺", alternatives = listOf("#emoji", "#options", "#sideRight"))
            google -> TypingKey(comma, alternatives = punctuation)
            else -> TypingKey(comma, alternatives = buildList {
                addAll(listOf(comma, if (latin) "?" else "؟", "!", "'", "$", "%", "@", "-", "/", ":", "#"))
                if (emoji) add("#emoji")
            })
        }
        val dot = TypingKey(".", hint = if (google && !latin && !web && !email && page == KeyPage.LETTERS) "◌ً" else "", alternatives = when {
            web || email -> listOf(".com", ".ir", ".org", ".net", ".co", ".io")
            !google && !latin -> listOf("،", "؟", "!", "\"", "؛", "ّ", "ُ", "ِ", "ً", "َ")
            !latin -> vowels + punctuation + listOf(",", "'", "\"")
            else -> punctuation
        })
        val space = TypingKey("#space", when (language) {
            Language.ENGLISH -> if (google) "English" else "English (US)"
            Language.PERSIAN -> "فارسی"
            Language.ARABIC -> "العربية"
        }, description = if (google) "فاصله" else "فاصله، برای تغییر زبان به طرفین بکشید")
        return buildList {
            if (page == KeyPage.LETTERS) {
                val symbols = if (google) (if (latin) "?" else "؟") + digits.take(3) else "!#1"
                add(TypingKey("#symbols", symbols, 1.5f, description = "اعداد و نمادها",
                    alternatives = if (google) emptyList() else listOf("#numbers")))
            } else {
                val letters = alphabet(language)
                add(if (!google && language == Language.PERSIAN) letters.copy(label = "اب") else letters)
            }
            add(secondary)
            if (google) {
                if (page == KeyPage.LETTERS) add(languageKey)
                else add(TypingKey("#numbers", "123", description = "صفحهٔ اعداد"))
            }
            val special = !latin && !web && !email && (!google || (language == Language.PERSIAN && page == KeyPage.LETTERS))
            val used = sumOf { it.weight.toDouble() }.toFloat()
            add(space.copy(weight = 10f - used - 1f - enter.weight - (if (special) 1f else 0f)))
            if (special) {
                if (language == Language.PERSIAN) add(halfSpace)
                else add(TypingKey("َ", "◌َ", alternatives = vowels.drop(1), description = "حرکت‌گذاری"))
            }
            add(if (google && !latin && page == KeyPage.MORE) TypingKey("»", alternatives = listOf(">", "›")) else dot)
            add(enter)
        }
    }

    /** Restricted editors often reject localized numerals, so their pad always emits ASCII. */
    private fun keypad(page: KeyPage, language: Language, digits: String, inputType: Int,
        enter: TypingKey, skin: KeyboardSkin): List<List<TypingKey>> {
        val textPad = page == KeyPage.NUMBERS && inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_NUMBER
        if (textPad && skin == KeyboardSkin.GOOGLE) {
            // The calculator is a second pad for text. It never replaces PIN/phone fields.
            fun number(n: Int): TypingKey {
                val local = digits[if (n == 0) 9 else n - 1].toString()
                return TypingKey(n.toString(), weight = 2.4f, alternatives = if (local == n.toString()) emptyList() else listOf(local))
            }
            fun op(n: Int) = TypingKey("+-*/"[n].toString(), weight = 1.5f, operatorIndex = n)
            return listOf(
                listOf(op(0), number(1), number(2), number(3), TypingKey("%", weight = 1.5f, alternatives = listOf("٪"))),
                listOf(op(1), number(4), number(5), number(6), TypingKey("#space", "␣", 1.5f, description = "فاصله")),
                listOf(op(2), op(3), number(7), number(8), number(9), back),
                listOf(alphabet(language), TypingKey(",", alternatives = listOf("،")), TypingKey("#symbols", "!?#", 1.4f),
                    number(0), TypingKey("=", weight = 1.4f), TypingKey("."), enter),
            )
        }
        val numbers = if (textPad) digits else ASCII
        val phone = page == KeyPage.PHONE
        val date = page == KeyPage.DATE
        val signed = inputType and InputType.TYPE_NUMBER_FLAG_SIGNED != 0
        val decimal = inputType and InputType.TYPE_NUMBER_FLAG_DECIMAL != 0
        val time = inputType and InputType.TYPE_MASK_VARIATION == InputType.TYPE_DATETIME_VARIATION_TIME
        fun digit(n: Int): TypingKey {
            val code = numbers[if (n == 0) 9 else n - 1].toString()
            if (!phone) return TypingKey(code)
            val group = when (n) {
                2 -> "ABC"; 3 -> "DEF"; 4 -> "GHI"; 5 -> "JKL"; 6 -> "MNO"
                7 -> "PQRS"; 8 -> "TUV"; 9 -> "WXYZ"; 0 -> "+"; else -> ""
            }
            return TypingKey(code, hint = group, alternatives = if (n == 0) listOf("+") else emptyList())
        }
        val side1 = when {
            phone -> TypingKey("+", alternatives = listOf("(", ")", "-", " "))
            date -> TypingKey(if (time) ":" else "/", alternatives = listOf("-", ".", ":"))
            textPad || signed -> TypingKey("-", alternatives = listOf("+"))
            else -> left
        }
        val side2 = when {
            phone -> TypingKey(",", alternatives = listOf(";"))
            date -> TypingKey("-")
            textPad -> TypingKey("+", alternatives = listOf("=", "×", "÷"))
            else -> right
        }
        val bottomLeft = when {
            phone -> TypingKey("*")
            date -> TypingKey(if (time) "a" else ":", alternatives = if (time) listOf("p", "m") else emptyList())
            textPad -> alphabet(language).copy(weight = 1f)
            else -> hide
        }
        val bottomRight = when {
            phone -> TypingKey("#")
            date -> TypingKey(if (time) "p" else ".", alternatives = if (time) listOf("m") else emptyList())
            textPad || decimal -> TypingKey(".", alternatives = listOf(","))
            signed -> TypingKey("+")
            else -> TypingKey("#delete", "⌦", description = "حذف حرف بعدی")
        }
        return listOf(
            listOf(digit(1), digit(2), digit(3), back.copy(weight = 1f)),
            listOf(digit(4), digit(5), digit(6), side1),
            listOf(digit(7), digit(8), digit(9), side2),
            listOf(bottomLeft, digit(0), bottomRight, enter.copy(weight = 1f)),
        )
    }
}
