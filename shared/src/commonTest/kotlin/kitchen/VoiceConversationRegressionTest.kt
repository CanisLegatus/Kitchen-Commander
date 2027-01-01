package kitchen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class VoiceConversationRegressionTest {
    private class Clock : KitchenClock {
        var t = 100000L
        override fun elapsed() = t
        override fun wall() = t + 1000000
        override val boot = "voice-regression"
    }
    private class Rig(mode: IntentMode = IntentMode.HYBRID) {
        val clock = Clock()
        val replies = mutableListOf<String>()
        var finish: (() -> Unit)? = null
        val commander = Commander(clock, TimerEngine(clock, object : TimerStore {
            val rows = mutableMapOf<Long, CookingTimer>()
            override fun load() = rows.values.toList()
            override fun save(timer: CookingTimer) { rows[timer.id] = timer }
            override fun delete(id: Long) { rows.remove(id) }
        }), emptyList(), object : KitchenOutput {
            override fun acknowledgeWake() = Unit
            override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) {
                replies += text
                finish = finished
            }
            override fun timerFinished(timer: CookingTimer) = Unit
            override fun timerScheduleChanged(next: Long?) = Unit
            override fun stopSession() = Unit
        }, Preferences(intentMode = mode))
        init { commander.session(true) }
        fun heard(text: String, time: Long) { clock.t = 100000L + time; commander.heard(text) }
        fun done(time: Long) { clock.t = 100000L + time; val callback = finish; finish = null; callback?.invoke() }
    }

    @Test fun unknownSpeechDoesNotRearmForever() {
        val r = Rig()
        r.heard("Коммандер", 0)
        repeat(6) { n -> val t = 1000L + n * 12000; r.heard("", t); r.done(t+2000) }
        assertEquals(1, r.replies.size)
        r.heard("Коммандер, рис на одну минуту", 80000)
        assertEquals("рис", r.commander.state.value.timers.single().name)
    }

    @Test fun delayedAcknowledgementResumesActualCaptureWindow() {
        val r = Rig()
        r.heard("Коммандер", 0)
        r.clock.t += 700
        r.commander.captureSuspended()
        r.clock.t += 12000
        r.commander.captureReady()
        r.heard("макароны на две минуты", 13000)
        assertEquals("макароны", r.commander.state.value.timers.single().name)
    }

    @Test fun staleAcknowledgementDoesNotCrossSessions() {
        val r = Rig()
        r.heard("Коммандер", 0)
        r.commander.captureSuspended()
        r.commander.session(false)
        r.commander.session(true)
        r.commander.captureReady()
        r.heard("макароны на две минуты", 2000)
        assertTrue(r.commander.state.value.timers.isEmpty())
    }

    @Test fun declinedCancellationCannotBeConfirmedLater() {
        val r = Rig()
        r.heard("Коммандер, рис на одну минуту", 0)
        r.heard("Коммандер, отмени все таймеры", 100)
        r.done(200)
        r.heard("нет", 300)
        assertNull(r.commander.state.value.pendingQuestion)
        r.heard("Коммандер, подтверждаю", 400)
        assertEquals("рис", r.commander.state.value.timers.single().name)
    }

    @Test fun delayedConfirmationHonorsActualCapture() {
        val r = Rig()
        r.heard("Коммандер, рис на одну минуту", 0)
        r.heard("Коммандер, отмени все таймеры", 100)
        r.commander.captureSuspended()
        r.done(22000)
        r.commander.captureReady()
        r.heard("подтверждаю", 23000)
        assertTrue(r.commander.state.value.timers.isEmpty())
    }

    @Test fun offlineTouchCanConfirmOrChoose() {
        val r = Rig()
        r.commander.session(false)
        r.commander.dispatch(Command.Start("рис", 120))
        r.commander.dispatch(Command.Start("рис", 180))
        r.commander.dispatch(Command.Timer(Command.Action.CANCEL, "рис"))
        val selected = r.commander.state.value.pendingQuestion!!.choices.last().id
        r.commander.chooseQuestion(selected)
        assertEquals(120_000L, r.commander.state.value.timers.single().originalMs)
        r.commander.dispatch(Command.Simple.CANCEL_ALL)
        r.commander.replyToQuestion("подтверждаю")
        assertTrue(r.commander.state.value.timers.isEmpty())
    }

    @Test fun suspendedPromptExpiresAndCannotBeRevived() {
        val r = Rig()
        r.heard("Коммандер, рис на две минуты", 0)
        r.heard("Коммандер, отмени все таймеры", 100)
        r.commander.captureSuspended()
        r.clock.t += 61000
        r.commander.updateClock()
        assertNull(r.commander.state.value.pendingQuestion)
        r.done(61200)
        r.commander.captureReady()
        r.heard("Коммандер, подтверждаю", 61300)
        assertEquals(1, r.commander.state.value.timers.size)
    }

    @Test fun recipeWaitingNeverAuthorizesUnaddressedTimerCommands() {
        for (mode in IntentMode.entries) {
            val r = Rig(mode)
            r.commander.startRecipe(Recipe("test", "Тест", "", listOf(
                RecipeStep("wait_confirmation", text = "Скажи готово"),
                RecipeStep("complete", text = "Готово")
            )))
            val engine = object : NeuralEngine {
                override suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision {
                    return error("Unaddressed timer text must not reach classifier")
                }
            }
            val run: suspend () -> Unit = {
                r.commander.heardWithNeural("рис на две минуты", r.clock.t, engine)
                r.commander.heardWithNeural("отмени все таймеры", r.clock.t, engine)
            }
            var completed = false
            run.startCoroutine(object : Continuation<Unit> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    completed = true
                }
            })
            assertTrue(completed)
            assertTrue(r.commander.state.value.timers.isEmpty(), mode.label)
            assertTrue(r.commander.state.value.recipe!!.waiting, mode.label)
        }
    }
}
