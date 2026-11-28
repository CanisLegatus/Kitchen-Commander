package kitchen

sealed interface Command {
    data class Start(val name: String, val seconds: Long) : Command
    data class Timer(val action: Action, val name: String, val seconds: Long = 0) : Command
    data class Recipe(val name: String) : Command
    enum class Action { CANCEL, ADD, SUBTRACT, PAUSE, RESUME, RESET, STATUS }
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

    private val wakeWords = setOf(
        "коммандер", "командер", "командир", "коммандир", "командиры",
        "командор", "коммандор", "командэр", "коммандэр", "командира", "таймер",
    )
    // Zipformer can drop the final sound on the short, standalone cue.
    private val standaloneWakeVariants = setOf("команде", "комманде", "командэ", "коммандэ", "комадим", "комадия")
    private val wakeFillers = setOf("эй", "ну", "окей")

    fun activation(text: String): String? {
        val phrase = normalize(text)
        val candidate = if (phrase.substringBefore(' ') in wakeFillers) phrase.substringAfter(' ', "") else phrase
        if (candidate in standaloneWakeVariants) return ""
        val word = candidate.substringBefore(' ')
        if (word !in wakeWords) return null
        val command = candidate.substringAfter(' ', "")
        return if (word == "командир") command.removePrefix("в ") else command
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
            "какие таймеры активны", "что у нас готовится", "список таймеров" -> Command.Simple.LIST
            "отмени все таймеры", "отменить все таймеры" -> Command.Simple.CANCEL_ALL
            "да", "подтверждаю", "да подтверждаю" -> Command.Simple.CONFIRM
            "помощь", "что ты умеешь" -> Command.Simple.HELP
            "повтори" -> Command.Simple.REPEAT
            "закончили готовить", "заверши сессию" -> Command.Simple.STOP
            "готово", "следующий шаг" -> Command.Simple.NEXT
            "повтори инструкцию" -> Command.Simple.REPEAT_STEP
            "отмени рецепт" -> Command.Simple.STOP_RECIPE
            else -> null
        }
        if (command != null) return command

        val words = phrase.split(' ')
        val actions = listOf(
            "сколько осталось" to Command.Action.STATUS,
            "когда будут готовы" to Command.Action.STATUS,
            "когда будет готов" to Command.Action.STATUS,
            "когда будет готова" to Command.Action.STATUS,
            "приостанови" to Command.Action.PAUSE, "продолжи" to Command.Action.RESUME,
            "перезапусти" to Command.Action.RESET, "отмени" to Command.Action.CANCEL,
            "добавь" to Command.Action.ADD, "убавь" to Command.Action.SUBTRACT,
        )
        for ((prefix, action) in actions) {
            if (!phrase.startsWith("$prefix ")) continue
            val tail = phrase.removePrefix("$prefix ").removePrefix("таймер ")
            if (action == Command.Action.ADD || action == Command.Action.SUBTRACT) {
                val parts = tail.split(' ')
                val time = duration(parts) ?: return Command.Simple.UNKNOWN
                val name = parts.take(time.start).joinToString(" ").removeSuffix(" на")
                return if (name.isBlank()) Command.Simple.UNKNOWN else Command.Timer(action, name, time.seconds)
            }
            return Command.Timer(action, tail)
        }
        for (prefix in listOf("готовим ", "начни рецепт ")) {
            if (phrase.startsWith(prefix)) return Command.Recipe(phrase.removePrefix(prefix))
        }
        val time = duration(words) ?: return Command.Simple.UNKNOWN
        val name = words.take(time.start).joinToString(" ").removeSuffix(" на")
            .replace(Regex("^(поставь|запусти|установи)( таймер)?( для)?( |$)"), "")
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
