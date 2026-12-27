package org.avanevis.mobile

internal object KeyboardPanels {
    val icons = listOf("😀", "👍", "🐱", "🍎", "⚽", "🚗", "💡", "❤️", "🏳️")
    val names = listOf("چهره‌ها", "دست و آدمک", "طبیعت", "خوراکی", "فعالیت", "سفر", "اشیا", "نمادها", "پرچم‌ها")
    val groups by lazy {
        listOf(
            "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😋 😛 😜 🤪 🤓 😎 🥳 😏 😒 😞 😔 😟 😢 😭 😤 😠 😡 🤯 😱 😳 🥶 😓 🤗 🤔 🤭 🤫 😐 🙄 😴 🤮 🤧",
            "👍 👎 👏 🙌 🤝 🙏 👋 🤚 ✋ 🖐️ 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✍️ 💪 👀 🧑 👩 👨 👧 👦 👶 👵 👴 🧕 👮 🧑‍💻 👨‍🎓 👩‍🎓 👩‍⚕️ 👨‍⚕️ 🧑‍🍳 👩‍🏫 👑 💍 💋 🫶 👣 💅 👊",
            "🐶 🐱 🐭 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐸 🐵 🐥 🦆 🦉 🐧 🦅 🦋 🐝 🐌 🐞 🐢 🐬 🐳 🐠 🌹 🌻 🌷 🌸 🌺 🍀 🌱 🌵 🌴 🌳 🌞 🌛 ⭐ 🌈 🔥 ☀️ ❄️ ☁️ ☔ 💧 🌊 ⛄",
            "🍏 🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🍒 🍑 🥭 🍍 🥝 🍅 🥑 🥕 🌽 🍞 🥐 🧀 🍳 🍔 🍟 🍕 🌭 🥪 🌮 🍗 🍖 🥗 🍚 🍜 🍿 🍫 🍩 🍪 🎂 🍰 🧁 🍦 🍯 🍭 ☕ 🍵 🥛 🧃 🥤",
            "⚽ 🏀 🏈 ⚾ 🎾 🏐 🏉 🎱 🏓 🏸 🥅 🏆 🥇 🥈 🥉 🏅 🏋️ 🏊 🚴 🧘 🏇 🎯 🎮 🎲 🎨 🎭 🎬 🎤 🎧 🎼 🎹 🥁 🎸 🎻 🎺 🎷 🎪 🎫 🎉 🎊 🎁 🎈 🎀 🎆 🧩 ♟️ 🛹 🏂",
            "🚗 🚕 🚙 🚌 🚎 🏎️ 🚓 🚑 🚒 🚚 🚜 🚲 🛵 🚦 🚧 🚆 🚅 🚇 ✈️ 🛫 🚀 🛰️ 🚁 ⛵ 🚢 ⚓ ⛽ 🗺️ 🏠 🏢 🏫 🏥 🏡 🕌 🕋 🗼 🗽 🏰 🎡 ⛺ 🏖️ 🌅 🏞️ ⛰️ 🌃 🌍 🌙 🌟",
            "⌚ 📱 💻 🖥️ ⌨️ 🖨️ 📷 🎥 📺 📻 🎙️ ☎️ 🔋 🔌 💡 🔦 💰 💳 🔑 🛠️ 🔍 📚 📖 ✏️ 📝 📌 📎 ✂️ 🔒 🔓 📁 📂 💼 📧 📨 📦 📆 📅 ⏰ ⏳ 🔔 🎓 🕶️ 🧢 👔 🎒 🛒 💊",
            "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 💯 ✅ ❌ ⭕ ⚠️ ❗ ❓ 🔴 🟢 🔵 ⚪ ⚫ 🟡 ⭐ ✨ 💫 💥 💬 🗨️ ✔️ 🔸 🔹 🔺 ➕ ➖ ➡️ ⬅️ ⬆️ ⬇️ ♾️ 🇮🇷"
        ).map { it.split(' ') } + listOf(
            listOf("🏁", "🚩", "🎌", "🏴", "🏳️") +
                java.util.Locale.getISOCountries().sorted().map { iso ->
                    buildString { for (letter in iso) appendCodePoint(0x1f1e6 + letter.code - 'A'.code) }
                }
        )
    }

    val combinations by lazy {
        "🎉🥳🎉 🥹🫶 💖✨ 💐🙏 😍🌹 😇🌷 😘💕 🤝🌍 👏👏👏 👋😊 💪🔥 😎☀️ 🌙⭐ 🤍🕊️ 💌💋 ☕🍰 🎂🎁 🐈🐾 🏃💨 ☔🍂 🐝🌸 ✈️🏝️ 🏆🥇 🦋💜 🍓🍫 🔥💯 🌈☁️ 🌞🌻 👀🍿 🤔💭 📖✏️ 😴💤 🎧🎶 🏡🌳".split(' ')
    }

    val emoticons by lazy {
        listOf(":-)", ";-)", ":-D", ":-P", ":-O", ":-(", ":'(", ":|", "<3", "^_^", "T_T", "o_O", "(•‿•)",
            "¯\\_(ツ)_/¯", "(づ｡◕‿‿◕｡)づ", "(≧▽≦)", "ᕙ(⇀‸↼)ᕗ", "(◍•ᴗ•◍)❤", "(ᵔᴥᵔ)", "ʕ•ᴥ•ʔ", "(≧◡≦) ♡",
            "(ಥ﹏ಥ)", "(ﾉ◕ヮ◕)ﾉ*:･ﾟ✧", "(✿◠‿◠)", "⊂(◉‿◉)つ", "(⌐■_■)", "(¬‿¬)", "(._.)", "＼(＾▽＾)／")
    }

    data class SymbolGroup(val title: String, val values: List<String>, val icon: String = "")

    // Keep Samsung's compact catalogue and its existing order independent of the grouped panel.
    val googleEmoji by lazy {
        val titles = listOf("صورتک و شکلک", "افراد و حرکات", "حیوانات و طبیعت", "خوراکی و نوشیدنی",
            "ورزش و فعالیت", "سفر و مکان‌ها", "اشیا", "نمادها", "پرچم‌ها")
        val more = listOf(
            "🥲 🥹 🧐 😙 😚 😝 🥺 😶 🫡 🫠 🤐 🤨 🫤 😕 🥴 🤥 😪 🤤 🤒 😷 🤕 🤢 🥵 😈 👿 💀 👻 👽 🤖 💩 😺 😸 😻 😿 🙀 🙈 🙉 🙊",
            "🫂 👥 👤 👄 🧠 🫀 🫁 🦷 🦴 👁️ 👅 👂 👃 🦶 🦵 👋 🫰 ✊ 👇 👆 👨‍🍳 👩‍🍳 👩‍💻 👨‍💻 👩‍🔬 👨‍🔬 👨‍🚀 👩‍🚀 👨‍⚖️ 👩‍⚖️ 👨‍🏫 👩‍🎤 👨‍🎤 🧙 🧚 🧜 🧝 🧛 🧟 🤴 👸 🧑‍🤝‍🧑 👨‍👩‍👧‍👦",
            "💐 🌼 🪷 🪻 🥀 🌾 🍂 🍁 🍄 ☘️ 🐩 🐈 🐈‍⬛ 🐇 🐿️ 🐕 🦮 🦓 🦒 🦘 🦙 🐘 🦏 🦛 🐪 🐫 🐎 🐐 🐑 🐓 🦚 🕊️ 🐍 🐊 🦎 🦖 🐉 🐲 🐋 🦈 🐙 🦀 🐚 🐾",
            "🥥 🥦 🥒 🧄 🥬 🌶️ 🧅 🥔 🍠 🫓 🥨 🥞 🧇 🥚 🥘 🍲 🥣 🍝 🍣 🍤 🍱 🥟 🍢 🥮 🍮 🍨 🍧 🍬 🧊 🫖 🧋 🧉 🍹",
            "🤸 🤼 ⛷️ 🏄 🚣 🏌️ 🤾 🤽 🏹 🎣 🤿 🥊 🥋 ⛸️ 🎿 🛼 🏒 🏏 🏑 🥏 🪀 🪁 🕹️ 🎳 🪄 🎶 🎵",
            "🛺 🚠 🚟 🚄 🚲 🚁 🛶 🛳️ 🛸 🚥 🧭 🏜️ 🏔️ 🌋 🏝️ 🏟️ 🛕 ⛲ 🗻 🌉 ⛩️ 🕍 🕋 🏙️ 🌆 🌄 🌌 🌐 🌏 🌎",
            "🔌 🔋 📺 📽️ 🕰️ 💾 💿 🧯 📡 🧰 🪛 🧲 💎 💵 💶 💷 🧾 📮 🗞️ 📒 📗 📖 📐 🖍️ 🖊️ 📋 🧸 🧴 🧼 🧪 🧫 🩺 💉",
            "❤️‍🔥 ❤️‍🩹 ♥️ 💌 💟 💢 💨 💤 🗯️ 🕳️ 💭 🙏 ⚡ ✴️ ☮️ ☪️ ✝️ ☯️ ⚛️ ☢️ ♻️ 🚫 ⛔ 🔞 🆗 🆕 🟠 🟣 🟤 🟦 🟨 🟧 🟩 🟥 🟪",
            "🏳️‍🌈 🏴‍☠️"
        )
        groups.mapIndexed { i, base ->
            SymbolGroup(titles[i], (base + more[i].split(' ')).distinct(), icons[i])
        }
    }

    val kaomoji by lazy {
        listOf(
            SymbolGroup("کلاسیک", listOf(":-)", ";-)", "8-)", "B-)", "o:-)", ":-D", ";)", ":-P", ":-*", ":-!", ":-$",
                ":-[", ":-\\", ":-|", ":-X", ":-O", "=-O", ":O", "*\\0/*", ":-(", ":'(", ":|", "<3", "^_^", "T_T", "o_O")),
            SymbolGroup("خندان", listOf("(•‿•)", "(・∀・)", "◉‿◉", "｡◕‿◕｡", "(≧▽≦)", "(✿◠‿◠)", "(⌒‿⌒)", "(ᵔ◡ᵔ)",
                "(◕ᴗ◕✿)", "(＾▽＾)", "(≧◡≦)", "(´∀｀)", "(☆▽☆)", "＼(＾▽＾)／", "(ﾉ◕ヮ◕)ﾉ*:･ﾟ✧", "(✧ω✧)")),
            SymbolGroup("عشق", listOf("(◍•ᴗ•◍)❤", "(♡ω♡)", "(｡♡‿♡｡)", "(♡˙︶˙♡)", "(≧◡≦) ♡", "(•ө•)♡", "♡(ӦｖӦ｡)",
                "ღ˘⌣˘ღ", "(´｡• ᵕ •｡) ♡", "(｡♥‿♥｡)", "( ˘ ³˘)♥", "( ˘˘з)♬", "♡(>ᴗ•)", "(๑♡⌓♡๑)", "♡‿♡", "(♥ω♥*)")),
            SymbolGroup("بغل", listOf("(づ｡◕‿‿◕｡)づ", "⊂(◉‿◉)つ", "(つ≧▽≦)つ", "(つ✧ω✧)つ", "(づ￣ ³￣)づ", "(つ´∀｀)つ",
                "ʕっ•ᴥ•ʔっ", "⊂(•‿•⊂ )", "⊂(・▽・⊂)", "⊂(´･◡･⊂ )", "ლ(・﹏・ლ)", "⊂( ˘ω˘ )⊃")),
            SymbolGroup("عرض اندام", listOf("ᕙ(⇀‸↼)ᕗ", "ᕦ(ò_óˇ)ᕤ", "ᕙ( • ‿ • )ᕗ", "ᕦ(ಥ_ಥ)ᕤ",
                "ᕙ( ͡° ͜ʖ ͡°)ᕗ", "ᕦ(ᵔᴥᵔ)ᕤ", "ᕙ(＠°▽°＠)ᕗ", "ᕦ(･ㅂ･)ᕤ")),
            SymbolGroup("حیوانات", listOf("(ᵔᴥᵔ)", "ʕ•ᴥ•ʔ", "(=^･ω･^=)", "(=^‥^=)", "ʕ´•ᴥ•ʔ", "ฅ^•ﻌ•^ฅ", "U・ᴥ・U",
                "(•ө•)", "／(=･ x ･=)＼", "ʕᵔᴥᵔʔ", "ʕっ˘ڡ˘ςʔ", "(=｀ω´=)")),
            SymbolGroup("غافلگیر", listOf("(⊙_◎)", "Σ(°ロ°)", "(・o・)", "(°〇°)", "(＃°Д°)", "(ꏿ﹏ꏿ)", "＼(◎o◎)／", "(⊙_⊙)")),
            SymbolGroup("ناراحت", listOf("(ಥ﹏ಥ)", "(｡•́︿•̀｡)", "(╥﹏╥)", "(T_T)", "(ノ_<。)", "(つ﹏⊂)", "(´；ω；｀)", "(._.)")),
            SymbolGroup("عصبانی", listOf("(＃＞＜)", "(눈_눈)", "(￣ヘ￣)", "(ಠ_ಠ)", "ლ(ಠ益ಠ)ლ", "ヽ(｀⌒´)ﾉ", "(¬_¬)", "(╯°□°）╯︵ ┻━┻")),
            SymbolGroup("متفرقه", listOf("¯\\_(ツ)_/¯", "(⌐■_■)", "(¬‿¬)", "(－_－) zzZ", "♪(´▽｀)", "(￣▽￣)ノ", "(•̀ᴗ•́)و", "(^_−)☆"))
        )
    }

    private val skinOptions by lazy {
        "👍 👎 👏 🙌 🙏 👋 🤚 ✋ 🖐️ 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✍️ 💪 🧑 👩 👨 👧 👦 👶 👵 👴 🧕 👮 🫶 👊 🏂 🏊 🚴 🧘 🏇 🏋️ 💅".split(' ').associateBy { it.codePointAt(0) }
    }

    fun tones(value: String): List<String> {
        if (value.isEmpty()) return emptyList()
        val original = skinOptions[value.codePointAt(0)] ?: return emptyList()
        // Fit the modifier before a profession's joiner, including on an already tinted recent.
        val suffix = value.indexOf('\u200d').let { if (it < 0) "" else value.substring(it) }
        val base = original.trimEnd('\uFE0F')
        return listOf(original + suffix) + listOf("🏻", "🏼", "🏽", "🏾", "🏿").map { base + it + suffix }
    }

    private fun normalize(value: String) = value.lowercase()
        .replace('ي', 'ی').replace('ى', 'ی').replace('ك', 'ک').replace('ة', 'ه')
        .replace('آ', 'ا').replace('أ', 'ا').replace('إ', 'ا')
        .filter { it.isLetterOrDigit() }

    // Only the built-in keyword list is indexed. Queries never leave the active panel.
    private val topics by lazy {
        val index = mutableListOf<Pair<List<String>, List<String>>>()
        fun add(names: String, values: String) {
            index.add(names.split(' ').map(::normalize) to values.split(' '))
        }
        add("خنده خندیدن لبخند شاد شادی خوشحال ضحك ضحكة سعيد ابتسامة laugh smile funny happy joy", "😂 🤣 😄 😊 😀 😃 😁 😆 😅 🙂 🙃 😉 😌 😇 😋 😝 🤪")
        add("قلب دل عشق محبت دوست دوستت دوستتدارم أحب احب حب heart hearts love iloveyou", "❤️ 💕 💖 😍 🥰 💙 💚 💛 💜 🧡 🖤 🤍 💘 💔 💞 💓 💗 💝")
        add("قرمز قلبقرمز سرخ أحمر قلبأحمر red redheart", "❤️ 🔴 🌹 🍎 🍒")
        add("آبی قلبآبی أزرق blue blueheart", "💙 🔵 🌊")
        add("سبز قلبسبز أخضر green greenheart", "💚 🟢 🌱 🍀")
        add("زرد قلبزرد أصفر yellow yellowheart", "💛 🟡 🌻 ☀️")
        add("بنفش قلببنفش بنفسجي purple purpleheart", "💜 🟣 🍇")
        add("سفید قلبسفید أبيض white whiteheart", "🤍 ⚪ 🕊️")
        add("سیاه مشکی قلبمشکی أسود black blackheart", "🖤 ⚫ 🐈‍⬛")
        add("شکسته قلبشکسته مكسور broken brokenheart", "💔 ❤️‍🩹 😢")
        add("بوس بوسه بغل آغوش قبلة حضن kiss hug", "😘 💋 😙 😚 🤗 🫂")
        add("اشک گریه غم ناراحت غمگین حزين حزن بكاء دموع sad cry tear tears", "😭 😢 😞 😔 😟 🥺 💔 😥")
        add("عصبی عصبانی خشم ناراضی غاضب غضب angry mad", "😡 😠 🤬 😤 🙄")
        add("فکر تعجب شوکه حیرت ترس مفاجأة تفكير خوف think surprised shock scared", "🤔 😮 😲 🤯 😱 😳")
        add("خواب خسته نعاس نوم tired sleep sleepy", "😴 🥱 💤 😪 🛏️ 🌙")
        add("بیمار مریض مريض طبيب دکتر sick doctor", "🤒 🤧 😷 🤕 🏥 💊 🧑‍⚕️")
        add("دست سلام خداحافظ بای مرحبا أهلًا وداع hand hi hello bye wave", "👋 🤚 🙋 🖐️ ✋ 🤝")
        add("ممنون تشکر سپاس مرسی لطفا دعا شکر شكرا رجاء دعاء thanks thank please pray", "🙏 🌹 💐 💝 🤝 😊")
        add("آفرین عالی لایک خوب تایید بله موافق نعم رائع ممتاز إعجاب تصفيق ok like good yes thumbs up clap", "👍 👌 👏 🙌 💪 ✅ 💯")
        add("نه مخالف خیر بد لا رفض no dislike down", "👎 ❌ ⛔ 🙅")
        add("خانواده آدم زن مرد بچه دختر پسر عائلة طفل أسرة family people man woman girl boy baby", "👨‍👩‍👧‍👦 👨 👩 👧 👦 👶 👵 👴 🧕")
        add("تولد تولدت‌مبارک جشن تبریک هدیه کیک مهمانی عيد ميلاد عيدميلاد حفلة مبروك هدية birthday happybirthday party cake gift congrats", "🎂 🎉 🥳 🎈 🎁 🍰 🎊 🥂")
        add("گل رز بهار ورد وردة زهرة زهور flower flowers rose", "🌹 🌷 🌸 💐 🌺 🌻 🌼 🌱")
        add("گربه قط قطة cat kitten", "🐱 🐈 😻 😺 😹 🙀 🐾")
        add("سگ کلب كلب dog puppy", "🐶 🐕 🦮 🐾")
        add("حیوان طبیعت حيوان طبيعة animal nature", "🐶 🐱 🐻 🐼 🦊 🐯 🐰 🐵 🐥 🦋 🐬 🌴 🌳 🌱")
        add("خورشید ماه شب ستاره شمس قمر نجم ليل sun moon star night", "☀️ 🌞 🌙 ⭐ 🌟 ✨ 🌛 🌃")
        add("هوا باران برف آب ابر مطر ثلج ماء طقس rain snow water weather", "🌧️ ☔ 💧 🌊 ❄️ ☃️ ☁️ 🌈")
        add("آتش داغ شعله نار ساخن fire flame hot", "🔥 🥵 💥")
        add("غذا خوراکی گرسنه شام پیتزا طعام أكل جوع food eat pizza", "🍕 🍔 🍟 🥪 🍗 🍖 🥗 🍚 🍜 🍳")
        add("میوه سیب فاكهة تفاح fruit apple", "🍎 🍏 🍇 🍉 🍓 🍒 🍐 🍌 🍊")
        add("چای قهوه نوشیدنی شاي قهوة مشروب tea coffee drink", "☕ 🍵 🫖 🧃 🥤 🥛")
        add("ماشین خودرو سفر هواپیما سيارة سفر طائرة car plane travel", "🚗 🚙 🚕 ✈️ 🛫 🚆 🚀 🚢")
        add("خانه منزل ساختمان شهر بيت مدينة home house city", "🏠 🏡 🏢 🌃 🏙️")
        add("ورزش فوتبال بازی توپ رياضة كرة لعب sport football ball game", "⚽ 🏀 🏐 🏆 🎮 🎲")
        add("آهنگ موسیقی موزیک صدا صوت موسيقى أغنية music sound song mic", "🎵 🎶 🎧 🎤 🎙️ 🎹 🎸")
        add("کتاب درس مدرسه دانشگاه خواندن مدرسة جامعة دراسة book read school study", "📚 📖 📕 📓 🎓 🏫 ✏️")
        add("گوشی موبایل کامپیوتر کار هاتف حاسوب عمل phone mobile computer work", "📱 💻 🖥️ ⌨️ 🧑‍💻 💼")
        add("ساعت زمان وقت ساعة time clock", "⏰ ⌚ ⏳ 🕰️")
        add("پول دلار بانک مال نقود money bank", "💰 💵 💳 💸")
        add("ایران ایرانی فارسی پرچم ايران علم أعلام iran persian flag", "🇮🇷 🏳️ 🏁 🚩")
        add("علامت هشدار سوال تیک سؤال إشارة رموز symbol warning question check", "✅ ❌ ❓ ❗ ⚠️ ✔️ 💯")
        index
    }

    fun search(query: String): List<String> {
        val term = normalize(query)
        if (term.isEmpty()) return emptyList()
        val results = linkedSetOf<String>()
        for ((words, values) in topics) {
            if (term in words) results.addAll(values)
        }
        for ((words, values) in topics) {
            if (results.size >= 24) break
            if (words.any { it.startsWith(term) }) results.addAll(values)
        }
        return results.take(24)
    }

    private fun key(code: String, text: String, active: Boolean = false) = TypingKey("#$code", text, active = active)
    private val back = key("back", "پاک کردن")
    private val abc = key("keys", "حروف")

    fun edit(extend: Boolean, privateMode: Boolean): List<List<TypingKey>> = listOf(
        listOf(key("all", "انتخاب همه"), key("copy", "کپی"), key("cut", "برش"), key("paste", "چسباندن")),
        listOf(key("home", "ابتدا"), key("up", "بالا"), key("end", "انتها"), back),
        listOf(key("left", "چپ"), key("down", "پایین"), key("right", "راست"), key("delete", "حذف")),
        listOf(abc, key("extend", "انتخاب", extend), key("undo", "واگرد"), key("redo", "از نو"))
    ).let { if (privateMode) it.drop(1) else it }

    fun languages(current: Language) = Language.entries.map {
        listOf(key(it.code, it.label, it == current))
    } + listOf(listOf(abc, key("picker", "انتخاب کیبورد")))

}
