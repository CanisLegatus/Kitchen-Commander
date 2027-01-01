package kitchen

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NeuralRouterTest {
    private val root = Path.of("..")
    private val recipes = root.resolve("app/src/main/assets/recipes").listDirectoryEntries("*.json")
        .map { Json.decodeFromString<Recipe>(it.readText()) }

    @Test
    fun hybridUsesClassicFirstAndBertOnlyNeverFallsBack() = runBlocking {
        val engine = FixedEngine(IntentKind.ADD)
        val hybrid = commander(IntentMode.HYBRID)
        hybrid.heardWithNeural("Коммандер, пельмени на пять минут", 10, engine)
        assertEquals(0, engine.calls)
        hybrid.heardWithNeural("Коммандер, накинь пельмешкам ещё пару минут", 10, engine)
        assertEquals(1, engine.calls)
        assertEquals(420_000L, hybrid.state.value.timers.single().durationMs)
        assertEquals("Classic → BERT", hybrid.state.value.lastCommand?.route)

        val classic = commander(IntentMode.CLASSIC)
        classic.heardWithNeural("Коммандер, рис на одну минуту", 10, engine)
        assertEquals(1, engine.calls)
        val only = commander(IntentMode.BERT_ONLY)
        val unavailable = FixedEngine(IntentKind.START, unavailable = true)
        only.heardWithNeural("Коммандер, рис на одну минуту", 10, unavailable)
        assertEquals(1, unavailable.calls)
        assertTrue(only.state.value.timers.isEmpty())
        assertNull(only.state.value.lastCommand?.classic)
        assertTrue(only.state.value.voiceFeedback.contains("Модель BERT недоступна"))

        only.testPhrase("рис на одну минуту", FixedEngine(IntentKind.START))
        assertTrue(only.state.value.timers.isEmpty())
        assertEquals(0, only.state.value.neuralCalls)
        assertEquals(IntentKind.START, only.state.value.phraseTest?.second?.neural?.first?.kind)
    }

    @Test
    fun canClarifyTwoMissingArgumentsWithoutAnotherIntentDecision() = runBlocking {
        val core = commander(IntentMode.BERT_ONLY)
        val model = FixedEngine(IntentKind.ADD)
        core.dispatch(Command.Start("рис", 120))
        core.dispatch(Command.Start("пельмени", 120))
        core.heardWithNeural("Коммандер, накинь ещё пять", 10, model)
        assertTrue(core.state.value.lastCommand!!.outcome.startsWith("Уточнение"))
        core.heardWithNeural("пять минут", 11, model)
        assertTrue(core.state.value.lastCommand!!.outcome.contains("Какой таймер"))
        core.heardWithNeural("пельмешкам", 12, model)
        assertEquals(420_000L, core.state.value.timers.first { it.name == "пельмени" }.durationMs)
        assertEquals(1, model.calls)
    }

    /** Mandatory transcript-only gate: does not depend on downloaded inference assets. */
    @Test
    fun classicDoesNotMutateOnWrongInterpretationsInRegressionCorpus() = runBlocking {
        val samples = root.resolve("scripts/neural/evaluation.tsv").readLines()
            .filterNot { it.startsWith("#") || it.isBlank() }.flatMap { row ->
                val (label, _, heldOut) = row.split('\t')
                heldOut.split('|').map { IntentKind.valueOf(label) to it }
            }
        var correct = 0
        val engine = FixedEngine(IntentKind.UNKNOWN)
        for ((expected, phrase) in samples) {
            val core = benchmarkCommander(IntentMode.CLASSIC, expected)
            core.heardWithNeural("Коммандер $phrase", 10, engine)
            val trace = core.state.value.lastCommand ?: continue
            val action = trace.outcome.startsWith("Выполнено") || trace.outcome.startsWith("Ожидается подтверждение")
            if (!action) continue
            assertTrue(expected != IntentKind.UNKNOWN, "False action: $phrase → $trace")
            assertEquals(expected, trace.classic?.let(IntentKind::of), "Wrong action: $phrase")
            correct++
        }
        assertEquals(0, engine.calls)
        assertEquals(230, samples.size)
        // This is a hard paraphrase corpus. A safe refusal is better than a wrong mutation.
        assertTrue(correct >= 10, "Classic lost previously supported actions: $correct")
    }

    @Test
    fun matchesPythonTokenizerAndMeasuresHeldOutRoutes() = runBlocking {
        if (System.getenv("KC_NEURAL_TEST") != "1") return@runBlocking
        val modelDir = root.resolve(".cache/rubert/output")
        val assets = modelDir.resolve("assets/neural")
        val tokenizer = IntentTokenizer(assets.resolve("vocab.txt").readLines())
        for (row in modelDir.resolve("tokenizer.tsv").readLines()) {
            val (phrase, expected) = row.split('\t')
            assertContentEquals(expected.split(',').map(String::toLong).toLongArray(), tokenizer.encode(phrase), phrase)
        }
        val config = assets.resolve("model.properties").readLines()
        val classifier = NeuralClassifier.load(assets.resolve("prototypes.tsv").readLines().asSequence(),
            assets.resolve("directions.tsv").readLines().asSequence(),
            Calibration(config[2].toDouble(), config[3].toDouble(), config[4].toDouble()))
        val scenarios = modelDir.resolve("scenarios.tsv").readLines().associate { row ->
            val (phrase, values) = row.split('\t')
            phrase to values.split(',').map(String::toFloat).toFloatArray()
        }
        val scenarioEngine = object : NeuralEngine {
            override suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision {
                started()
                return classifier.decide(phrase, scenarios.getValue(phrase), context)
            }
        }
        val bert = commander(IntentMode.BERT_ONLY)
        bert.heardWithNeural("Коммандер, макароны на две минуты", 10, scenarioEngine)
        assertEquals(120_000L, bert.state.value.timers.single().durationMs)
        bert.dispatch(Command.Start("пельмени", 180))
        bert.heardWithNeural("Коммандер, накинь пельмешкам пару минут", 10, scenarioEngine)
        bert.heardWithNeural("Коммандер, добавь им минутку", 10, scenarioEngine)
        assertEquals(360_000L, bert.state.value.timers.first { it.name == "пельмени" }.durationMs)
        val waiting = benchmarkCommander(IntentMode.BERT_ONLY, IntentKind.NEXT)
        val step = waiting.state.value.recipe!!.step
        waiting.heardWithNeural("Не готово", 10, scenarioEngine)
        assertEquals(step, waiting.state.value.recipe!!.step)
        waiting.heardWithNeural("Всё, управился", 10, scenarioEngine)
        assertTrue(waiting.state.value.recipe!!.step > step)
        for (mode in IntentMode.entries) {
            val cancellation = commander(mode)
            cancellation.dispatch(Command.Start("рис", 120))
            cancellation.dispatch(Command.Start("пельмени", 180))
            cancellation.heardWithNeural("Коммандер, отмени таймер на рис", 10, scenarioEngine)
            assertEquals(listOf("пельмени"), cancellation.state.value.timers.map { it.name }, mode.label)
            cancellation.dispatch(Command.Start("рис", 180))
            cancellation.heardWithNeural("Коммандер, отмени таймер", 10, scenarioEngine)
            assertTrue(cancellation.state.value.lastCommand!!.outcome.startsWith("Уточнение"), mode.label)
            // A clarification follows the pending action. It has no embedding in scenarioEngine.
            cancellation.heardWithNeural("таймер для риса", 11, scenarioEngine)
            assertEquals(listOf("пельмени"), cancellation.state.value.timers.map { it.name }, mode.label)
            assertEquals(if (mode == IntentMode.BERT_ONLY) 2 else 0, cancellation.state.value.neuralCalls)

            cancellation.heardWithNeural("Коммандер, отмени все таймеры", 15, scenarioEngine)
            assertEquals(listOf("пельмени"), cancellation.state.value.timers.map { it.name }, mode.label)
            cancellation.heardWithNeural("подтверждаю", 16, scenarioEngine)
            assertTrue(cancellation.state.value.timers.isEmpty(), mode.label)
        }
        val directCancellation = commander(IntentMode.BERT_ONLY)
        for (phrase in listOf("отмени таймер для риса", "отмени рис", "отмени таймер пельмени")) {
            val name = if (phrase.endsWith("пельмени")) "пельмени" else "рис"
            directCancellation.dispatch(Command.Start(name, 120))
            directCancellation.heardWithNeural("Коммандер, $phrase", 10, scenarioEngine)
            assertTrue(directCancellation.state.value.timers.isEmpty(), phrase)
        }
        val samples = modelDir.resolve("held-out.tsv").readLines().map { row ->
            val (label, phrase, values) = row.split('\t')
            Sample(IntentKind.valueOf(label), phrase, values.split(',').map(String::toFloat).toFloatArray())
        }
        val report = buildString {
            for (mode in IntentMode.entries) {
                val metrics = Metrics()
                for ((kind, phrase, vector) in samples) {
                    val core = benchmarkCommander(mode, kind)
                    val engine = object : NeuralEngine {
                        override suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision {
                            started()
                            return classifier.decide(phrase, vector, context)
                        }
                    }
                    core.heardWithNeural("Коммандер $phrase", 10, engine)
                    val trace = core.state.value.lastCommand!!
                    val command = trace.neural?.result?.command ?: trace.classic.takeIf { trace.neural == null }
                    val evaluatedKind = trace.neural?.result?.command?.let(IntentKind::of)
                        ?: trace.neural?.first?.kind?.takeIf { trace.neural.result.question != null }
                        ?: command?.let(IntentKind::of) ?: IntentKind.UNKNOWN
                    val action = trace.outcome.startsWith("Выполнено") || trace.outcome.startsWith("Ожидается подтверждение")
                    if (evaluatedKind == kind) metrics.intents++
                    if (kind != IntentKind.UNKNOWN && command?.let(IntentKind::of) == kind && action) metrics.actions++
                    if (kind != IntentKind.UNKNOWN && evaluatedKind == IntentKind.UNKNOWN) metrics.missed++
                    if (kind == IntentKind.UNKNOWN && action) {
                        metrics.falseActions++
                        println("$mode false activation: «$phrase» → $command")
                    }
                    if (kind != IntentKind.UNKNOWN && command != null && IntentKind.of(command) != kind && action) {
                        metrics.wrongActions++
                    }
                    if (trace.outcome.startsWith("Уточнение") || trace.outcome.startsWith("Ожидается подтверждение")) metrics.clarifications++
                    metrics.calls += core.state.value.neuralCalls
                }
                appendLine("$mode (${samples.size}): $metrics")
                if (mode == IntentMode.BERT_ONLY) assertEquals(samples.size, metrics.calls)
                if (mode == IntentMode.CLASSIC) assertEquals(0, metrics.calls)
            }
        }
        println(report)
        assertTrue(samples.size >= 200)
    }

    private data class Sample(val kind: IntentKind, val phrase: String, val vector: FloatArray)
    private data class Metrics(var intents: Int = 0, var actions: Int = 0, var missed: Int = 0,
        var falseActions: Int = 0, var wrongActions: Int = 0, var clarifications: Int = 0, var calls: Int = 0)

    private fun benchmarkCommander(mode: IntentMode, kind: IntentKind): Commander {
        val core = commander(mode)
        listOf("рис", "пельмени", "макароны", "варёные яйца", "курица", "суп").forEach {
            core.dispatch(Command.Start(it, 180))
        }
        if (kind in setOf(IntentKind.NEXT, IntentKind.WAIT, IntentKind.STOP_RECIPE, IntentKind.REPEAT_STEP)) {
            core.startRecipe(recipes.first { it.id == "eggs" })
        }
        if (kind == IntentKind.CONFIRM) core.dispatch(Command.Simple.CANCEL_ALL)
        return core
    }

    private fun commander(mode: IntentMode): Commander {
        val clock = object : KitchenClock {
            override fun elapsed() = 10L
            override fun wall() = 10L
            override val boot = "test"
        }
        val store = object : TimerStore {
            override fun load() = emptyList<CookingTimer>()
            override fun save(timer: CookingTimer) = Unit
            override fun delete(id: Long) = Unit
        }
        val output = object : KitchenOutput {
            override fun acknowledgeWake() = Unit
            override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) { finished?.invoke() }
            override fun timerFinished(timer: CookingTimer) = Unit
            override fun timerScheduleChanged(next: Long?) = Unit
            override fun stopSession() = Unit
        }
        return Commander(clock, TimerEngine(clock, store), recipes, output, Preferences(intentMode = mode))
            .also { it.session(true) }
    }

    private class FixedEngine(private val intent: IntentKind, private val unavailable: Boolean = false) : NeuralEngine {
        var calls = 0

        override suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision {
            calls++
            if (unavailable) return NeuralDecision(Interpretation(reason = "Модель недоступна"), unavailable = true)
            started()
            return NeuralDecision(NeuralArguments.resolve(intent, phrase, context), IntentScore(intent, 0.99), milliseconds = 2)
        }
    }
}
