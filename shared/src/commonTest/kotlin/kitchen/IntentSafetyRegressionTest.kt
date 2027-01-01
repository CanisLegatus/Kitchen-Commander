package kitchen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IntentSafetyRegressionTest {
    private val rice = CookingTimer(1, "Рис", 180_000, 0, 180_000, 180_000, "test")
    private val context = IntentContext(listOf(rice), emptyList(), lastTimerId = 1)

    @Test fun neverSubstituteAnUnrecognizedExplicitTarget() {
        for ((kind, phrase) in listOf(
            IntentKind.ADD to "продли гречке две минуты",
            IntentKind.SUBTRACT to "убавь гречке минуту",
            IntentKind.PAUSE to "приостанови гречку",
            IntentKind.PAUSE to "приостанови бурый рис",
            IntentKind.ADD to "добавь этому таймеру гречки минуту"
        )) {
            val result = NeuralArguments.resolve(kind, phrase, context)
            assertNull(result.command, phrase)
            assertEquals(ArgumentSlot.TIMER, result.missing, phrase)
        }
        assertEquals(Command.Timer(Command.Action.ADD, "Рис", 120),
            NeuralArguments.resolve(IntentKind.ADD, "продли на две минуты", context).command)
        assertEquals(Command.Timer(Command.Action.ADD, "Рис", 60),
            NeuralArguments.resolve(IntentKind.ADD, "добавь ему минуту", context).command)
        assertEquals(Command.Timer(Command.Action.PAUSE, "Рис"),
            NeuralArguments.resolve(IntentKind.PAUSE, "приостанови рис", context).command)
    }

    @Test fun invalidDurationCannotBeSalvagedIntoATimer() {
        for (phrase in listOf("поставь рис на минус пять минут", "поставь рис на -5 минут",
            "поставь рис на сто двадцать тридцать минут", "рис на двадцать двадцать минут",
            "рис на 2 3 минуты", "рис на ноль минут", "рис на двадцать пять часов")) {
            assertEquals(Command.Simple.UNKNOWN, Intent.parse(phrase), phrase)
        }
        assertEquals(Command.Start("рис", 150), Intent.parse("рис на две с половиной минуты"))
        assertEquals(Command.Start("рис", 90), Intent.parse("рис на минуту с половиной"))
        assertEquals(Command.Start("рис", 4800), Intent.parse("рис на час и двадцать минут"))
        assertEquals(Command.Start("рис", 1500), Intent.parse("рис на двадцать пять минут"))
    }

    @Test fun rejectUnrelatedOrMixedActionsInEveryRoute() {
        for (phrase in listOf("включи свет на десять минут", "поставь рис на пять минут и отмени суп",
            "поезд остановился на полчаса", "надо успеть на курсы через пять минут",
            "поставь вместо прежнего времени двадцать секунд", "рис переварился хотя прошло всего десять минут")) {
            assertEquals(Command.Simple.UNKNOWN, IntentRouter.classic(phrase, context), phrase)
            assertNull(NeuralArguments.resolve(IntentKind.START, phrase, context).command, phrase)
        }
        assertNull(NeuralArguments.resolve(IntentKind.START, "добавь рису две минуты", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL, "продли рису две минуты", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL, "поставь рис на две минуты", context).command)
        assertEquals("рис на минус 5 минут", Intent.activation("Коммандер, рис на -5 минут"))
        assertNull(NeuralArguments.resolve(IntentKind.STOP, "что сегодня на ужин", context).command)
        assertEquals(Command.Simple.STOP, NeuralArguments.resolve(IntentKind.STOP, "заверши голосовую сессию", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.NEXT, "что на обед", context.copy(recipeWaiting = true)).command)
    }

    @Test fun contextualNaturalRecipeRepliesAreAllowedButCannotStopListening() {
        val waiting = context.copy(recipeWaiting = true, activeRecipe = true, addressed = false)
        for (phrase in listOf("Всё, управился", "всё, управилась", "я закончила", "справилась")) {
            assertEquals(Command.Simple.NEXT, IntentRouter.classic(phrase, waiting), phrase)
            assertEquals(Command.Simple.NEXT, NeuralArguments.resolve(IntentKind.NEXT, phrase, waiting).command, phrase)
            assertNull(NeuralArguments.resolve(IntentKind.STOP, phrase, waiting).command)
        }
        assertEquals(Command.Simple.REPEAT_STEP, NeuralArguments.resolve(IntentKind.REPEAT_STEP, "повтори шаг", waiting).command)
        assertNull(NeuralArguments.resolve(IntentKind.REPEAT_STEP, "готово", waiting).command)
        assertNull(NeuralArguments.resolve(IntentKind.NEXT, "не готово", waiting).command)
    }

}
