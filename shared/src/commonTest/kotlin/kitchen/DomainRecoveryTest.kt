package kitchen

import kotlin.test.*

class DomainRecoveryTest {
    private class Clock(var ms: Long = 1000): KitchenClock {
        override fun elapsed() = ms
        override fun wall() = ms + 100_000
        override val boot = "test"
    }
    private class Store: TimerStore {
        val rows = linkedMapOf<Long, CookingTimer>()
        override fun load() = rows.values.toList()
        override fun save(timer: CookingTimer) { rows[timer.id] = timer }
        override fun delete(id: Long) { rows.remove(id) }
    }
    private class Recipes: RecipeStore {
        var row: RecipeSnapshot? = null
        override fun load() = row
        override fun save(snapshot: RecipeSnapshot?) { row = snapshot }
    }
    private class Output: KitchenOutput {
        val phrases = mutableListOf<String>()
        val delivered = mutableListOf<Long>()
        val reminders = mutableListOf<String>()
        var fail: Boolean = false
        override fun acknowledgeWake() {}
        override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) { phrases += text; finished?.invoke() }
        override fun timerFinished(timer: CookingTimer) { if (fail) error("delivery failure"); delivered += timer.id }
        override fun timerScheduleChanged(next: Long?) {}
        override fun stopSession() {}
        override fun recipeReminder(text: String) { reminders += text }
    }
    private val pasta = Recipe("pasta", "Макароны", "", listOf(
        RecipeStep("wait_confirmation", text="Готово?"),
        RecipeStep("start_timer", id="cook", name="Макароны", seconds=480,
            events=listOf(RecipeMessage(60,"Перемешай"))),
        RecipeStep("wait_timer", timerId="cook"), RecipeStep("complete"),
    ))
    @Test fun failedAlertsSurviveAndEarlierTimerIsNotDeferred() {
        val clock = Clock()
        val store = Store()
        val output = Output().apply { fail = true }
        var engine = TimerEngine(clock, store)
        var core = Commander(clock,engine,emptyList(),output,Preferences())
        val first = engine.start("A", 10); val second = engine.start("B", 10); val third = engine.start("C", 12)
        clock.ms += 10000
        core.tick()
        assertEquals(2,store.rows.values.count{it.status==TimerStatus.COMPLETED})
        assertEquals(third.deadlineMs, engine.nextDeadline())
        engine = TimerEngine(clock,store); output.fail = false
        core = Commander(clock,engine,emptyList(),output,Preferences())
        core.tick(); core.tick()
        assertEquals(listOf(first.id,second.id),output.delivered)
        assertEquals(listOf(third.id),store.rows.keys.toList())
    }
    @Test fun pauseResumeResetAndSetDoNotAdvanceCookingClockIncorrectly() {
        val clock = Clock()
        val engine = TimerEngine(clock,Store())
        val output = Output()
        val core = Commander(clock,engine,listOf(pasta),output,Preferences())
        core.startRecipe(pasta); core.dispatch(Command.Simple.NEXT)
        clock.ms += 30000; core.changeTimer(engine.active().single(),Command.Action.PAUSE)
        clock.ms += 30000; core.tick()
        assertTrue(output.reminders.isEmpty())
        core.changeTimer(engine.active().single(),Command.Action.RESUME)
        clock.ms += 29000; core.tick(); assertTrue(output.reminders.isEmpty())
        clock.ms += 1000; core.tick(); assertEquals(listOf("Перемешай"),output.reminders)
        core.changeTimer(engine.active().single(),Command.Action.RESET)
        clock.ms += 30000; core.tick(); assertEquals(1,output.reminders.size)
        core.changeTimer(engine.active().single(),Command.Action.SET,120)
        clock.ms += 30000; core.tick()
        assertEquals(listOf("Перемешай","Перемешай"),output.reminders)
    }
    @Test fun zeroOnPauseCompletesAndResetKeepsPauseExplicitly() {
        val clock=Clock(); val engine=TimerEngine(clock,Store()); val output=Output()
        val core=Commander(clock,engine,emptyList(),output,Preferences())
        val timer=engine.start("A",60)
        core.changeTimer(timer,Command.Action.PAUSE); core.changeTimer(timer,Command.Action.RESET)
        assertTrue(output.phrases.last().contains("на паузе"))
        core.changeTimer(timer,Command.Action.SUBTRACT,60)
        assertTrue(engine.active().isEmpty())
        assertEquals(listOf(timer.id),output.delivered)
    }
    @Test fun recipeRestartPreservesProgressAndSeparatesRepeatedRuns() {
        val clock=Clock(); val store=Store(); val recipes=Recipes(); var engine=TimerEngine(clock,store); val output=Output()
        var core=Commander(clock,engine,listOf(pasta),output,Preferences(),recipes)
        core.startRecipe(pasta); core.dispatch(Command.Simple.NEXT)
        val run=core.state.value.recipe!!.runId
        val old=engine.active().single()
        assertEquals(run, old.recipeRunId)
        clock.ms += 30000; engine=TimerEngine(clock,store)
        core=Commander(clock,engine,listOf(pasta),output,Preferences(),recipes); core.tick()
        assertEquals(run,core.state.value.recipe!!.runId)
        clock.ms += 30000; core.tick()
        assertEquals(listOf("Перемешай"),output.reminders)
        core.dispatch(Command.Simple.STOP_RECIPE); core.startRecipe(pasta)
        assertNotEquals(run,core.state.value.recipe!!.runId)
        assertTrue(engine.active().none{it.recipeRunId == core.state.value.recipe!!.runId})
        assertEquals(old.id,engine.active().single().id)
    }
    @Test fun refusedNextDoesNotClaimSuccess() {
        val core=Commander(Clock(),TimerEngine(Clock(),Store()),emptyList(),Output(),Preferences(intentMode=IntentMode.CLASSIC))
        core.session(true); core.heard("Коммандер, следующий шаг")
        assertTrue(core.state.value.lastCommand!!.outcome.startsWith("Отклонено"))
    }
}
