package kitchen

/** The Piper voice accepts IPA character codepoints through Sherpa's VITS frontend. */
class RussianSpeech(dictionary: String) {
    private val lexicon = dictionary.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { it.substringBefore('\t') to it.substringAfter('\t') }
    private val pieces = Regex("[а-яёa-z]+|[0-9]+|[,.!?;:—-]")
    private val clitics = setOf("в", "во", "к", "ко", "с", "со", "у", "из", "на", "по", "за", "до", "для", "и", "а", "же", "бы", "ли")

    fun phonemes(text: String): Array<IntArray> {
        val sentences = mutableListOf<IntArray>()
        val phrase = StringBuilder()
        fun commit() {
            val value = phrase.toString().trim()
            if (value.any { it.isLetter() }) sentences.add(value.map { it.code }.toIntArray())
            phrase.clear()
        }
        for (part in pieces.findAll(text.lowercase())) {
            val token = part.value
            when (token) {
                ".", "!", "?" -> {
                    phrase.append(token)
                    commit()
                }
                ",", ";", ":", "—", "-" -> if (phrase.isNotEmpty()) phrase.append(',')
                else -> {
                    if (phrase.isNotEmpty()) phrase.append(' ')
                    val expanded = token.toLongOrNull()?.let(::russianNumber) ?: token
                    phrase.append(expanded.split(' ').joinToString(" ") {
                        val ipa = lexicon[it] ?: fallback(it)
                        if (it in clitics) ipa.replace("ˈ", "") else ipa
                    })
                }
            }
        }
        commit()
        return sentences.toTypedArray()
    }

    private fun fallback(word: String): String {
        val vowels = "аеиоуыэюяё"
        val stress = word.indexOf('ё').takeIf { it >= 0 } ?: word.indexOfFirst { it in vowels }
        val result = StringBuilder()
        word.forEachIndexed { index, char ->
            val previous = word.getOrNull(index - 1)
            val next = word.getOrNull(index + 1)
            val iotated = previous == null || previous in vowels || previous in "ьъ"
            val softened = char in "бвгдзклмнпрстфх" && next != null && next in "еёиюяь"
            if (index == stress) result.append('ˈ')
            val sound = when (char) {
                'а' -> if (index == stress) "a" else "ɐ"
                'о' -> if (index == stress) "o" else "ɐ"
                'е' -> if (iotated) "je" else if (index == stress) "e" else "ɪ"
                'ё' -> if (iotated) "jo" else "o"
                'ю' -> if (iotated) "ju" else "u"
                'я' -> (if (iotated) "j" else "") + if (index == stress) "a" else "ɐ"
                'у' -> "u"; 'ы' -> "ɨ"; 'э' -> "e"; 'и' -> "i"; 'й' -> "j"
                'б' -> if (next == null) "p" else "b"
                'в' -> if (next == null) "f" else "v"
                'г' -> if (next == null) "k" else "ɡ"
                'д' -> if (next == null) "t" else "d"
                'з' -> if (next == null) "s" else "z"
                'ж' -> if (next == null) "ʂ" else "ʐ"
                'к' -> "k"; 'л' -> "l"; 'м' -> "m"; 'н' -> "n"; 'п' -> "p"
                'р' -> "r"; 'с' -> "s"; 'т' -> "t"; 'ф' -> "f"; 'х' -> "x"
                'ц' -> "ts"; 'ч' -> "tɕ"; 'ш' -> "ʂ"; 'щ' -> "ɕː"; 'ь', 'ъ' -> ""
                else -> char.toString()
            }
            result.append(sound)
            if (softened) result.append('ʲ')
        }
        return result.toString()
    }
}

private val ones = listOf("ноль", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
    "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
    "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать")
private val tens = listOf("", "", "двадцать", "тридцать", "сорок", "пятьдесят", "шестьдесят", "семьдесят", "восемьдесят", "девяносто")
private val hundreds = listOf("", "сто", "двести", "триста", "четыреста", "пятьсот", "шестьсот", "семьсот", "восемьсот", "девятьсот")

fun russianNumber(number: Long, female: Boolean = false): String {
    if (number !in 0..9999) return number.toString().mapNotNull { it.digitToIntOrNull()?.let(ones::get) }.joinToString(" ")
    if (number >= 1000) {
        val first = number / 1000
        val scale = when (first) { 1L -> "тысяча"; in 2..4 -> "тысячи"; else -> "тысяч" }
        val rest = number % 1000
        return russianNumber(first, female = true) + " " + scale +
            if (rest > 0) " " + russianNumber(rest, female) else ""
    }
    if (number >= 100) {
        val rest = number % 100
        return hundreds[(number / 100).toInt()] + if (rest > 0) " " + russianNumber(rest, female) else ""
    }
    return when {
        number >= 20 -> {
            val rest = number % 10
            tens[(number / 10).toInt()] + if (rest > 0) " " + russianNumber(rest, female) else ""
        }
        female && number == 1L -> "одна"
        female && number == 2L -> "две"
        else -> ones[number.toInt()]
    }
}
