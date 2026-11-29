package kitchen

enum class IntentMode(val label: String) {
    CLASSIC("Classic"), HYBRID("Hybrid"), BERT_ONLY("BERT Only")
}

enum class IntentKind {
    START, ADD, SUBTRACT, SET, PAUSE, RESUME, RESET, STATUS, CANCEL,
    LIST, CANCEL_ALL, RECIPE, STOP_RECIPE, NEXT, CONFIRM, WAIT, REPEAT_STEP, REPEAT, HELP, STOP, UNKNOWN;

    val timerAction get() = Command.Action.entries.firstOrNull { it.name == name }

    companion object {
        fun of(command: Command) = when (command) {
            is Command.Start -> START
            is Command.Recipe -> RECIPE
            is Command.Timer -> valueOf(command.action.name)
            is Command.Simple -> valueOf(command.name)
        }
    }
}

data class Prototype(val kind: IntentKind, val embedding: FloatArray)
data class IntentScore(val kind: IntentKind, val similarity: Double, val rank: Double = similarity)
data class Calibration(val similarity: Double, val margin: Double, val directionWeight: Double)

data class IntentContext(
    val timers: List<CookingTimer>,
    val recipes: List<Recipe>,
    val recipeWaiting: Boolean = false,
    val activeRecipe: Boolean = false,
    val recipeReplies: List<String> = emptyList(),
    val awaitingConfirm: Boolean = false,
    val lastTimerId: Long? = null,
    val lastIntent: IntentKind? = null,
    val addressed: Boolean = true,
)

enum class ArgumentSlot { DURATION, TIMER, RECIPE, NEW_TIMER_NAME }

data class Interpretation(
    val command: Command? = null,
    val question: String? = null,
    val reason: String,
    val missing: ArgumentSlot? = null,
)

data class NeuralDecision(
    val result: Interpretation,
    val first: IntentScore? = null,
    val second: IntentScore? = null,
    val milliseconds: Long? = null,
    val unavailable: Boolean = false,
)

data class CommandTrace(
    val raw: String,
    val normalized: String,
    val mode: IntentMode,
    val classic: Command? = null,
    val neuralReason: String? = null,
    val neural: NeuralDecision? = null,
    val outcome: String = "",
    val clarification: Boolean = false,
) {
    val route get() = when {
        clarification -> "Уточнение"
        neural != null && mode == IntentMode.HYBRID -> "Classic → BERT"
        mode == IntentMode.BERT_ONLY -> "BERT Only"
        else -> "Classic"
    }
}

enum class ModelStatus(val label: String) {
    READY("Доступна"), LOADING("Загрузка"), LOADED("В памяти"), UNAVAILABLE("Недоступна")
}

data class NeuralStatus(
    val status: ModelStatus = ModelStatus.READY,
    val revision: String = "",
    val bytes: Long = 0,
    val error: String? = null,
)

class NeuralClassifier(
    prototypes: List<Prototype>,
    private val calibration: Calibration,
    private val center: FloatArray,
    private val directions: Map<IntentKind, FloatArray>,
) {
    private val byKind = prototypes.groupBy(Prototype::kind)
    init {
        require(prototypes.map { it.kind }.toSet() == IntentKind.entries.toSet())
        require(prototypes.all { it.embedding.size == 312 && it.embedding.all(Float::isFinite) })
        require(center.size == 312 && center.all(Float::isFinite))
        require(directions.keys == byKind.keys && directions.values.all { it.size == 312 && it.all(Float::isFinite) })
    }

    fun decide(phrase: String, vector: FloatArray, context: IntentContext): NeuralDecision {
        require(vector.size == 312 && vector.all(Float::isFinite))
        val centered = DoubleArray(vector.size) { i -> vector[i].toDouble() - center[i] }
        val sorted = byKind.map { (kind, examples) ->
            val best = examples.map { example ->
                vector.indices.sumOf { i -> vector[i].toDouble() * example.embedding[i] }
            }.sortedDescending().take(2)
            val similarity = best.first() * 0.8 + best.average() * 0.2
            val bonus = when {
                kind == IntentKind.NEXT && context.recipeWaiting -> 0.025
                kind == IntentKind.CONFIRM && context.awaitingConfirm -> 0.025
                kind == IntentKind.REPEAT_STEP && context.activeRecipe &&
                    context.lastIntent in setOf(IntentKind.NEXT, IntentKind.REPEAT_STEP, IntentKind.RECIPE) &&
                    phrase in setOf("еще раз", "повтори", "можно еще раз") -> 0.025
                else -> 0.0
            }
            val direction = directions.getValue(kind)
            val contrast = centered.indices.sumOf { i -> centered[i] * direction[i] }
            val rank = (1 - calibration.directionWeight) * similarity + calibration.directionWeight * contrast
            IntentScore(kind, similarity, rank + bonus)
        }.sortedByDescending(IntentScore::rank)
        val first = sorted[0]
        val second = sorted[1]
        val strict = if (context.addressed) 0.0 else 0.05
        val result = when {
            first.kind == IntentKind.UNKNOWN -> Interpretation(reason = "Посторонняя речь")
            first.similarity < calibration.similarity + strict ||
                first.rank - second.rank < calibration.margin + strict / 2 ->
                Interpretation(reason = "Недостаточное сходство или малый отрыв")
            else -> NeuralArguments.resolve(first.kind, phrase, context)
        }
        return NeuralDecision(result, first, second)
    }

    companion object {
        fun load(prototypes: Sequence<String>, directions: Sequence<String>, calibration: Calibration): NeuralClassifier {
            val labeled = prototypes.map(::parseVector).map { (label, vector) -> Prototype(IntentKind.valueOf(label), vector) }.toList()
            val byLabel = directions.map(::parseVector).toMap()
            return NeuralClassifier(labeled, calibration, byLabel.getValue("CENTER"),
                byLabel.filterKeys { it != "CENTER" }.mapKeys { IntentKind.valueOf(it.key) })
        }

        private fun parseVector(row: String): Pair<String, FloatArray> {
            val (label, vector) = row.split('\t', limit = 2)
            return label to vector.split(',').map(String::toFloat).toFloatArray()
        }
    }
}

interface NeuralEngine {
    suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision
}

object NeuralArguments {
    private val negation = Regex("(?:^| )(не|нет|нельзя|никогда|ни|сказал[аи]?|говорил[аи]?|попросил[аи]?|якобы|цитата)(?= |$)")
    private val mixed = Regex(" (?:и|или|а потом|а то) (?:отмени|удали|останови|продли|добавь|убавь|сними|выключи|начни|запусти|поставь|измени|продолжи|перезапусти) ")
    private val reference = Regex("(?:^| )(его|ее|их|им|ему|ей|этот|этот таймер|этого|этому|эти|тот|последний|последнему)(?= |$)")
    private val confirms = Regex("^(?:да(?: все верно| согласен| согласна| подтверждаю)?|все верно|подтверди|подтверждаю(?: отмену(?: всех таймеров)?)?|разрешаю отменить все таймеры)$")
    private val completion = Regex("^(?:да |уже )?(?:готов[оаы]?|я готов[а]?|все готово|сделал[аи]?|сделано|все сделано|ну все|все|я закончил[аи]?|можем продолжать|можно продолжать|(?:все )?управилс[яь]|справил(?:ся|ась)|давай дальше|следующий (?:шаг|этап)|дальше|что дальше)(?: уже)?$")
    private val afterDurationName = Regex("^(?:для|на) ([а-я0-9a-z ]+)$")
    private val forName = Regex("(?:^| )для ([а-я0-9a-z ]+)$")
    private val startCue = Regex("(?:^| )(таймер[а-я]*|отсчет[а-я]*|счетчик[а-я]*|будильник[а-я]*|засек[аи]|засечь|отсчитай|отсчитать|напомни|напомнить|дай знать|подай сигнал|пропищи)(?= |$)")
    private val startRequest = Regex("^(?:(?:мне )?(?:надо|нужно|хочу|бы) )?(?:поставь|запусти|установи|заведи|засеки|отсчитай|включи|создай|добавь|начни|поставить|засечь)(?= |$)")
    private val startLead = Regex("^(?:(?:мне )?(?:надо|нужно|нужен|хочу) |(?:поставь|запусти|установи|заведи|засеки|отсчитай|включи|создай|добавь|начни|поставить|засечь) |(?:таймер|отсчет|для) )+")
    private val reporting = Regex("(?:^| )(?:[а-я]+(?:лся|лась|лись)|прошло|испекл[аио]|переварил[аио]?|щас|сегодня|вчера|через|хотя|всего|осталось)(?= |$)")
    private val repeatCue = Regex("(?:повтор|еще раз|снова|заново|ответ|реплик|сообщен|слыш|сказ|озвуч|проговор|произнес|фраз)")
    private val generic = setOf("таймер", "таймера", "таймеру", "таймере", "счетчик", "отсчет", "отсчета", "отсчету", "время", "времени")
    private val appliances = Regex("(?:^| )(духовк[ауеи]|плит[ауеы]|микроволновк[ауеи]|свет|музык[ауеи]|телевизор|вытяжк[ауеи])(?= |$)")
    private val externalAction = Regex("^(?:включи|выключи|запусти|останови|убавь|прибавь|поставь|отключи) ")
    private val timerNoun = Regex("(?:^| )(таймер[а-я]*|отсчет[а-я]*|счетчик[а-я]*)(?= |$)")
    private val noTargetWords = Regex(" (?:на|для|у|по|с|от|для моего|для моей) ([а-я0-9a-z]+)$")

    internal fun exclusion(phrase: String): String? = when {
        mixed.containsMatchIn(phrase) -> "Несколько действий в одной фразе"
        externalAction.containsMatchIn(phrase) && appliances.containsMatchIn(phrase) && !timerNoun.containsMatchIn(phrase) ->
            "Действие относится к другому устройству"
        else -> null
    }

    fun resolve(kind: IntentKind, text: String, context: IntentContext): Interpretation =
        resolve(kind, text, context, null)

    internal fun readClarification(slot: ArgumentSlot, reply: String, context: IntentContext): Clarified? {
        val phrase = Intent.clean(reply)
        if (phrase.isBlank() || negation.containsMatchIn(phrase) || exclusion(phrase) != null) return null
        return when (slot) {
            ArgumentSlot.DURATION -> {
                val words = phrase.removePrefix("на ").split(' ')
                val time = Intent.spokenDurations(words).singleOrNull()?.takeIf { it.first == 0 && it.end == words.size }
                time?.let { Clarified(seconds = it.seconds) }
            }
            ArgumentSlot.TIMER -> {
                val name = Intent.matchingTimers(phrase, context.timers).firstOrNull()
                    ?: Intent.matchingTimers(Intent.timerReplyName(phrase), context.timers).firstOrNull()
                name?.let { Clarified(name = it.name) }
            }
            ArgumentSlot.RECIPE -> {
                val name = exactName(phrase, context.recipes.map { it.name })
                name?.let { Clarified(name = it) }
            }
            ArgumentSlot.NEW_TIMER_NAME -> phrase.takeIf {
                it.split(' ').size <= 5 && !Intent.explicitCommand(it) && Intent.spokenDurations(it.split(' ')).isEmpty()
            }?.let { Clarified(name = it) }
        }
    }

    internal data class Clarified(val name: String? = null, val seconds: Long? = null) {
        fun with(reply: Clarified) = Clarified(reply.name ?: name, reply.seconds ?: seconds)
    }

    private fun exactName(phrase: String, names: List<String>): String? =
        names.distinct().singleOrNull {
            Intent.nameKey(phrase) == Intent.nameKey(it) || (Intent.nameKey(phrase) == "яйц" && Intent.nameKey(it) == "вареные яйц")
        }

    internal fun resolve(kind: IntentKind, text: String, context: IntentContext, clarified: Clarified?): Interpretation {
        val phrase = Intent.clean(text)
        if (phrase.isBlank()) return Interpretation(reason = "Пустая фраза")
        exclusion(phrase)?.let { return Interpretation(reason = it) }
        if (negation.containsMatchIn(phrase)) {
            return if (kind == IntentKind.WAIT && context.recipeWaiting) accepted(Command.Simple.WAIT)
            else Interpretation(reason = "Отрицание или косвенная речь")
        }
        if (!context.addressed && kind !in setOf(IntentKind.NEXT, IntentKind.WAIT)) {
            return Interpretation(reason = "Слово активации не распознано")
        }
        val words = phrase.split(' ')
        val seconds = Intent.spokenDurations(words)
        val time = seconds.singleOrNull()
        val duration = clarified?.seconds ?: time?.seconds
        val arguments = if (time == null) phrase else (words.take(time.first) + words.drop(time.end)).joinToString(" ")
        val action = kind.timerAction
        if (action == Command.Action.CANCEL) {
            return accepted(Command.Timer(action, clarified?.name ?: cancellationTarget(phrase, context)))
        }
        if (action != null) {
            if (action in setOf(Command.Action.ADD, Command.Action.SUBTRACT, Command.Action.SET) && duration == null) {
                return question(ArgumentSlot.DURATION,
                    if (seconds.size > 1) "Назови одну длительность." else "На сколько изменить время? Назови число и единицу времени.")
            }
            val names = matchingNames(arguments, context.timers.map { it.name })
            if (names.size > 1 && clarified?.name == null) return question(ArgumentSlot.TIMER, "Какой таймер? Назови его полностью.")
            val explicit = names.singleOrNull()
            val last = context.timers.firstOrNull { it.id == context.lastTimerId }
            val missingName = noTargetWords.find(arguments.trim())?.groupValues?.get(1)
            val name = when {
                clarified?.name != null -> clarified.name
                explicit != null -> explicit
                reference.containsMatchIn(arguments) -> last?.name ?: context.timers.singleOrNull()?.name
                missingName != null && missingName !in generic -> null
                action in setOf(Command.Action.RESET, Command.Action.SET) &&
                    !arguments.split(' ').any { it in generic } -> null
                else -> context.timers.singleOrNull()?.name
            }
            if (name == null) return question(ArgumentSlot.TIMER, "Какой таймер? Назови его.")
            return accepted(Command.Timer(action, name, duration ?: 0))
        }
        return when (kind) {
            IntentKind.START -> {
                val bareName = time != null && time.end == words.size && time.first <= 4 &&
                    !reporting.containsMatchIn(words.take(time.first).joinToString(" "))
                if (!bareName && !startCue.containsMatchIn(phrase) && !startRequest.containsMatchIn(phrase)) {
                    return Interpretation(reason = "В формулировке нет запроса на отсчёт")
                }
                if (duration == null) return question(ArgumentSlot.DURATION,
                    if (seconds.size > 1) "Назови одну длительность." else "На какое время поставить таймер?")
                val candidate = arguments.trim().removeSuffix(" на").removeSuffix(" через").removeSuffix(" в")
                val tail = time?.let { words.drop(it.end).joinToString(" ") }.orEmpty()
                val explicit = (afterDurationName.find(tail) ?: forName.find(candidate))
                    ?.groupValues?.get(1)?.takeIf { it.split(' ').size <= 5 }
                val named = matchingNames(candidate, context.timers.map { it.name } + context.recipes.map { it.name })
                if (named.size > 1 && clarified?.name == null) return question(ArgumentSlot.NEW_TIMER_NAME, "Для чего поставить таймер?")
                val bare = startLead.replace(candidate, "").trim()
                val name = clarified?.name ?: named.singleOrNull() ?: explicit
                    ?: bare.takeIf { it.length in 1..45 && it.split(' ').size <= 3 && (it != candidate || bareName) &&
                        it.split(' ').none { word -> word in generic || word in setOf("через", "на", "напомни", "знать") } }
                    ?: "Таймер"
                accepted(Command.Start(name, duration))
            }
            IntentKind.RECIPE -> {
                val candidates = context.recipes.filter {
                    matchingNames(phrase, listOf(it.name) + if (it.id == "eggs") listOf("яйца") else emptyList()).isNotEmpty()
                }
                val name = clarified?.name ?: candidates.singleOrNull()?.name
                if (name == null) question(ArgumentSlot.RECIPE, "Какой рецепт открыть?") else accepted(Command.Recipe(name))
            }
            IntentKind.NEXT -> when {
                !context.recipeWaiting -> Interpretation(reason = "Рецепт не ждёт подтверждения")
                !context.addressed && !completion.matches(phrase) && phrase !in context.recipeReplies ->
                    Interpretation(reason = "Фраза не похожа на ответ на шаг")
                else -> accepted(Command.Simple.NEXT)
            }
            IntentKind.WAIT -> if (context.recipeWaiting || context.addressed) accepted(Command.Simple.WAIT)
                else Interpretation(reason = "Нет активного диалога")
            IntentKind.CONFIRM -> if (context.awaitingConfirm && confirms.matches(phrase)) accepted(Command.Simple.CONFIRM)
                else Interpretation(reason = "Нет явного подтверждения ожидаемой команды")
            IntentKind.STOP_RECIPE, IntentKind.REPEAT_STEP -> if (context.activeRecipe) accepted(Command.Simple.valueOf(kind.name))
                else Interpretation(reason = "Нет активного рецепта")
            IntentKind.CANCEL_ALL -> if (Regex("(?:^| )(все|каждый|разом|сразу)(?= |$)").containsMatchIn(phrase) &&
                timerNoun.containsMatchIn(phrase)) accepted(Command.Simple.CANCEL_ALL)
                else Interpretation(reason = "Фраза не указывает явно на отмену всех таймеров")
            IntentKind.REPEAT -> if (repeatCue.containsMatchIn(phrase)) accepted(Command.Simple.REPEAT)
                else Interpretation(reason = "В формулировке нет просьбы повторить ответ")
            IntentKind.UNKNOWN -> Interpretation(reason = "Неизвестная команда")
            else -> accepted(Command.Simple.valueOf(kind.name))
        }
    }

    private val cancelTargetAfterNoun = Regex("(?:^| )(?:таймер|отсчет|счетчик)(?: (?:на|для|под названием))? (.+)$")
    private val cancelTargetBeforeNoun = Regex("^(.+?) (?:таймер|отсчет|счетчик)(?: |$)")
    private val cancelLead = Regex("^(?:можешь |можно |давай )?(?:отмени|отменить|отменяй|удали|убери|выключи|отключи|останови|сними|аннулируй|закрой) ")
    private fun cancellationTarget(phrase: String, context: IntentContext): String {
        val beforeNoun = cancelTargetBeforeNoun.find(phrase)?.groupValues?.get(1)
        if (beforeNoun != null && Intent.matchingTimers(beforeNoun, context.timers).isNotEmpty()) return beforeNoun
        val afterVerb = cancelLead.find(phrase)?.let { phrase.removeRange(it.range) }
        if (afterVerb in setOf("таймер", "отсчет", "счетчик")) return ""
        val target = cancelTargetAfterNoun.find(phrase)?.groupValues?.get(1) ?: afterVerb
        if (target != null && Intent.matchingTimers(target, context.timers).isNotEmpty()) return target
        val name = target?.let(Intent::timerReplyName)?.removeSuffix(" совсем")?.removeSuffix(" окончательно")
        if (name != null && !reference.matches(name) && name !in listOf("этот таймер", "этот отсчет", "этот счетчик")) return name
        if (reference.containsMatchIn(phrase)) return context.timers.firstOrNull { it.id == context.lastTimerId }?.name ?: phrase
        return beforeNoun ?: phrase
    }

    private fun matchingNames(phrase: String, names: List<String>): List<String> {
        val words = phrase.split(' ')
        val keys = words.indices.flatMap { first ->
            (1..minOf(5, words.size - first)).map { length ->
                Intent.nameKey(words.subList(first, first + length).joinToString(" "))
            }
        }.toSet()
        return names.distinct().filter { name ->
            val key = Intent.nameKey(name)
            key in keys || (key == "вареные яйц" && "яйц" in keys)
        }
    }

    private fun accepted(command: Command) = Interpretation(command, reason = "Аргументы и контекст проверены")
    private fun question(slot: ArgumentSlot, text: String) =
        Interpretation(question = text, reason = "Не хватает однозначных аргументов", missing = slot)
}

/** Vocabulary order is the upstream token ID. Input is restricted to the shared ASR normalization. */
class IntentTokenizer(tokens: List<String>, private val maxLength: Int = 64) {
    private val ids = tokens.withIndex().associate { (id, word) -> word to id.toLong() }
    private val cls = ids.getValue("[CLS]")
    private val sep = ids.getValue("[SEP]")
    private val unknown = ids.getValue("[UNK]")

    fun encode(text: String): LongArray = buildList {
        add(cls)
        for (word in Intent.normalize(text).split(' ').filter(String::isNotEmpty)) {
            addAll(splitWord(word).take(maxLength - 1 - size))
            if (size == maxLength - 1) break
        }
        add(sep)
    }.toLongArray()

    private fun splitWord(word: String): List<Long> {
        if (word.length > 100) return listOf(unknown)
        val result = mutableListOf<Long>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            while (end > start) {
                val piece = word.substring(start, end)
                val id = ids[if (start == 0) piece else "##" + piece]
                if (id != null) {
                    result += id
                    break
                }
                end--
            }
            if (start == end) return listOf(unknown)
            start = end
        }
        return result
    }
}

object IntentRouter {
    fun classic(phrase: String, context: IntentContext): Command =
        Intent.parse(phrase, context.recipeReplies, context.recipeWaiting, context.addressed, context.timers.map { it.name })

    fun fallback(phrase: String, command: Command, context: IntentContext): String? =
        NeuralArguments.exclusion(Intent.clean(phrase)) ?: fallbackForCommand(phrase, command, context)

    private fun fallbackForCommand(phrase: String, command: Command, context: IntentContext): String? = when (command) {
        Command.Simple.UNKNOWN -> "Классический движок не определил намерение"
        is Command.Timer -> if (command.action == Command.Action.CANCEL) null else {
            val matches = context.timers.count { Intent.nameKey(it.name) == Intent.nameKey(command.name) }
            when {
                matches > 1 -> "Название подходит нескольким таймерам"
                matches == 0 -> "Классический движок не нашёл целевой таймер"
                else -> null
            }
        }
        is Command.Recipe -> if (context.recipes.none { Intent.nameKey(it.name) == Intent.nameKey(command.name) ||
                (it.id == "eggs" && Intent.nameKey(command.name) == "яйц") })
            "Классический движок не нашёл рецепт" else null
        is Command.Start -> if (!Intent.explicitCommand(phrase) && !isBareTimer(phrase, command, context))
            "Длительность распознана, намерение неоднозначно" else null
        Command.Simple.NEXT -> if (!context.recipeWaiting) "Рецепт не ждёт ответа" else null
        Command.Simple.CONFIRM -> if (!context.awaitingConfirm) "Нет команды на подтверждение" else null
        Command.Simple.REPEAT_STEP, Command.Simple.STOP_RECIPE -> if (!context.activeRecipe) "Нет активного рецепта" else null
        else -> null
    }

    private fun isBareTimer(phrase: String, command: Command.Start, context: IntentContext): Boolean {
        val words = Intent.clean(phrase).split(' ')
        val time = Intent.spokenDurations(words).singleOrNull() ?: return false
        if (time.first == 0 || (time.first == 1 && words.first() == "на")) return true
        val name = Intent.nameKey(command.name)
        val known = context.timers.map { it.name } + context.recipes.map { it.name }
        val lead = words.take(time.first).dropLastWhile { it == "на" }
        return known.any { Intent.nameKey(it) == name } || (lead.size == 1 && lead.single() !in
            setOf("подожди", "погоди", "прошло", "осталось", "жди", "через", "повтори", "держи"))
    }
}
