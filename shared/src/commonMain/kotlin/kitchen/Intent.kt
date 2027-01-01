package kitchen

sealed interface Command {
    data class Start(val name: String, val seconds: Long) : Command
    data class Timer(val action: Action, val name: String, val seconds: Long = 0) : Command
    data class Recipe(val name: String) : Command
    enum class Action { CANCEL, ADD, SUBTRACT, SET, PAUSE, RESUME, RESET, STATUS }
    enum class Simple : Command { LIST, CANCEL_ALL, CONFIRM, HELP, REPEAT, STOP, NEXT, REPEAT_STEP, STOP_RECIPE, WAIT, UNKNOWN }
}

object Intent {
    private val units = mapOf(
        "секунд" to 1L, "секунда" to 1L, "секунды" to 1L, "секунду" to 1L, "сек" to 1L,
        "минут" to 60L, "минута" to 60L, "минуты" to 60L, "минуту" to 60L, "мин" to 60L, "минутку" to 60L,
        "час" to 3600L, "часа" to 3600L, "часов" to 3600L, "часик" to 3600L, "секундочку" to 1L, "секундку" to 1L, "минутки" to 60L,
    )
    private val numbers = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "одну" to 1, "два" to 2, "две" to 2, "пару" to 2, "пара" to 2, "двух" to 2,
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
    fun normalize(text: String) = text.lowercase().replace('ё', 'е')
        .replace(Regex("(^|\\s)-\\s*(?=\\d)"), "$1минус ").replace(noise, " ")
        .trim().replace(Regex("\\s+"), " ")

    const val DEFAULT_WAKE = "Коммандер"
    private val wakeWords = setOf(
        "коммандер", "командер", "командир", "коммандир", "командиры", "камандр",
        "командор", "коммандор", "командэр", "коммандэр", "командира", "таймер",
    )
    // Zipformer can drop the final sound on the short, standalone cue.
    private val standaloneWakeVariants = setOf("команде", "комманде", "командэ", "коммандэ", "комадим", "комадия")
    private val wakeFillers = setOf("эй", "ну", "окей", "слушай", "пожалуйста")
    private val wakeInput = Regex("[а-яёa-z]+(?:[ -][а-яёa-z]+){0,2}", RegexOption.IGNORE_CASE)

    fun validWakePhrase(value: String) = value.trim().let { it.length in 2..32 && wakeInput.matches(it) }

    fun activation(text: String, custom: String = ""): String? {
        val phrase = normalize(text)
        val key = normalize(custom)
        if (key.isNotEmpty() && key != normalize(DEFAULT_WAKE)) matchCustomWake(phrase, key)?.let { return it }
        val candidate = phrase.split(' ').dropWhile { it in wakeFillers }.joinToString(" ")
        val direct = matchWake(candidate, key)
        if (direct != null || candidate.isEmpty()) return direct
        if (hasIndirectSpeech(phrase)) return null
        // A wake word inside a longer fragment needs an explicit command after it.
        val words = phrase.split(' ')
        val embedded = words.indices.drop(1).mapNotNull { index ->
            if (key.isEmpty() && words[index] == "таймер") return@mapNotNull null
            matchWake(words.drop(index).joinToString(" "), key)?.takeIf {
                it.isNotEmpty() && explicitCommand(it)
            }
        }
        return embedded.singleOrNull()
    }

    private fun matchWake(candidate: String, key: String): String? {
        if (key.isNotEmpty() && key != normalize(DEFAULT_WAKE)) {
            return matchCustomWake(candidate, key)
        }
        if (key.isNotEmpty() && candidate.substringBefore(' ') == "таймер") return null
        if (candidate in standaloneWakeVariants) return ""
        val word = candidate.substringBefore(' ')
        if (word !in wakeWords && (word.length !in 6..10 || consonants(word) != "кмндр")) return null
        val command = candidate.substringAfter(' ', "")
        return if (word == "командир") command.removePrefix("в ") else command
    }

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

    private val implicitOne = setOf("час", "часик", "минуту", "минутку", "секунду", "секундку", "секундочку")
    private val halfUnits = mapOf("полчаса" to 1800L, "полминуты" to 30L, "полторы минуты" to 90L, "полторы минутки" to 90L,
        "полтора часа" to 5400L, "четверть часа" to 900L)
    private data class Duration(val start: Int, val seconds: Long)
    /** Parse one number, not an arbitrary decreasing sum of number words. */
    private fun wholeNumber(words: List<String>): Long? {
        if (words.isEmpty()) return null
        if (words.size == 1) return (numbers[words[0]]?.toLong() ?: words[0].toLongOrNull())?.takeIf { it in 0..86400 }
        val values = words.map { numbers[it] ?: return null }
        var index = 0
        var total = 0
        if (values[index] in 100..900 && values[index] % 100 == 0) total += values[index++]
        if (index < values.size) {
            val value = values[index++]
            if (value !in 1..99) return null
            total += value
            if (value in 20..90 && value % 10 == 0 && index < values.size) {
                val one = values[index++]
                if (one !in 1..9) return null
                total += one
            }
        }
        return total.toLong().takeIf { index == values.size }
    }

    private val halfNumberWords = setOf("полтора", "полторы", "половиной", "половина")
    private fun duration(words: List<String>): Duration? {
        for (start in words.indices) {
            val preceding = words.getOrNull(start - 1)
            // Do not salvage the tail of an ill-formed number.
            if (preceding in units || preceding in numbers || preceding in halfNumberWords ||
                preceding?.toLongOrNull() != null || preceding in setOf("минус", "плюс", "половиной", "четверть")) continue
            val durationWords = words.drop(start)
            halfUnits[durationWords.joinToString(" ")]?.let { return Duration(start, it) }
            var number = mutableListOf<String>()
            var total = 0L
            var lastUnit = Long.MAX_VALUE
            var valid = true
            var index = 0
            while (index < durationWords.size) {
                val word = durationWords[index++]
                if (word == "и" && number.isEmpty() && total > 0 && index < durationWords.size) continue
                val unit = units[word]
                if (unit != null) {
                    val value = when {
                        number.isEmpty() && word in implicitOne -> 1L
                        number == listOf("полтора") || number == listOf("полторы") -> 1L
                        number.takeLast(2) == listOf("с", "половиной") -> wholeNumber(number.dropLast(2))
                        else -> wholeNumber(number)
                    }
                    var half = number == listOf("полтора") || number == listOf("полторы") ||
                        number.takeLast(2) == listOf("с", "половиной")
                    if (index + 1 < durationWords.size && durationWords.subList(index, index + 2) == listOf("с", "половиной")) {
                        if (half) { valid = false; break }
                        half = true
                        index += 2
                    }
                    if (value == null || unit >= lastUnit || half && unit == 1L) { valid = false; break }
                    total += value * unit + if (half) unit / 2 else 0
                    lastUnit = unit
                    number.clear()
                } else {
                    if (word !in numbers && word.toLongOrNull() == null && word !in halfNumberWords && word != "с") {
                        valid = false; break
                    }
                    number.add(word)
                }
            }
            if (valid && number.isEmpty() && total in 1..86400) return Duration(start, total)
        }
        return null
    }

    private val simplePhrases = mapOf(
        Command.Simple.LIST to "какие таймеры активны|что у нас готовится|список таймеров|покажи таймеры|перечисли таймеры|какие есть таймеры|какие таймеры идут|что на таймерах|назови активные таймеры|озвучь таймеры|что сейчас готовится|есть ли таймеры",
        Command.Simple.CANCEL_ALL to "отмени все таймеры|отменить все таймеры|сбрось все таймеры|удали все таймеры|сними все таймеры|очисти таймеры|почисти весь список таймеров|очисти весь список таймеров|обнули все таймеры|выключи все таймеры|останови все таймеры",
        Command.Simple.CONFIRM to "да|подтверждаю|да подтверждаю|подтверди|все верно",
        Command.Simple.HELP to "помощь|что ты умеешь|список команд|какие команды|как тобой пользоваться|подскажи команды|что можно сказать",
        Command.Simple.REPEAT to "повтори|повтори ответ|скажи еще раз|повтори пожалуйста|повтори последнее|еще раз|что ты сказал",
        Command.Simple.STOP to "закончили готовить|заверши сессию|выключи микрофон|стоп сессия|останови сессию|закончи сессию|закрой кухонную сессию|на сегодня все",
        Command.Simple.NEXT to "готово|следующий шаг|дальше|продолжай рецепт|идем дальше|можно дальше|давай дальше|переходи дальше|что дальше|перейди к следующему шагу",
        Command.Simple.REPEAT_STEP to "повтори инструкцию|повтори шаг|повтори этот шаг|что нужно сделать|что делать сейчас|напомни шаг|скажи инструкцию еще раз",
        Command.Simple.STOP_RECIPE to "отмени рецепт|останови рецепт|прерви рецепт|выйди из рецепта|прекрати рецепт|закрой рецепт",
    ).flatMap { (command, phrases) -> phrases.split('|').map { it to command } }.toMap()

    private val actions = mapOf(
        Command.Action.STATUS to "сколько осталось|сколько времени осталось|сколько еще|сколько еще ждать|сколько осталось ждать|когда будут готовы|когда будет готов|когда будет готова|статус таймера|проверь таймер|покажи время для",
        Command.Action.PAUSE to "поставь на паузу|приостанови|пауза|поставь паузу|заморозь|притормози",
        Command.Action.RESUME to "продолжи|возобнови|сними с паузы|убери паузу|продолжай отсчет|запусти дальше",
        Command.Action.RESET to "запусти заново|сбрось таймер|перезапусти|начни заново|перезапустить|заново запусти",
        Command.Action.CANCEL to "удали|сними таймер|отмени|отменить|убери|выключи|останови|отключи",
        Command.Action.SET to "измени время для|замени время для|замени время у|перенастрой таймер|измени|поменяй|переставь",
        Command.Action.ADD to "увеличь время для|добавь|прибавь|накидай|увеличь|продли|прибавить",
        Command.Action.SUBTRACT to "убавь|вычти|отними|сократи|уменьши|сними",
    ).flatMap { (action, phrases) -> phrases.split('|').map { it to action } }
        .sortedByDescending { it.first.length }

    private val starts = "поставь|запусти|установи|заведи|засеки|отсчитай|включи|создай|добавь таймер|напомни через|запусти отсчет|поставить|засечь|таймер"
        .split('|').sortedByDescending { it.length }
    private val recipeStarts = listOf("готовим", "начни рецепт", "запусти рецепт", "давай приготовим",
        "открой рецепт", "выбери рецепт", "хочу приготовить", "будем готовить", "начнем готовить", "давай готовить", "приготовим")
    private val fillers = setOf("пожалуйста", "э", "ээ", "эм", "эмм", "ну", "слушай", "ага", "окей")
    private val courtesy = Regex("(?:^| )(?:если можно|будь добр|будь добра|будь любезен|будь любезна|спасибо)(?= |$)")
    private val indirectSpeech = Regex("(?:^| )(?:не|нет|нельзя|якобы|цитата|сказал[аи]?|говорил[аи]?|попросил[аи]?|скажи)(?= |$)")
    internal fun hasIndirectSpeech(phrase: String) = indirectSpeech.containsMatchIn(phrase)

    internal fun clean(text: String) = normalize(text).replace(courtesy, " ").split(' ')
        .filter { it.isNotEmpty() && it !in fillers }.distinctAdjacent().joinToString(" ")

    private fun List<String>.distinctAdjacent() = filterIndexed { index, word ->
        word != getOrNull(index - 1) || word in numbers || word in units || word.toLongOrNull() != null
    }
    internal fun explicitCommand(text: String): Boolean {
        val phrase = clean(text)
        return phrase in simplePhrases || (starts + recipeStarts + actions.map { it.first }).any { phrase.startsWith("$it ") }
    }

    /** A recipe may provide additional replies appropriate to its current step. */
    fun parse(
        text: String,
        recipeReplies: List<String> = emptyList(),
        awaitingRecipe: Boolean = false,
        activated: Boolean = false,
        activeTimerNames: List<String> = emptyList(),
    ): Command {
        if (Regex("(?:^|\\s)-\\s*\\d").containsMatchIn(text)) return Command.Simple.UNKNOWN
        val phrase = clean(text)
        if (NeuralArguments.exclusion(phrase) != null) return Command.Simple.UNKNOWN
        simplePhrases[phrase]?.let { return it }
        if (hasIndirectSpeech(phrase)) return Command.Simple.UNKNOWN
        val words = phrase.split(' ')
        if (awaitingRecipe) {
            val reply = phrase.removePrefix("да ").removePrefix("уже ").removeSuffix(" уже")
            if (reply in recipeReplies || simplePhrases[reply] == Command.Simple.NEXT ||
                reply in setOf("все готово", "я готов", "я готова", "сделано", "готов", "готовы", "все сделано", "можно продолжать",
                    "управился", "управилась", "все управился", "все управилась", "справился", "справилась", "все справился", "все справилась",
                    "я закончил", "я закончила", "сделал", "сделала", "можем продолжать") ||
                (reply.length in 5..7 && ' ' !in reply && consonants(reply) == "гтв" && closeName(reply, "готово"))
            ) return Command.Simple.NEXT
        }
        if (activated && !explicitCommand(phrase)) {
            val activeKeys = activeTimerNames.map(::nameKey).toSet()
            val commands = (1 until words.lastIndex).mapNotNull { start ->
                val candidate = words.drop(start).joinToString(" ")
                when (val simple = simplePhrases[candidate]) {
                    Command.Simple.LIST, Command.Simple.HELP, Command.Simple.REPEAT -> return@mapNotNull simple
                    else -> Unit
                }
                if (!explicitCommand(candidate)) return@mapNotNull null
                when (val command = parseParameters(candidate, words.drop(start))) {
                    is Command.Start -> command
                    is Command.Timer -> command.takeIf {
                        it.action in setOf(Command.Action.STATUS, Command.Action.PAUSE, Command.Action.RESUME) &&
                            nameKey(it.name) in activeKeys
                    }
                    else -> null
                }
            }.distinct()
            if (commands.isNotEmpty()) return commands.singleOrNull() ?: Command.Simple.UNKNOWN
        }
        return parseParameters(phrase, words)
    }

    private fun parseParameters(phrase: String, words: List<String>): Command {
        for (prefix in recipeStarts) {
            if (phrase.startsWith("$prefix ")) return Command.Recipe(phrase.removePrefix("$prefix "))
        }
        val starter = starts.firstOrNull { phrase.startsWith("$it ") }
        for ((prefix, action) in actions) {
            if (starter != null && starter.length >= prefix.length) break
            if (action == Command.Action.CANCEL && phrase == prefix && prefix.endsWith(" таймер")) {
                return Command.Timer(action, "")
            }
            if (!phrase.startsWith("$prefix ")) continue
            val argument = phrase.removePrefix("$prefix ")
            val tail = if (action == Command.Action.CANCEL) {
                if (argument == "таймер") "" else timerReplyName(argument)
            } else argument.removePrefix("таймер ")
            if (action == Command.Action.ADD || action == Command.Action.SUBTRACT || action == Command.Action.SET) {
                val parts = tail.split(' ')
                val time = duration(parts) ?: return Command.Simple.UNKNOWN
                val name = parts.take(time.start).joinToString(" ").removeSuffix(" на").removeSuffix(" еще").removePrefix("для ").removePrefix("у ")
                return if (name.isBlank()) Command.Simple.UNKNOWN else Command.Timer(action, name, time.seconds)
            }
            return Command.Timer(action, tail)
        }
        if (starter != null) {
            val tail = phrase.removePrefix("$starter ").removePrefix("таймер ").removePrefix("для ")
            val divider = tail.indexOf(" для ")
            if (divider >= 0) {
                val time = duration(tail.substring(0, divider).removePrefix("на ").split(' '))
                val name = tail.substring(divider + 5)
                if (time?.start == 0 && name.split(' ').size <= 5) return Command.Start(name, time.seconds)
            }
            val parts = tail.split(' ')
            val time = duration(parts) ?: return Command.Simple.UNKNOWN
            val name = parts.take(time.start).joinToString(" ").removeSuffix(" на").takeUnless { it == "на" }.orEmpty()
            return timerStart(name, time)
        }
        val time = duration(words) ?: return Command.Simple.UNKNOWN
        return timerStart(words.take(time.start).joinToString(" ").removeSuffix(" на").takeUnless { it == "на" }.orEmpty(), time)
    }

    internal fun containsDurationUnit(text: String) = text.split(' ').any { it in units || it in halfUnits }

    internal data class SpokenDuration(val first: Int, val end: Int, val seconds: Long)

    internal fun spokenDurations(words: List<String>): List<SpokenDuration> = buildList {
        var end = words.size
        while (end > 0) {
            val endIndex = end
            val start = (endIndex - 12).coerceAtLeast(0)
            val match = duration(words.subList(start, endIndex))
            if (match == null) {
                end--
            } else {
                end = start + match.start
                add(SpokenDuration(end, endIndex, match.seconds))
            }
        }
    }.asReversed()

    private fun timerStart(name: String, time: Duration): Command {
        if (name.startsWith("не ") || name == "не" || name.split(' ').size > 5 ||
            name.split(' ').any { it in setOf("на", "для", "через", "минус", "плюс", "ровно", "осталось", "остаться",
                "оставшееся", "оставшиеся", "должно", "теперь", "вместо", "прежнего", "прошло", "всего", "хотя", "надо", "нужно", "время", "времени", "отсчет", "отсчета", "таймер", "таймера", "значение", "укоротить", "убавь") } ||
            Regex("(?:^| )[а-я]+(?:лся|лась|лись)(?= |$)").containsMatchIn(name)) return Command.Simple.UNKNOWN
        val corrected = when (name) {
            "пелешки", "пелмешки", "пемешки", "пельешки" -> "пельмешки"
            else -> name
        }
        return Command.Start(corrected.ifBlank { "Таймер" }, time.seconds)
    }

    internal fun timerReplyName(text: String): String =
        clean(text).removePrefix("да ").removePrefix("это ").removePrefix("таймер ")
            .removePrefix("под названием ").removePrefix("для ").removePrefix("на ")

    internal fun matchingTimers(name: String, timers: List<CookingTimer>): List<CookingTimer> {
        val key = nameKey(name)
        if (key.isEmpty()) return emptyList()
        val exact = timers.filter { nameKey(it.name) == key }
        if (exact.isNotEmpty()) return exact
        return if (key == "яйц") timers.filter { nameKey(it.name) == "вареные яйц" } else emptyList()
    }

    fun nameKey(name: String): String = normalize(name).split(' ').joinToString(" ") { word ->
        when (word) {
            "пельмешки", "пельмешкам", "пельмешек", "пельмешками", "пельменям", "пельменей", "пельмени",
            "пелешки", "пелмешки", "пемешки", "пельешки" -> "пельмен"
            "макароны", "макаронам", "макарон", "макаронами" -> "макарон"
            "курица", "курице", "курицу", "курицы" -> "куриц"
            "рис", "риса", "рису", "рисом" -> "рис"
            "яйца", "яиц", "яйцам", "яйцо" -> "яйц"
            else -> word.replace(Regex("(ами|ями|ам|ям|ах|ях|ы|и|а|я|у|ю|е)$"), "")
        }
    }
}
