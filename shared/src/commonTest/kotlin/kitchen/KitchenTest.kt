package kitchen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KitchenTest {
    @Test
    fun understandsEveryVoiceCommand() {
        val start = mapOf(
            "макароны на две минуты" to Command.Start("макароны", 120),
            "пельмешки — десять минут" to Command.Start("пельмешки", 600),
            "поставь таймер для риса на пятнадцать минут" to Command.Start("риса", 900),
            "засеки тридцать секунд" to Command.Start("Таймер", 30),
            "курица, один час двадцать минут" to Command.Start("курица", 4800),
            "овощи на 1 час 2 минуты 3 секунды" to Command.Start("овощи", 3723),
        )
        start.forEach { (text, command) -> assertEquals(command, Intent.parse(text), text) }
        val timer = mapOf(
            "отмени макароны" to Command.Timer(Command.Action.CANCEL, "макароны"),
            "добавь пельмешкам две минуты" to Command.Timer(Command.Action.ADD, "пельмешкам", 120),
            "убавь рису одну минуту" to Command.Timer(Command.Action.SUBTRACT, "рису", 60),
            "приостанови курицу" to Command.Timer(Command.Action.PAUSE, "курицу"),
            "продолжи курицу" to Command.Timer(Command.Action.RESUME, "курицу"),
            "перезапусти макароны" to Command.Timer(Command.Action.RESET, "макароны"),
            "сколько осталось макаронам" to Command.Timer(Command.Action.STATUS, "макаронам"),
            "когда будут готовы пельмешки" to Command.Timer(Command.Action.STATUS, "пельмешки"),
        )
        timer.forEach { (text, command) -> assertEquals(command, Intent.parse(text), text) }
        val simple = mapOf(
            "какие таймеры активны" to Command.Simple.LIST, "что у нас готовится" to Command.Simple.LIST,
            "отмени все таймеры" to Command.Simple.CANCEL_ALL, "да" to Command.Simple.CONFIRM,
            "помощь" to Command.Simple.HELP, "повтори" to Command.Simple.REPEAT,
            "закончили готовить" to Command.Simple.STOP, "готово" to Command.Simple.NEXT,
            "следующий шаг" to Command.Simple.NEXT, "повтори инструкцию" to Command.Simple.REPEAT_STEP,
            "отмени рецепт" to Command.Simple.STOP_RECIPE,
        )
        simple.forEach { (text, command) -> assertEquals(command, Intent.parse(text), text) }
        assertEquals(Command.Recipe("пельмени"), Intent.parse("готовим пельмени"))
        assertEquals("", Intent.activation("Командир!"))
        assertEquals("макароны на две минуты", Intent.activation("Коммандер, макароны на две минуты!"))
        assertEquals("пельмешки десять минут", Intent.activation("Таймер, пельмешки — десять минут!"))
        assertNull(Intent.activation("привет, командер"))
        assertEquals(Intent.nameKey("макароны"), Intent.nameKey("макаронам"))
        assertEquals(Intent.nameKey("пельмешкам"), Intent.nameKey("пельмени"))
        listOf("", "рис две", "пять", "отмени", "рыба ноль минут", "не ставь рыбу на пять минут",
            "добавь макаронам пять", "макароны 2 минуты потом").forEach {
            assertEquals(Command.Simple.UNKNOWN, Intent.parse(it), it)
        }
    }

    @Test
    fun acceptsConversationalCommandsWithoutActingOnQuotesOrNegation() {
        val clock = Clock()
        val timers = TimerEngine(clock, Store())
        val commander = Commander(clock, timers, emptyList(), Output(), Preferences())
        commander.session(true)
        commander.heard("привет товарищ командер эм поставь рис на пять минут если можно")
        commander.heard("коммандер шум поставь таймер на три минуты для овощей пожалуйста")
        assertEquals(listOf("рис", "овощей"), timers.active().map { it.name })
        assertEquals(listOf(300_000L, 180_000L), timers.active().map { it.originalMs })
        commander.heard("коммандер разговор на паузу поставь на паузу рис")
        assertEquals(TimerStatus.PAUSED, timers.active().first().status)
        listOf("не отменяй рис", "он сказал командер отмени рис", "коммандер не отмени рис",
            "коммандер он сказал отмени рис", "коммандер рис на 2 3 минуты",
            "коммандер не ставь рис на пять минут", "фоновый разговор отменить рис").forEach {
            assertEquals(Command.Simple.UNKNOWN, Intent.parse(Intent.activation(it) ?: it, activated = true), it)
        }
        assertEquals(Command.Timer(Command.Action.ADD, "рису", 120), Intent.parse("ну прибавь рису две минуты пожалуйста"))
        assertEquals(Command.Simple.LIST, Intent.parse("пожалуйста назови активные таймеры"))
        assertEquals(Command.Recipe("макароны"), Intent.parse("давай готовить макароны"))
        assertEquals(Command.Start("Таймер", 1800), Intent.parse("засеки полчаса"))
        assertEquals(Command.Start("Таймер", 90), Intent.parse("на полторы минуты"))
        assertEquals(Command.Start("рис", 3720), Intent.parse("рис на час и две минуты"))
    }

    @Test
    fun interpretsSimilarWordsAndStepRepliesOnlyWhenRecipeExpectsThem() {
        val clock = Clock()
        val timers = TimerEngine(clock, Store())
        val commander = Commander(clock, timers, emptyList(), Output(), Preferences())
        commander.session(true)
        commander.startRecipe(Recipe("test", "Тест", "", listOf(
            RecipeStep("wait_confirmation", replies = listOf("вода закипела")),
            RecipeStep("wait_confirmation"),
            RecipeStep("complete"),
        )))
        commander.heard("вода еще не закипела")
        commander.heard("он сказал готово")
        assertEquals(1, commander.state.value.recipe?.step)
        commander.heard("ага уже вода закипела")
        assertEquals(2, commander.state.value.recipe?.step)
        commander.heard("вода закипела")
        assertEquals(2, commander.state.value.recipe?.step)
        commander.heard("ага готовА")
        assertNull(commander.state.value.recipe)
        assertEquals(Command.Simple.UNKNOWN, Intent.parse("готова"))
    }

    @Test
    fun timersSurviveClockChangeProcessRestartAndReboot() {
        val clock = Clock()
        val store = Store()
        var timers = TimerEngine(clock, store)
        val pasta = timers.start("макароны", 120)
        val dumplings = timers.start("пельмешки", 600)
        assertNotEquals(pasta.id, dumplings.id)
        assertEquals(120_000 + clock.elapsed, timers.nextDeadline())
        clock.advance(20_000)
        val paused = timers.change(pasta, Command.Action.PAUSE, 0)
        assertEquals(100_000, paused.remaining(clock.elapsed))
        val added = timers.change(paused, Command.Action.ADD, 20)
        assertEquals(120_000, added.remaining(clock.elapsed))
        val decreased = timers.change(added, Command.Action.SUBTRACT, 10)
        assertEquals(110_000, decreased.remaining(clock.elapsed))
        clock.wall += 90_000
        timers = TimerEngine(clock, store)
        assertEquals(2, timers.active().size)
        assertEquals(580_000, timers.active().last().remaining(clock.elapsed))
        assertEquals(110_000, timers.active().first().remaining(clock.elapsed))
        timers.change(timers.active().first(), Command.Action.RESUME, 0)
        clock.advance(10_000)
        clock.boot = "second"
        clock.elapsed = 1_000
        timers = TimerEngine(clock, store)
        val running = timers.active().first()
        assertEquals(100_000, running.remaining(clock.elapsed))
        val reset = timers.change(running, Command.Action.RESET, 0)
        assertEquals(120_000, reset.remaining(clock.elapsed))
        clock.advance(120_000)
        assertEquals(listOf(pasta.id), timers.due().map(CookingTimer::id))
        timers.acknowledgeDelivery(pasta.id)
        assertTrue(timers.due().isEmpty())
        timers.change(timers.active().single(), Command.Action.CANCEL, 0)
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun timersWithSameDeadlineFinishIndependently() {
        val clock = Clock()
        val engine = TimerEngine(clock, Store())
        val first = engine.start("А", 5)
        val second = engine.start("Б", 5)
        clock.advance(5000)
        assertEquals(listOf(first.id, second.id), engine.due().map(CookingTimer::id))
        engine.acknowledgeDelivery(first.id)
        engine.acknowledgeDelivery(second.id)
        assertNull(engine.nextDeadline())
    }

    @Test
    fun recipeDelaysInstructionsAndWaitsForTheRightTimer() {
        val clock = Clock()
        val timers = TimerEngine(clock, Store())
        val phrases = mutableListOf<String>()
        val engine = RecipeEngine(clock, timers::start, { phrases.add(it) })
        val unrelated = timers.start("Рис", 4)
        engine.start(Recipe("pasta", "Макароны", "", listOf(
            RecipeStep("instruction", text = "Вскипяти воду"),
            RecipeStep("wait_confirmation", text = "Скажи готово"),
            RecipeStep("start_timer", id = "cook", name = "Макароны", seconds = 10,
                events = listOf(RecipeMessage(5, "Перемешай"))),
            RecipeStep("schedule_message", after = 7, text = "Проверь"),
            RecipeStep("wait_timer", timerId = "cook"),
            RecipeStep("complete"),
        )))
        assertTrue(engine.progress()!!.waiting)
        assertTrue(engine.confirm())
        assertFalse(engine.confirm())
        clock.advance(4000)
        assertEquals(unrelated.id, timers.due().single().also(engine::timerEnded).id)
        timers.acknowledgeDelivery(unrelated.id)
        assertEquals("Перемешай", engine.progress()?.nextMessage)
        engine.tick()
        assertFalse("Перемешай" in phrases)
        clock.advance(1000)
        engine.tick()
        assertTrue("Перемешай" in phrases)
        clock.advance(2000)
        engine.tick()
        assertTrue("Проверь" in phrases)
        clock.advance(3000)
        timers.due().forEach(engine::timerEnded)
        assertNull(engine.progress())
        assertTrue(phrases.last().contains("завершён"))
    }

    @Test
    fun activationFollowupAmbiguityAndCancelConfirmation() {
        val clock = Clock()
        val timers = TimerEngine(clock, Store())
        val output = Output()
        val commander = Commander(clock, timers, emptyList(), output, Preferences())
        commander.session(true)
        commander.heard("Макароны на две минуты")
        assertTrue(timers.active().isEmpty())
        commander.heard("Командир")
        commander.voice(VoiceState.IDLE)
        assertEquals(VoiceState.COMMAND_LISTENING, commander.state.value.voice)
        assertTrue(output.replies.isEmpty())
        assertEquals(1, output.wakeAcknowledgements)
        commander.heard("Макароны на две минуты")
        commander.heard("Коммандер, макароны на пять минут")
        assertEquals(2, timers.active().size)
        commander.heard("Коммандер, отмени макароны")
        assertEquals(2, timers.active().size)
        commander.heard("номер два")
        assertEquals(120_000, timers.active().single().originalMs)
        commander.heard("Коммандер, отмени все таймеры")
        assertEquals(1, timers.active().size)
        commander.heard("подтверждаю")
        assertTrue(timers.active().isEmpty())
        commander.heard("Коммандер, закончили готовить")
        assertTrue(output.stopped)
    }

    @Test
    fun cancelsNamedTimersAndKeepsListeningForAValidClarification() {
        val clock = Clock()
        val store = Store()
        val engine = TimerEngine(clock, store)
        val output = Output()
        val commander = Commander(clock, engine, emptyList(), output, Preferences(intentMode = IntentMode.CLASSIC))
        commander.session(true)
        val rice = engine.start("рис", 120)
        val pasta = engine.start("макароны", 300)
        commander.heard("Коммандер, отмени таймер на рис")
        assertEquals(listOf(pasta), store.load())
        assertEquals(pasta.deadlineMs, output.scheduled)
        assertTrue(rice.id !in commander.state.value.timers.map { it.id })

        val dumplings = engine.start("пельмени", 180)
        commander.heard("Коммандер, отмени таймер для борща")
        assertTrue(output.replies.last().contains("не найден"))
        commander.heard("не макароны")
        commander.heard("таймер для супа")
        assertEquals(listOf(pasta, dumplings), store.load())
        assertTrue(commander.state.value.lastCommand!!.clarification)
        commander.heard("Коммандер")
        commander.heard("Коммандер, да, таймер для пельменей")
        assertEquals(listOf(pasta), store.load())
        assertTrue(commander.state.value.lastCommand!!.outcome.startsWith("Выполнено"))

        commander.heard("Коммандер, отмени таймер")
        assertTrue(store.load().isEmpty())
        assertNull(output.scheduled)
    }

    @Test
    fun cancellationDoesNotSelectMatchingSuffixOrReplaceExpiredTimer() {
        val clock = Clock()
        val engine = TimerEngine(clock, Store())
        val output = Output()
        val commander = Commander(clock, engine, emptyList(), output, Preferences())
        commander.session(true)
        val rice = engine.start("рис", 120)
        engine.start("бурый рис", 1)
        commander.heard("Коммандер, отмени таймер")
        clock.advance(1200)
        commander.heard("номер два")
        assertEquals(listOf(rice), engine.active())
        assertTrue(output.replies.last().contains("уже завершён"))
        commander.heard("Коммандер, отмени таймер бурый рис")
        assertEquals(listOf(rice), engine.active())
        clock.advance(12_001)
        commander.heard("рис")
        assertEquals(listOf(rice), engine.active())
    }

    @Test
    fun aPausingSpeakerKeepsTheCommandWindowAndCanSeeMissedSpeech() {
        val clock = Clock()
        val engine = TimerEngine(clock, Store())
        val output = Output()
        val commander = Commander(clock, engine, emptyList(), output, Preferences())
        commander.session(true)

        commander.heard("Макароны на две минуты")
        assertTrue(engine.active().isEmpty())
        assertTrue(commander.state.value.voiceFeedback.contains("слово активации"))
        commander.heard("")
        assertTrue(commander.state.value.voiceFeedback.contains("Не разобрал речь"))

        val wakeStart = clock.elapsed()
        clock.advance(600)
        commander.heard("Эй, команде", speechStartedAt = wakeStart)
        assertTrue(output.replies.isEmpty())
        commander.heard("Рис на одну минуту", speechStartedAt = wakeStart + 550)
        assertEquals("рис", engine.active().single().name)

        commander.heard("Коммандер")
        clock.advance(11900)
        val commandStart = clock.elapsed()
        clock.advance(1200)
        commander.heard("Макароны на две минуты", speechStartedAt = commandStart)
        assertEquals(2, engine.active().size)
        assertTrue(commander.state.value.voiceFeedback.isEmpty())

        commander.playbackFailed("Макароны запущены.")
        assertTrue(commander.state.value.voiceFeedback.contains("Макароны запущены"))
    }

    @Test
    fun customActivationUsesTheSameMatcherAsTheMicrophoneTest() {
        val clock = Clock()
        val engine = TimerEngine(clock, Store())
        val output = Output()
        val commander = Commander(clock, engine, emptyList(), output, Preferences(wakePhrase = "Кухонный шеф"))
        commander.session(true)
        commander.heard("Коммандер, рис на минуту")
        assertTrue(engine.active().isEmpty())
        commander.prepareWakeTest("Кухонный шеф")
        commander.updateWakeTest(WakeTestStatus.LISTENING)
        assertFalse(commander.receivedWakeTest("Кухонный шеф", clock.elapsed() - 1))
        assertTrue(commander.receivedWakeTest("Куханый шеф"))
        assertEquals(WakeTestStatus.MATCHED, commander.state.value.wakeTest?.status)
        assertTrue(engine.active().isEmpty())

        commander.heard("Эй, куханый шеф, рис на минуту")
        assertEquals(60_000L, engine.active().single().originalMs)
        assertEquals("рис на минуту", Intent.activation("кАммандр, рис на минуту"))
        assertEquals("виды", Intent.activation("коммандор виды"))
        assertNull(Intent.activation("в кухне шеф", "кухонный шеф"))
        assertNull(Intent.activation("это командир кухни"))
        assertNull(Intent.activation("таймер рис на минуту", "коммандер"))
        assertFalse(Intent.validWakePhrase("слово 123"))
    }

    @Test
    fun expandedCommandsSetAnExactRemainingDurationAndAcceptMinorNameErrors() {
        val clock = Clock()
        val engine = TimerEngine(clock, Store())
        val commander = Commander(clock, engine, emptyList(), Output(), Preferences())
        commander.session(true)
        commander.heard("Коммандер, заведи таймер для риса на минуту")
        commander.heard("Коммандер, измени рис на пять минут")
        assertEquals(300_000L, engine.active().single().remaining(clock.elapsed()))
        commander.heard("Коммандер, поставь на паузу рис")
        commander.heard("Коммандер, убавь рису минуту")
        assertEquals(TimerStatus.PAUSED, engine.active().single().status)
        assertEquals(240_000L, engine.active().single().heldMs)
        commander.heard("Коммандер, возобнови рис")
        assertEquals(TimerStatus.RUNNING, engine.active().single().status)
        commander.heard("Коммандер, макароны на две минуты")
        commander.heard("Коммандер, поставь на паузу макороны")
        assertEquals(TimerStatus.PAUSED, engine.active().last().status)
        assertEquals(Command.Simple.UNKNOWN, Intent.parse("рис на ноль минуту"))
    }

    @Test
    fun completionOutputsAnUrgentAnnouncement() {
        val clock = Clock()
        val timers = TimerEngine(clock, Store())
        val output = Output()
        val commander = Commander(clock, timers, emptyList(), output, Preferences(personality = Personality.CLASSIC))
        commander.dispatch(Command.Start("рис", 10))
        clock.advance(10_000)
        commander.tick()
        assertEquals(listOf("рис"), output.completed)
        assertEquals(listOf("Рис — таймер завершён."), output.urgent)
        assertIs<Command.Start>(Intent.parse("рис одна минута"))
    }

    private class Clock : KitchenClock {
        var elapsed = 100_000L
        var wall = 3_000_000L
        override var boot = "first"
        override fun elapsed() = elapsed
        override fun wall() = wall
        fun advance(ms: Long) { elapsed += ms; wall += ms }
    }

    private class Store : TimerStore {
        private val data = linkedMapOf<Long, CookingTimer>()
        override fun load() = data.values.toList()
        override fun save(timer: CookingTimer) { data[timer.id] = timer }
        override fun delete(id: Long) { data.remove(id) }
    }

    private class Output : KitchenOutput {
        val replies = mutableListOf<String>()
        val urgent = mutableListOf<String>()
        val completed = mutableListOf<String>()
        var stopped = false
        var wakeAcknowledgements = 0
        var scheduled: Long? = null
        override fun acknowledgeWake() { wakeAcknowledgements++ }
        override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) {
            replies.add(text)
            if (urgent) this.urgent.add(text)
            finished?.invoke()
        }
        override fun timerFinished(timer: CookingTimer) { completed.add(timer.name) }
        override fun timerScheduleChanged(next: Long?) { scheduled = next }
        override fun stopSession() { stopped = true }
    }
}
