package kitchen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NeuralArgumentsTest {
    private val dumplings = timer(1, "Пельмени")
    private val rice = timer(2, "Рис")
    private val context = IntentContext(listOf(dumplings, rice), emptyList(), lastTimerId = dumplings.id)

    @Test
    fun resolvesRussianDurationsAndNamedOrRecentTimers() {
        assertEquals(Command.Timer(Command.Action.ADD, "Пельмени", 120),
            NeuralArguments.resolve(IntentKind.ADD, "Накинь пельмешкам ещё пару минут", context).command)
        assertEquals(Command.Timer(Command.Action.ADD, "Пельмени", 60),
            NeuralArguments.resolve(IntentKind.ADD, "Добавь им минутку", context).command)
        assertEquals(Command.Timer(Command.Action.SUBTRACT, "Рис", 90),
            NeuralArguments.resolve(IntentKind.SUBTRACT, "Рису убавь полторы минуты", context).command)
        assertEquals(Command.Start("Пельмени", 900),
            NeuralArguments.resolve(IntentKind.START, "Засеки четверть часа для пельменей", context).command
                ?.let { (it as Command.Start).copy(name = if (Intent.nameKey(it.name) == "пельмен") "Пельмени" else it.name) })
    }

    @Test
    fun asksBeforeActingOnMissingOrConflictingArguments() {
        assertEquals(ArgumentSlot.DURATION, NeuralArguments.resolve(IntentKind.ADD, "Накинь ещё пять", context).missing)
        assertEquals(ArgumentSlot.TIMER, NeuralArguments.resolve(IntentKind.ADD, "Продли на пять минут", context).missing)
        assertEquals(ArgumentSlot.TIMER, NeuralArguments.resolve(IntentKind.ADD, "Прибавь минуту для курицы", context).missing)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL, "Рис не отменяй", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL, "Отмени рис и выключи таймер", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.START, "Включи духовку на пять минут", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL_ALL, "Отмени таймер на рис", context).command)
    }

    @Test
    fun keepsExplicitCancellationTargetsEvenWhenNoTimerMatches() {
        val oneTimer = context.copy(timers = listOf(rice))
        assertEquals(Command.Timer(Command.Action.CANCEL, "бурый рис"),
            NeuralArguments.resolve(IntentKind.CANCEL, "Отмени таймер бурый рис", oneTimer).command)
        assertEquals(Command.Timer(Command.Action.CANCEL, "отмени его"),
            NeuralArguments.resolve(IntentKind.CANCEL, "Отмени его", oneTimer).command)
    }

    @Test
    fun distinguishesRecipeWaitFromConfirmation() {
        val cooking = context.copy(recipeWaiting = true, activeRecipe = true, addressed = false)
        assertEquals(Command.Simple.NEXT, NeuralArguments.resolve(IntentKind.NEXT, "Всё, управился", cooking).command)
        assertEquals(Command.Simple.WAIT, NeuralArguments.resolve(IntentKind.WAIT, "Я еще не закончила", cooking).command)
        assertNull(NeuralArguments.resolve(IntentKind.NEXT, "Не готово", cooking).command)
        assertNull(NeuralArguments.resolve(IntentKind.NEXT, "Готово", context).command)
        assertNull(NeuralArguments.resolve(IntentKind.CANCEL, "Отмени рис", cooking).command)
        assertNull(NeuralArguments.resolve(IntentKind.CONFIRM, "Подтверждаю", context).command)
        assertEquals(Command.Simple.CONFIRM,
            NeuralArguments.resolve(IntentKind.CONFIRM, "Подтверждаю", context.copy(awaitingConfirm = true)).command)
    }

    private fun timer(id: Long, name: String) = CookingTimer(id, name, 60_000, 0, 60_000, 60_000, "test")
}
