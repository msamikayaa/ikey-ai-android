package com.ikeyai.keyboard.data

data class EmojiCategory(
    val icon: String,
    val title: String,
    val emojis: List<String>
)

object EmojiData {
    val categories: List<EmojiCategory> = listOf(
        EmojiCategory(
            icon = "😀",
            title = "Yüzler",
            emojis = listOf(
                "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
                "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
                "🤩", "😘", "😗", "☺️", "😚", "😙", "🥲", "😋",
                "😛", "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🫢",
                "🫣", "🤫", "🤔", "🫡", "🤐", "🤨", "😐", "😑",
                "😶", "🫥", "😏", "😒", "🙄", "😬", "😮‍💨", "🤥",
                "😌", "😔", "😪", "🤤", "😴", "😷", "🤒", "🤕",
                "🤢", "🤮", "🤧", "🥵", "🥶", "🥴", "😵", "🤯",
                "🤠", "🥳", "🥸", "😎", "🤓", "🧐", "😕", "🫤",
                "😟", "🙁", "☹️", "😮", "😯", "😲", "😳", "🥺",
                "🥹", "😦", "😧", "😨", "😰", "😥", "😢", "😭",
                "😱", "😖", "😣", "😞", "😓", "😩", "😫", "🥱",
                "😤", "😡", "😠", "🤬", "😈", "👿", "💀", "☠️",
                "💩", "🤡", "👹", "👺", "👻", "👽", "👾", "🤖"
            )
        ),
        EmojiCategory(
            icon = "👍",
            title = "Jestler",
            emojis = listOf(
                "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "👌",
                "🤌", "🤏", "✌️", "🤞", "🫰", "🤟", "🤘", "🤙",
                "👈", "👉", "👆", "🖕", "👇", "☝️", "🫵", "👍",
                "👎", "✊", "👊", "🤛", "🤜", "👏", "🙌", "🫶",
                "👐", "🤲", "🤝", "🙏", "✍️", "💅", "🤳", "💪",
                "🦾", "🦵", "🦶", "👂", "👃", "🧠", "🫀", "👀",
                "👁️", "👅", "👄", "🫦", "💋", "👶", "🧒", "👦",
                "👧", "🧑", "👨", "👩", "🧓", "👴", "👵", "👮",
                "🕵️", "👷", "🤴", "👸", "🧙", "🦸", "🕺", "💃"
            )
        ),
        EmojiCategory(
            icon = "🐾",
            title = "Doğa",
            emojis = listOf(
                "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
                "🐻‍❄️", "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵",
                "🙈", "🙉", "🙊", "🐔", "🐧", "🐦", "🐤", "🦆",
                "🦅", "🦉", "🦇", "🐺", "🐗", "🐴", "🦄", "🐝",
                "🦋", "🐌", "🐞", "🐢", "🐍", "🦖", "🐙", "🐠",
                "🐬", "🐳", "🦈", "🐊", "🐘", "🦒", "🐪", "🦩",
                "💐", "🌷", "🌹", "🥀", "🌺", "🌸", "🌼", "🌻",
                "🌞", "🌝", "🌙", "⭐", "🌟", "✨", "⚡", "🔥",
                "🌈", "☀️", "⛅", "☁️", "🌧️", "⛈️", "❄️", "🌊"
            )
        ),
        EmojiCategory(
            icon = "🍔",
            title = "Yiyecek",
            emojis = listOf(
                "🍏", "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇",
                "🍓", "🫐", "🍈", "🍒", "🍑", "🥭", "🍍", "🥥",
                "🥝", "🍅", "🥑", "🥦", "🌶️", "🌽", "🥕", "🧄",
                "🥐", "🥖", "🥨", "🧀", "🥚", "🍳", "🥞", "🧇",
                "🥓", "🥩", "🍗", "🍖", "🌭", "🍔", "🍟", "🍕",
                "🫓", "🥪", "🥙", "🧆", "🌮", "🌯", "🥗", "🍝",
                "🍜", "🍲", "🍛", "🍣", "🍤", "🍦", "🍩", "🍪",
                "🎂", "🍰", "🧁", "🍫", "🍬", "🍭", "☕", "🍵",
                "🧋", "🥤", "🧃", "🍺", "🍻", "🥂", "🍷", "🍹"
            )
        ),
        EmojiCategory(
            icon = "⚽",
            title = "Spor",
            emojis = listOf(
                "⚽", "🏀", "🏈", "⚾", "🎾", "🏐", "🏉", "🎱",
                "🏓", "🏸", "🏒", "🥊", "🥋", "⛳", "⛸️", "🎿",
                "🛹", "🛼", "🏋️", "🚴", "🏊", "🤸", "🧘", "🏆",
                "🥇", "🥈", "🥉", "🏅", "🎖️", "🎫", "🎭", "🎨",
                "🎬", "🎤", "🎧", "🎼", "🎹", "🥁", "🎸", "🎻",
                "🎲", "♟️", "🎯", "🎳", "🎮", "🕹️", "🧩", "🎉",
                "🎊", "🎈", "🎁", "🎀", "🎄", "🎆", "🎇", "🧨"
            )
        ),
        EmojiCategory(
            icon = "✈️",
            title = "Seyahat",
            emojis = listOf(
                "🚗", "🚕", "🚙", "🚌", "🚎", "🏎️", "🚓", "🚑",
                "🚒", "🚐", "🛻", "🚚", "🚜", "🏍️", "🛵", "🚲",
                "🛴", "🚨", "🚆", "🚇", "🚊", "✈️", "🛫", "🛬",
                "🚀", "🛸", "🚁", "⛵", "🚤", "🛳️", "⚓", "⛽",
                "🚦", "🗺️", "🗽", "🗼", "🏰", "🏟️", "🎡", "🎢",
                "🏖️", "🏝️", "🏜️", "🏔️", "🏕️", "🏠", "🏡", "🏢",
                "🏥", "🏦", "🏨", "🕌", "⛪", "🌆", "🌇", "🌉"
            )
        ),
        EmojiCategory(
            icon = "💡",
            title = "Nesne",
            emojis = listOf(
                "⌚", "📱", "💻", "⌨️", "🖥️", "🖨️", "🖱️", "💾",
                "💿", "📷", "📸", "📹", "🎥", "📞", "☎️", "📺",
                "📻", "🧭", "⏰", "⏳", "🔋", "🔌", "💡", "🔦",
                "🕯️", "💸", "💵", "💴", "💶", "💷", "💰", "💳",
                "💎", "⚖️", "🔧", "🔨", "🛠️", "⚙️", "🧲", "💊",
                "🩹", "🩺", "🧬", "🔬", "🔭", "📡", "🔑", "🗝️",
                "🔒", "🔓", "📌", "📍", "📎", "✂️", "📝", "📚"
            )
        ),
        EmojiCategory(
            icon = "❤️",
            title = "Sembol",
            emojis = listOf(
                "❤️", "🧡", "💛", "💚", "💙", "🩵", "💜", "🩷",
                "🖤", "🩶", "🤍", "🤎", "💔", "❤️‍🔥", "❤️‍🩹", "❣️",
                "💕", "💞", "💓", "💗", "💖", "💘", "💝", "💟",
                "💯", "💢", "💥", "💫", "💦", "💨", "💬", "💭",
                "💤", "✅", "❌", "⭕", "🛑", "⛔", "📛", "🚫",
                "⚠️", "❓", "❔", "❗", "❕", "‼️", "⁉️", "♻️",
                "⚜️", "🔱", "❇️", "✳️", "🌐", "💠", "🔔", "🔕",
                "🎵", "🎶", "➕", "➖", "✖️", "➗", "♾️", "™️"
            )
        ),
        EmojiCategory(
            icon = "🇹🇷",
            title = "Bayraklar",
            emojis = listOf(
                "🇹🇷", "🇦🇿", "🇦🇱", "🇧🇦", "🇽🇰", "🇰🇿", "🇺🇿", "🇹🇲",
                "🇰🇬", "🇲🇰", "🇲🇪", "🇷🇸", "🇭🇷", "🇸🇮", "🇬🇷", "🇧🇬",
                "🇷🇴", "🇭🇺", "🇩🇪", "🇦🇹", "🇨🇭", "🇳🇱", "🇧🇪", "🇱🇺",
                "🇫🇷", "🇬🇧", "🇮🇪", "🇮🇹", "🇪🇸", "🇵🇹", "🇸🇪", "🇳🇴",
                "🇩🇰", "🇫🇮", "🇮🇸", "🇵🇱", "🇨🇿", "🇸🇰", "🇺🇦", "🇷🇺",
                "🇧🇾", "🇬🇪", "🇲🇩", "🇪🇪", "🇱🇻", "🇱🇹", "🇨🇾", "🇲🇹",
                "🇺🇸", "🇨🇦", "🇲🇽", "🇧🇷", "🇦🇷", "🇨🇱", "🇨🇴", "🇵🇪",
                "🇺🇾", "🇻🇪", "🇨🇺", "🇯🇲", "🇯🇵", "🇰🇷", "🇨🇳", "🇹🇼",
                "🇭🇰", "🇮🇳", "🇵🇰", "🇧🇩", "🇮🇩", "🇲🇾", "🇸🇬", "🇹🇭",
                "🇻🇳", "🇵🇭", "🇦🇺", "🇳🇿", "🇵🇸", "🇯🇴", "🇱🇧", "🇸🇾",
                "🇮🇶", "🇮🇷", "🇸🇦", "🇦🇪", "🇶🇦", "🇰🇼", "🇴🇲", "🇧🇭",
                "🇾🇪", "🇪🇬", "🇲🇦", "🇹🇳", "🇩🇿", "🇱🇾", "🇸🇩", "🇿🇦",
                "🇳🇬", "🇰🇪", "🇪🇹", "🇬🇭", "🇸🇳", "🇨🇲", "🇪🇺", "🇺🇳"
            )
        )
    )

    private val keywordMap: List<Pair<String, List<String>>> = listOf(
        "gül gülümse mutlu sevinç neşe smile happy joy" to listOf("😀", "😃", "😄", "😁", "😊", "🙂", "☺️", "🥰", "🤩", "🥳"),
        "komik kahkaha haha lol laugh funny" to listOf("😂", "🤣", "😆", "😜", "🤪", "🤡", "😅"),
        "aşk sevgi kalp heart love" to listOf("❤️", "🥰", "😍", "😘", "❤️‍🔥", "💕", "💖", "💘", "💝", "🫶", "💓", "💗", "💔", "🧡", "💛", "💚", "💙", "💜", "🩷", "🤍", "🖤"),
        "öp öpücük kiss" to listOf("😘", "😗", "😚", "😙", "💋"),
        "ağla üzgün hüzün cry sad" to listOf("😢", "😭", "🥺", "🥹", "😔", "😞", "😓", "☹️", "🙁", "💔"),
        "sinir kızgın öfke angry mad" to listOf("😡", "😠", "🤬", "😤", "💢", "😈", "👿"),
        "düşün merak soru think hmm" to listOf("🤔", "🧐", "🤨", "❓", "❔", "💡"),
        "şok şaşır korku omg wow shock" to listOf("😮", "😯", "😲", "😳", "🤯", "😱", "😨", "😰"),
        "uyku yorgun gece sleep tired night" to listOf("😴", "😪", "🥱", "🌙", "🌝", "💤"),
        "hasta grip ateş sick ill" to listOf("😷", "🤒", "🤕", "🤢", "🤮", "🤧", "💊", "🩺"),
        "havalı gözlük cool sunglasses" to listOf("😎", "🤓", "🤠", "😏"),
        "selam merhaba el hello hi wave" to listOf("👋", "🤚", "✋", "🙌", "🤝"),
        "tamam onay evet ok yes thumbs" to listOf("👍", "👌", "✅", "💯", "🤝", "👏", "🙌"),
        "hayır red hayir no wrong" to listOf("👎", "❌", "🚫", "⛔", "🙅"),
        "dua teşekkür rica please thanks pray" to listOf("🙏", "🤲", "🫶", "💐", "❤️"),
        "alkış tebrik kutlama parti clap party congrats" to listOf("👏", "🎉", "🎊", "🥳", "🏆", "🥇", "🎈", "🎁", "🎆", "🥂"),
        "ateş ateşli alev fire hot lit" to listOf("🔥", "❤️‍🔥", "💥", "⚡", "🌶️", "🥵"),
        "yıldız parlak süper star sparkle super" to listOf("⭐", "🌟", "✨", "💫", "💯", "🏆"),
        "kedi cat" to listOf("🐱", "🦁", "🐯", "🐾"),
        "köpek kopek dog" to listOf("🐶", "🐺", "🦊"),
        "hayvan animal" to listOf("🐶", "🐱", "🐻", "🐼", "🦊", "🦁", "🐰", "🦋", "🦅", "🦉", "🐬", "🐳"),
        "çiçek cicek gül papatya flower rose" to listOf("🌹", "🌷", "🌸", "🌺", "🌻", "🌼", "💐", "🥀"),
        "hava güneş yağmur kar sun rain snow weather" to listOf("☀️", "🌞", "⛅", "☁️", "🌧️", "⛈️", "❄️", "🌈", "🌊"),
        "kahve çay içecek coffee tea drink" to listOf("☕", "🍵", "🧋", "🥤", "🧃", "🍷", "🍺", "🥂", "🍹"),
        "yemek aç pizza burger pasta food eat" to listOf("🍕", "🍔", "🍟", "🌭", "🥪", "🌮", "🍝", "🍜", "🍲", "🥗", "🥩", "🍗", "🍳", "🥐"),
        "tatlı pasta kek çikolata cake sweet dessert" to listOf("🎂", "🍰", "🧁", "🍩", "🍪", "🍫", "🍦", "🍬", "🍭"),
        "meyve fruit" to listOf("🍎", "🍏", "🍌", "🍓", "🍉", "🍇", "🍒", "🍑", "🍍", "🥭", "🥝", "🥑"),
        "spor futbol basketbol tenis sport football" to listOf("⚽", "🏀", "🏐", "🎾", "🏈", "⚾", "🏓", "🥊", "🚴", "🏊", "🏋️", "🏆", "🥇"),
        "müzik şarkı kulaklık music song" to listOf("🎵", "🎶", "🎧", "🎤", "🎸", "🎹", "🥁", "🎻", "🎼"),
        "oyun film sinema game movie" to listOf("🎮", "🕹️", "🎲", "♟️", "🎯", "🎬", "🎭", "🎫"),
        "araba uçak seyahat tatil car plane travel" to listOf("🚗", "🚕", "🚌", "🚆", "🚇", "✈️", "🛫", "🚀", "🛵", "🚲", "⛵", "🏖️", "🏝️", "🏔️"),
        "ev ofis bina home office" to listOf("🏠", "🏡", "🏢", "🏨", "🏥", "🏦", "🕌", "🌆"),
        "telefon bilgisayar iş teknoloji phone laptop work" to listOf("📱", "💻", "⌨️", "🖥️", "⌚", "📷", "📸", "📡", "🔋", "💡", "📝", "📚"),
        "para dolar banka ödeme money cash pay" to listOf("💰", "💸", "💵", "💶", "💷", "💳", "💎", "🏦"),
        "saat zaman alarm time clock" to listOf("⏰", "⏳", "⌚", "🧭"),
        "kilit gizli güvenlik anahtar lock key security" to listOf("🔒", "🔓", "🔑", "🗝️", "⚠️", "🛑"),
        "türkiye turkiye bayrak flag" to listOf("🇹🇷", "🇦🇿", "🇦🇱", "🇩🇪", "🇺🇸", "🇬🇧", "🇫🇷", "🇮🇹", "🇪🇸", "🇯🇵", "🇵🇸", "🇪🇺"),
        "azerbaycan azerbaijan" to listOf("🇦🇿"),
        "arnavutluk albania" to listOf("🇦🇱"),
        "bosna bosnia" to listOf("🇧🇦"),
        "kosova kosovo" to listOf("🇽🇰"),
        "almanya germany" to listOf("🇩🇪"),
        "amerika abd usa" to listOf("🇺🇸"),
        "ingiltere uk britain" to listOf("🇬🇧"),
        "fransa france" to listOf("🇫🇷"),
        "italya italy" to listOf("🇮🇹"),
        "ispanya spain" to listOf("🇪🇸"),
        "hollanda netherlands" to listOf("🇳🇱"),
        "isviçre isvicre switzerland" to listOf("🇨🇭"),
        "avusturya austria" to listOf("🇦🇹"),
        "belçika belcika belgium" to listOf("🇧🇪"),
        "yunanistan greece" to listOf("🇬🇷"),
        "bulgaristan bulgaria" to listOf("🇧🇬"),
        "rusya russia" to listOf("🇷🇺"),
        "ukrayna ukraine" to listOf("🇺🇦"),
        "japonya japan" to listOf("🇯🇵"),
        "kore korea" to listOf("🇰🇷"),
        "çin cin china" to listOf("🇨🇳"),
        "brezilya brazil" to listOf("🇧🇷"),
        "arjantin argentina" to listOf("🇦🇷"),
        "kanada canada" to listOf("🇨🇦"),
        "avustralya australia" to listOf("🇦🇺"),
        "filistin palestine" to listOf("🇵🇸"),
        "kazakistan kazakhstan" to listOf("🇰🇿"),
        "özbekistan ozbekistan uzbekistan" to listOf("🇺🇿"),
        "türkmenistan turkmenistan" to listOf("🇹🇲"),
        "kırgızistan kirgizistan kyrgyzstan" to listOf("🇰🇬"),
        "mısır misir egypt" to listOf("🇪🇬"),
        "suudi arabistan saudi" to listOf("🇸🇦"),
        "dubai bae uae" to listOf("🇦🇪"),
        "katar qatar" to listOf("🇶🇦"),
        "gürcistan gurcistan georgia" to listOf("🇬🇪"),
        "kıbrıs kibris cyprus" to listOf("🇨🇾"),
        "isveç isvec sweden" to listOf("🇸🇪"),
        "norveç norvec norway" to listOf("🇳🇴"),
        "polonya poland" to listOf("🇵🇱"),
        "portekiz portugal" to listOf("🇵🇹"),
        "meksika mexico" to listOf("🇲🇽"),
        "hindistan india" to listOf("🇮🇳"),
        "pakistan" to listOf("🇵🇰"),
        "avrupa eu" to listOf("🇪🇺"),
        "güç spor kas strong muscle" to listOf("💪", "🦾", "🏋️", "🔥", "🏆"),
        "göz bak eye look" to listOf("👀", "👁️", "🧐", "🤓")
    )

    /** Keywords folded (Turkish diacritics removed, lowercase) and split once, not on every keystroke. */
    private val foldedKeywordMap: List<Pair<List<String>, List<String>>> by lazy {
        keywordMap.map { (keywords, emojis) ->
            WordSuggester.foldTurkish(keywords).split(' ').filter { it.isNotEmpty() } to emojis
        }
    }

    /** Prefix matches first, then substring matches; duplicates removed, order preserved. */
    fun search(rawQuery: String): List<String> {
        val q = WordSuggester.foldTurkish(rawQuery.trim())
        if (q.isEmpty()) return emptyList()
        val matched = LinkedHashSet<String>()
        val partial = LinkedHashSet<String>()
        for ((keys, emojis) in foldedKeywordMap) {
            when {
                keys.any { it.startsWith(q) } -> matched.addAll(emojis)
                keys.any { it.contains(q) } -> partial.addAll(emojis)
            }
        }
        matched.addAll(partial)
        return matched.toList()
    }
}
