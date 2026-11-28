package kitchen

sealed interface Command {
    data class Start(val name: String, val seconds: Long) : Command
    data class Timer(val action: Action, val name: String, val seconds: Long = 0) : Command
    data class Recipe(val name: String) : Command
    enum class Action { CANCEL, ADD, SUBTRACT, SET, PAUSE, RESUME, RESET, STATUS }
    enum class Simple : Command { LIST, CANCEL_ALL, CONFIRM, HELP, REPEAT, STOP, NEXT, REPEAT_STEP, STOP_RECIPE, UNKNOWN }
}

object Intent {
    private val units = mapOf(
        "секунд" to 1L, "секунда" to 1L, "секунды" to 1L, "секунду" to 1L, "сек" to 1L,
        "минут" to 60L, "минута" to 60L, "минуты" to 60L, "минуту" to 60L, "мин" to 60L,
        "час" to 3600L, "часа" to 3600L, "часов" to 3600L,
    )
    private val numbers = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "одну" to 1, "два" to 2, "две" to 2,
        "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8,
        "девять" to 9, "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12,
        "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15, "шестнадцать" to 16,
        "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19, "двадцать" to 20,
        "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60,
        "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90, "сто" to 100,
        "двести" to 200, "триста" to 300, "четыреста" to 400, "пятьсот" to 500,
        "шестьсот" to 600, "семьсот" to 700, "восемьсот" to 800, "девятьсот" to 900,
    )
    private val noise = Regex("[^а-я0-9a-z ]")
    fun normalize(text: String) = text.lowercase().replace('ё', 'е').replace(noise, " ")
        .trim().replace(Regex("\\s+"), " ")

    const val DEFAULT_WAKE = "Коммандер"
    private val wakeWords = setOf(
        "коммандер", "командер", "командир", "коммандир", "командиры", "камандр",
        "командор", "коммандор", "командэр", "коммандэр", "командира", "таймер",
    )
    // Zipformer can drop the final sound on the short, standalone cue.
    private val standaloneWakeVariants = setOf("команде", "комманде", "командэ", "коммандэ", "комадим", "комадия")
    private val wakeFillers = setOf("эй", "ну", "окей")
    private val wakeInput = Regex("[а-яёa-z]+(?:[ -][а-яёa-z]+){0,2}", RegexOption.IGNORE_CASE)

    fun validWakePhrase(value: String) = value.trim().let { it.length in 2..32 && wakeInput.matches(it) }

    fun activation(text: String, custom: String = ""): String? {
        val phrase = normalize(text)
        val candidate = phrase.withoutWakeFiller()
        val key = normalize(custom)
        if (key.isNotEmpty() && key != normalize(DEFAULT_WAKE)) {
            return matchCustomWake(phrase, key) ?: matchCustomWake(candidate, key)
        }
        if (key.isNotEmpty() && candidate.substringBefore(' ') == "таймер") return null
        if (candidate in standaloneWakeVariants) return ""
        val word = candidate.substringBefore(' ')
        if (word !in wakeWords && (word.length !in 6..10 || consonants(word) != "кмндр")) return null
        val command = candidate.substringAfter(' ', "")
        return if (word == "командир") command.removePrefix("в ") else command
    }

    private fun String.withoutWakeFiller() =
        if (substringBefore(' ') in wakeFillers) substringAfter(' ', "") else this

    private fun matchCustomWake(phrase: String, key: String): String? {
        if (key.isEmpty()) return null
        val expected = key.split(' ')
        val words = phrase.split(' ')
        if (words.size < expected.size) return null
        val matches = expected.indices.all { index ->
            val word = expected[index]
            val heard = words[index]
            word == heard || (word.length >= 6 && heard.length >= 5 &&
                consonants(word).let { it.length >= 4 && it == consonants(heard) })
        }
        return if (matches) words.drop(expected.size).joinToString(" ") else null
    }

    private fun consonants(word: String): String = buildString {
        for (letter in word) {
            if (letter !in "аеёиоуыэюяьъ" && lastOrNull() != letter) append(letter)
        }
    }

    fun closeName(first: String, second: String): Boolean {
        if (minOf(first.length, second.length) < 5 || kotlin.math.abs(first.length - second.length) > 1) return false
        val short = if (first.length <= second.length) first else second
        val long = if (first.length <= second.length) second else first
        val difference = short.indices.firstOrNull { short[it] != long[it] } ?: return true
        return if (short.length == long.length) short.drop(difference + 1) == long.drop(difference + 1)
        else short.drop(difference) == long.drop(difference + 1)
    }

    private data class Duration(val start: Int, val seconds: Long)
    private fun duration(words: List<String>): Duration? {
        for (start in words.indices) {
            var current = 0L
            var total = 0L
            var hasNumber = false
            var lastUnit = Long.MAX_VALUE
            var valid = true
            for (word in words.drop(start)) {
                val unit = units[word]
                if (unit != null) {
                    val preceding = words.getOrNull(start - 1)
                    if (!hasNumber && total == 0L && word in setOf("час", "минуту", "секунду") &&
                        preceding !in units && preceding !in numbers && preceding?.toLongOrNull() == null) {
                        current = 1
                        hasNumber = true
                    }
                    if (!hasNumber || unit >= lastUnit) {
                        valid = false
                        break
                    }
                    total += current * unit
                    lastUnit = unit
                    current = 0
                    hasNumber = false
                } else {
                    val value = numbers[word]?.toLong() ?: word.toLongOrNull()
                    if (value == null || value !in 0..86400 ||
                        (hasNumber && (current % 10 != 0L || value >= current || word.first().isDigit()))) {
                        valid = false
                        break
                    }
                    current += value
                    hasNumber = true
                }
            }
            if (valid && !hasNumber && total in 1..86400) return Duration(start, total)
        }
        return null
    }

    fun parse(text: String): Command {
        val phrase = normalize(text)
        val command = when (phrase) {
            "какие таймеры активны", "что у нас готовится", "список таймеров", "покажи таймеры", "перечисли таймеры", "какие есть таймеры" -> Command.Simple.LIST
            "отмени все таймеры", "отменить все таймеры", "сбрось все таймеры", "удали все таймеры" -> Command.Simple.CANCEL_ALL
            "да", "подтверждаю", "да подтверждаю" -> Command.Simple.CONFIRM
            "помощь", "что ты умеешь", "список команд", "какие команды" -> Command.Simple.HELP
            "повтори", "повтори ответ", "скажи еще раз" -> Command.Simple.REPEAT
            "закончили готовить", "заверши сессию", "выключи микрофон", "стоп сессия", "останови сессию" -> Command.Simple.STOP
            "готово", "следующий шаг", "дальше", "продолжай рецепт" -> Command.Simple.NEXT
            "повтори инструкцию", "повтори шаг" -> Command.Simple.REPEAT_STEP
            "отмени рецепт", "останови рецепт" -> Command.Simple.STOP_RECIPE
            else -> null
        }
        if (command != null) return command

        val words = phrase.split(' ')
        val actions = listOf(
            "сколько осталось" to Command.Action.STATUS,
            "когда будут готовы" to Command.Action.STATUS,
            "когда будет готов" to Command.Action.STATUS,
            "когда будет готова" to Command.Action.STATUS,
            "сколько еще" to Command.Action.STATUS, "сколько времени осталось" to Command.Action.STATUS,
            "статус таймера" to Command.Action.STATUS,
            "поставь на паузу" to Command.Action.PAUSE, "приостанови" to Command.Action.PAUSE,
            "продолжи" to Command.Action.RESUME, "возобнови" to Command.Action.RESUME,
            "запусти заново" to Command.Action.RESET, "сбрось таймер" to Command.Action.RESET,
            "удали" to Command.Action.CANCEL, "сними таймер" to Command.Action.CANCEL,
            "измени время для" to Command.Action.SET, "измени" to Command.Action.SET, "поменяй" to Command.Action.SET,
            "перезапусти" to Command.Action.RESET, "отмени" to Command.Action.CANCEL,
            "добавь" to Command.Action.ADD, "убавь" to Command.Action.SUBTRACT,
        )
        for ((prefix, action) in actions) {
            if (!phrase.startsWith("$prefix ")) continue
            val tail = phrase.removePrefix("$prefix ").removePrefix("таймер ")
            if (action == Command.Action.ADD || action == Command.Action.SUBTRACT || action == Command.Action.SET) {
                val parts = tail.split(' ')
                val time = duration(parts) ?: return Command.Simple.UNKNOWN
                val name = parts.take(time.start).joinToString(" ").removeSuffix(" на")
                return if (name.isBlank()) Command.Simple.UNKNOWN else Command.Timer(action, name, time.seconds)
            }
            return Command.Timer(action, tail)
        }
        for (prefix in listOf("готовим ", "начни рецепт ", "запусти рецепт ", "давай приготовим ")) {
            if (phrase.startsWith(prefix)) return Command.Recipe(phrase.removePrefix(prefix))
        }
        val time = duration(words) ?: return Command.Simple.UNKNOWN
        val name = words.take(time.start).joinToString(" ").removeSuffix(" на")
            .replace(Regex("^(поставь|запусти|установи|заведи)( таймер)?( для)?( |$)"), "")
            .replace(Regex("^засеки( |$)"), "").trim()
        if (name.startsWith("не ") || name == "не" || name.split(' ').size > 5) return Command.Simple.UNKNOWN
        val corrected = when (name) {
            "пелешки", "пелмешки", "пемешки", "пельешки" -> "пельмешки"
            else -> name
        }
        return Command.Start(corrected.ifBlank { "Таймер" }, time.seconds)
    }

    fun nameKey(name: String): String = normalize(name).split(' ').joinToString(" ") { word ->
        when (word) {
            "пельмешки", "пельмешкам", "пельмешек", "пельменям", "пельменей", "пельмени",
            "пелешки", "пелмешки", "пемешки", "пельешки" -> "пельмен"
            "макароны", "макаронам", "макарон", "макаронами" -> "макарон"
            "курица", "курице", "курицу", "курицы" -> "куриц"
            "рис", "риса", "рису", "рисом" -> "рис"
            "яйца", "яиц", "яйцам", "яйцо" -> "яйц"
            else -> word.replace(Regex("(ами|ями|ам|ям|ах|ях|ы|и|а|я|у|ю|е)$"), "")
        }
    }
}
