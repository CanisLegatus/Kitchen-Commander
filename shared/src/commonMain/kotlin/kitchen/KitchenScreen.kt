package kitchen

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kitchen.resources.Res
import kitchen.resources.add_timer
import kitchen.resources.empty_timers
import kitchen.resources.journal
import kitchen.resources.kitchen
import kitchen.resources.recipes
import kitchen.resources.settings
import kitchen.resources.start_session
import kitchen.resources.stop_session
import kitchen.resources.timer_title
import org.jetbrains.compose.resources.stringResource

data class DeviceStatus(val microphone: Boolean, val notifications: Boolean, val exact: Boolean, val battery: Boolean, val version: String)

data class KitchenActions(
    val session: () -> Unit,
    val dispatch: (Command) -> Unit,
    val startRecipe: (Recipe) -> Unit,
    val changeTimer: (CookingTimer, Command.Action) -> Unit,
    val save: (Preferences) -> Unit,
    val exactSettings: () -> Unit,
    val batterySettings: () -> Unit,
    val permissionSettings: () -> Unit,
    val formatTime: (Long) -> String,
    val testWake: (String) -> Unit,
    val cancelWake: () -> Unit,
    val previewVoice: () -> Unit,
    val testIntent: (String) -> Unit,
    val resetNeuralStats: () -> Unit,
)

private val night = darkColorScheme(
    primary = Color(0xFF83EDB1), onPrimary = Color(0xFF003921),
    primaryContainer = Color(0xFF164531), onPrimaryContainer = Color(0xFFC1FFDA),
    secondary = Color(0xFFF1C170), secondaryContainer = Color(0xFF503A1C),
    background = Color(0xFF111614), surface = Color(0xFF151B18),
    surfaceContainer = Color(0xFF1C2520), surfaceContainerHigh = Color(0xFF242F29),
    onBackground = Color(0xFFE4EBE5), onSurface = Color(0xFFE4EBE5),
    onSurfaceVariant = Color(0xFFBACAC0), outlineVariant = Color(0xFF425248),
)
private val day = lightColorScheme(
    primary = Color(0xFF14613D), onPrimary = Color.White,
    primaryContainer = Color(0xFFC2EED2), onPrimaryContainer = Color(0xFF062C1A),
    secondary = Color(0xFF805117), secondaryContainer = Color(0xFFF9DCAC),
    background = Color(0xFFF3F7F3), surface = Color(0xFFFAFCF9),
    surfaceContainer = Color(0xFFE9F0EA), surfaceContainerHigh = Color(0xFFE1ECE4),
    onBackground = Color(0xFF15211A), onSurface = Color(0xFF18221B),
    onSurfaceVariant = Color(0xFF405249), outlineVariant = Color(0xFFB9CBBE),
)

@Composable
fun KitchenScreen(state: KitchenState, recipes: List<Recipe>, device: DeviceStatus, actions: KitchenActions) {
    val dark = when (state.preferences.theme) {
        Theme.SYSTEM -> isSystemInDarkTheme()
        Theme.DARK -> true
        Theme.LIGHT -> false
    }
    MaterialTheme(colorScheme = if (dark) night else day) {
        BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            var add by rememberSaveable { mutableStateOf(false) }
            var guide by rememberSaveable { mutableStateOf(false) }
            val wide = maxWidth >= 740.dp
            val names = listOf(stringResource(Res.string.kitchen), stringResource(Res.string.recipes),
                stringResource(Res.string.journal), stringResource(Res.string.settings))
            Scaffold(containerColor = MaterialTheme.colorScheme.background, bottomBar = {
                if (!wide) NavigationBar {
                    names.forEachIndexed { index, name ->
                        NavigationBarItem(tab == index, { tab = index }, { NavMark(index) }, label = { Text(name) })
                    }
                }
            }) { padding ->
                Row(Modifier.fillMaxSize().padding(padding)) {
                    if (wide) NavigationRail {
                        names.forEachIndexed { index, name ->
                            NavigationRailItem(tab == index, { tab = index }, { NavMark(index) }, label = { Text(name) })
                        }
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                        Column(
                            Modifier.widthIn(max = 920.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            when (tab) {
                                0 -> {
                                    Text("Kitchen Commander", fontSize = 32.sp, lineHeight = 36.sp,
                                        fontWeight = FontWeight.Black, letterSpacing = (-0.9).sp)
                                    if (wide) Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                        Column(Modifier.weight(0.9f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                            SessionPanel(state, actions)
                                            state.recipe?.let { ProgressCard(it, state.timers, actions) }
                                        }
                                        Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Timers(state, actions) { add = true }
                                        }
                                    } else {
                                        SessionPanel(state, actions)
                                        Timers(state, actions) { add = true }
                                        state.recipe?.let { ProgressCard(it, state.timers, actions) }
                                    }
                                }
                                1 -> Recipes(state, recipes, actions)
                                2 -> Journal(state, actions)
                                3 -> if (guide) {
                                    VoiceGuide(state.preferences.wakeLabel) { guide = false }
                                } else SettingsPanel(state, device, actions) { guide = true }
                            }
                        }
                    }
                }
            }
            if (add) TimerDialog({ add = false }) { name, seconds ->
                actions.dispatch(Command.Start(name, seconds))
                add = false
            }
        }
    }
}

@Composable
private fun NavMark(index: Int) {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.size(21.dp)) {
        val x = size.width
        val y = size.height
        val line = 2.dp.toPx()
        fun stroke(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(x1 * x, y1 * y), Offset(x2 * x, y2 * y), line, StrokeCap.Round)
        when (index) {
            0 -> {
                drawCircle(color, x * 0.35f, style = androidx.compose.ui.graphics.drawscope.Stroke(line))
                stroke(.5f,.49f,.5f,.29f)
                stroke(.5f,.49f,.65f,.57f)
            }
            1 -> {
                stroke(.18f,.23f,.82f,.23f)
                stroke(.18f,.5f,.68f,.5f)
                stroke(.18f,.77f,.82f,.77f)
            }
            2 -> {
                stroke(.2f,.77f,.2f,.5f)
                stroke(.4f,.77f,.4f,.3f)
                stroke(.6f,.77f,.6f,.4f)
                stroke(.8f,.77f,.8f,.18f)
            }
            else -> {
                stroke(.15f,.28f,.85f,.28f)
                stroke(.15f,.7f,.85f,.7f)
                drawCircle(color, line, Offset(x * .35f, y * .28f))
                drawCircle(color, line, Offset(x * .65f, y * .7f))
            }
        }
    }
}

@Composable
private fun SessionPanel(state: KitchenState, actions: KitchenActions) {
    val colors = MaterialTheme.colorScheme
    Card(shape = RoundedCornerShape(26.dp), colors = CardDefaults.cardColors(containerColor = colors.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val active = state.voice in setOf(VoiceState.IDLE, VoiceState.COMMAND_LISTENING)
                Box(Modifier.size(9.dp).background(if (active) colors.primary else colors.secondary, CircleShape))
                Text(statusLabel(state.voice), Modifier.padding(start = 10.dp).weight(1f),
                    color = colors.onPrimaryContainer, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                MicrophoneLevel(if (active) state.level else 0f, colors.onPrimaryContainer)
            }
            IntentIndicator(state)
            Text(when {
                state.voiceFeedback.isNotBlank() -> state.voiceFeedback
                state.voice == VoiceState.COMMAND_LISTENING -> "Говори команду."
                state.lastCommand != null -> "«${state.lastCommand.raw}»"
                else -> state.phrase.ifBlank { "Скажи «${state.preferences.wakeLabel}, макароны на две минуты»" }
            }, color = colors.onPrimaryContainer, style = MaterialTheme.typography.bodyLarge)
            state.lastCommand?.let {
                Text("${it.route} → ${it.outcome}", style = MaterialTheme.typography.bodyMedium,
                    color = colors.onPrimaryContainer)
            }
            Button(actions.session, Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                Text(stringResource(if (state.session) Res.string.stop_session else Res.string.start_session))
            }
        }
    }
}

@Composable
private fun MicrophoneLevel(level: Float, color: Color) {
    val smoothed by animateFloatAsState(level, label = "mic level")
    Canvas(Modifier.size(58.dp, 27.dp).semantics { contentDescription = "Уровень микрофона" }) {
        val pattern = listOf(.29f, .59f, .92f, .73f, .45f, .28f)
        pattern.forEachIndexed { index, factor ->
            val x = (index + 1) * size.width / 7
            val height = size.height * (.12f + factor * .88f * smoothed)
            drawLine(color, Offset(x, (size.height - height) / 2), Offset(x, (size.height + height) / 2), 3.dp.toPx(), StrokeCap.Round)
        }
    }
}

private fun statusLabel(state: VoiceState) = when (state) {
    VoiceState.OFFLINE -> "Микрофон выключен"
    VoiceState.INITIALIZING -> "Загружаю модели"
    VoiceState.IDLE -> "Слушаю слово активации"
    VoiceState.COMMAND_LISTENING -> "Слушаю команду"
    VoiceState.RECOGNIZING -> "Распознаю речь"
    VoiceState.PROCESSING -> "Обрабатываю команду"
    VoiceState.RESPONDING -> "Коммандер говорит"
    VoiceState.PAUSED -> "Микрофон на паузе"
    VoiceState.ERROR -> "Ошибка голосового движка"
    VoiceState.RECOVERING -> "Подключаю микрофон заново"
}

@Composable
private fun Timers(state: KitchenState, actions: KitchenActions, add: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.timer_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        FilledTonalButton(add, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.add_timer)) }
    }
    if (state.timers.isEmpty()) Text(stringResource(Res.string.empty_timers), color = MaterialTheme.colorScheme.onSurfaceVariant)
    state.timers.forEach { timer ->
        val remaining = timer.remaining(state.now)
        val paused = timer.status == TimerStatus.PAUSED
        val colors = MaterialTheme.colorScheme
        Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(timer.name.replaceFirstChar { it.uppercaseChar() }, Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(if (paused) "Пауза" else "Идёт", color = if (paused) colors.secondary else colors.primary)
                }
                Text(clockText(remaining), color = if (paused) colors.secondary else colors.onSurface,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 43.sp, letterSpacing = (-2).sp)
                LinearProgressIndicator(
                    progress = { (remaining.toFloat() / timer.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(), color = if (paused) colors.secondary else colors.primary,
                    trackColor = colors.outlineVariant,
                )
                Row {
                    TextButton({ actions.changeTimer(timer, if (paused) Command.Action.RESUME else Command.Action.PAUSE) }) {
                        Text(if (paused) "Продолжить" else "Пауза")
                    }
                    TextButton({ actions.changeTimer(timer, Command.Action.CANCEL) }) { Text("Отменить") }
                }
            }
        }
    }
}

private fun clockText(ms: Long): String {
    val seconds = (ms + 999) / 1000
    val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (seconds >= 3600) "${seconds / 3600}:$minutes:$remainder" else "$minutes:$remainder"
}

@Composable
private fun TimerDialog(dismiss: () -> Unit, create: (String, Long) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var minutes by rememberSaveable { mutableStateOf("") }
    var seconds by rememberSaveable { mutableStateOf("") }
    val total = (minutes.toLongOrNull() ?: 0) * 60 + (seconds.toLongOrNull() ?: 0)
    AlertDialog(onDismissRequest = dismiss, title = { Text("Новый таймер") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it.take(60) }, label = { Text("Название") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f),
                    label = { Text("Минуты") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                OutlinedTextField(seconds, { seconds = it.filter(Char::isDigit).take(2) }, Modifier.weight(1f),
                    label = { Text("Секунды") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            }
        }
    }, confirmButton = {
        Button({ create(name.trim().ifBlank { "Таймер" }, total) }, enabled = total in 1..86400) { Text("Запустить") }
    }, dismissButton = { TextButton(dismiss) { Text("Назад") } })
}

@Composable
private fun Recipes(state: KitchenState, recipes: List<Recipe>, actions: KitchenActions) {
    Text(stringResource(Res.string.recipes), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
    state.recipe?.let { ProgressCard(it, state.timers, actions) }
    recipes.forEach { recipe ->
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(recipe.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(recipe.description)
                TextButton({ actions.startRecipe(recipe) }, enabled = state.recipe == null) { Text("Начать рецепт") }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun ProgressCard(progress: RecipeProgress, timers: List<CookingTimer>, actions: KitchenActions) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(progress.recipe.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("Шаг ${progress.step} из ${progress.recipe.steps.size}")
            LinearProgressIndicator(progress = { progress.step.toFloat() / progress.recipe.steps.size }, modifier = Modifier.fillMaxWidth())
            Text(progress.instruction)
            progress.nextMessage?.let { Text("Следующее напоминание · $it", style = MaterialTheme.typography.bodySmall) }
            timers.filter { it.recipeId == progress.recipe.id }.forEach { Text("Таймер · ${it.name}") }
            Row {
                if (progress.waiting) Button({ actions.dispatch(Command.Simple.NEXT) }) { Text("Готово") }
                TextButton({ actions.dispatch(Command.Simple.STOP_RECIPE) }) { Text("Отменить рецепт") }
            }
        }
    }
}

@Composable
private fun Journal(state: KitchenState, actions: KitchenActions) {
    Text(stringResource(Res.string.journal), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
    if (state.journal.isEmpty()) Text("После начала работы здесь появятся события.")
    state.journal.forEach {
        Text(actions.formatTime(it.at), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(it.text)
        it.trace?.let { trace -> TraceDetails(trace) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
    }
}

@Composable
private fun SettingsPanel(state: KitchenState, device: DeviceStatus, actions: KitchenActions, openGuide: () -> Unit) {
    val value = state.preferences
    Text(stringResource(Res.string.settings), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
    FilledTonalButton(openGuide) { Text("Голосовые команды") }
    WakeSettings(state, actions)
    HorizontalDivider()
    NeuralSettings(state, actions)
    HorizontalDivider()
    Text("Режим общения", fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Personality.entries.forEach {
            FilterChip(value.personality == it, { actions.save(value.copy(personality = it)) },
                label = { Text(if (it == Personality.COMMANDER) "Commander" else "Classic") })
        }
    }
    Text("Громкость · ${(value.volume * 100).toInt()}%")
    Slider(value.volume, { actions.save(value.copy(volume = it)) })
    Text("Скорость речи · ${(value.speed * 100).toInt()}%")
    Slider(value.speed, { actions.save(value.copy(speed = it)) }, valueRange = Preferences.speedRange, steps = 21)
    Text("Тембр · высота голоса ${(value.pitch * 100).toInt()}%")
    Slider(value.pitch, { actions.save(value.copy(pitch = it)) }, valueRange = Preferences.pitchRange, steps = 9)
    Text("Голос", fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpeechVoice.entries.forEach { voice ->
            FilterChip(value.speechVoice == voice, { actions.save(value.copy(speechVoice = voice)) },
                label = { Text(voice.label) })
        }
    }
    if (state.session) TextButton(actions.previewVoice) { Text("Послушать голос") }
    Text("Чувствительность микрофона · ${((1f - value.vad) * 100).toInt()}%")
    Slider(1f - value.vad, { actions.save(value.copy(vad = 1f - it)) }, valueRange = 0.3f..0.65f)
    Text("Тема", fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Theme.entries.forEach {
            val title = when (it) { Theme.SYSTEM -> "Системная"; Theme.LIGHT -> "Светлая"; Theme.DARK -> "Тёмная" }
            FilterChip(value.theme == it, { actions.save(value.copy(theme = it)) }, label = { Text(title) })
        }
    }
    HorizontalDivider()
    Text("Диагностика", fontWeight = FontWeight.Bold)
    Text("Микрофон · ${if (device.microphone) "разрешён" else "нет доступа"}")
    Text("Уведомления · ${if (device.notifications) "включены" else "отключены"}")
    TextButton(actions.permissionSettings) { Text("Разрешения приложения") }
    Text("Точные будильники · ${if (device.exact) "разрешены" else "возможны задержки в фоне"}")
    if (!device.exact) TextButton(actions.exactSettings) { Text("Настроить будильники") }
    Text("Батарея · ${if (device.battery) "без оптимизации" else "системная оптимизация"}")
    TextButton(actions.batterySettings) {
        Text(if (device.battery) "Настройки энергопотребления" else "Разрешить фоновую работу")
    }
    Text("На HyperOS проверь, что для Kitchen Commander выбрано «Без ограничений» в настройках батареи приложения.",
        style = MaterialTheme.typography.bodySmall)
    HorizontalDivider()
    Text("Голосовые модели", fontWeight = FontWeight.Bold)
    Text("Sherpa-ONNX · Zipformer RU INT8 · Silero VAD INT8 · Piper ${value.speechVoice.label} INT8")
    Text("Версия ${device.version}", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun WakeSettings(state: KitchenState, actions: KitchenActions) {
    val value = state.preferences
    var field by rememberSaveable(value.wakePhrase) { mutableStateOf(value.wakePhrase) }
    val input = field.trim()
    val valid = input.isEmpty() || Intent.validWakePhrase(input)
    val test = state.wakeTest
    val testing = test?.active == true
    val testPhrase = input.ifBlank { Intent.DEFAULT_WAKE }
    Text("Слово активации", fontWeight = FontWeight.Bold)
    OutlinedTextField(field, { field = it.take(32) }, label = { Text("Своё слово активации") },
        placeholder = { Text(Intent.DEFAULT_WAKE) },
        supportingText = { Text(if (valid) "Одно слово или короткая фраза. Пустое поле возвращает стандартные слова."
            else "Введи до трёх слов из букв, от 2 до 32 знаков.") },
        isError = !valid, singleLine = true, enabled = !testing, modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ actions.save(value.copy(wakePhrase = input)) },
            enabled = valid && !testing && input != value.wakePhrase) { Text("Сохранить") }
        TextButton(if (testing) actions.cancelWake else ({ actions.testWake(testPhrase) }),
            enabled = testing || valid) { Text(if (testing) "Отменить" else "Проверить слово") }
    }
    if (test != null && test.phrase == testPhrase) {
        val message = when (test.status) {
            WakeTestStatus.PREPARING -> "Подключаю микрофон…"
            WakeTestStatus.LISTENING -> "Произнеси «${test.phrase}»."
            WakeTestStatus.MATCHED -> "Слово распознано · «${test.heard}»"
            WakeTestStatus.NOT_MATCHED -> if (test.heard.isBlank()) "Речь не разобрана. Попробуй ещё раз."
                else "Модель услышала «${test.heard}». Попробуй ещё раз или выбери другое слово."
            WakeTestStatus.TIMEOUT -> "За время проверки речь не распознана. Попробуй ещё раз."
            WakeTestStatus.UNAVAILABLE -> "Микрофон недоступен. Проверь разрешение приложения."
        }
        Text(message, modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
    }
}

@Composable
private fun VoiceGuide(wake: String, back: () -> Unit) {
    TextButton(back) { Text("Назад к настройкам") }
    Text("Голосовые команды", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
    Text("Начни кухонную сессию. Произнеси «$wake» с командой или скажи слово отдельно, сделай короткую паузу и продолжи в течение 12 секунд.")
    val sections = listOf(
        "Запуск таймеров" to listOf(
            "«$wake, макароны на две минуты»",
            "«Засеки тридцать секунд»",
            "«Заведи таймер для риса на минуту»",
            "«Курица на час двадцать минут»",
        ),
        "Изменение и отмена" to listOf(
            "«Добавь рису две минуты» / «Убавь рису минуту»",
            "«Измени рис на пять минут» — установить новый остаток",
            "«Поставь на паузу рис» / «Возобнови рис»",
            "«Запусти заново рис» / «Удали рис»",
            "«Отмени все таймеры» — затем ответь «Подтверждаю»",
        ),
        "Статус" to listOf("«Перечисли таймеры»", "«Сколько ещё рису?»", "«Когда будут готовы пельмешки?»"),
        "Рецепты" to listOf(
            "«Запусти рецепт пельмени» / «Готовим макароны» / «Готовим яйца»",
            "Во время рецепта можно сказать «Готово», «Дальше», «Повтори шаг» или «Останови рецепт» без активации.",
        ),
        "Сессия" to listOf("«Какие команды»", "«Повтори ответ»", "«Выключи микрофон» — таймеры продолжат отсчёт"),
    )
    sections.forEach { (title, examples) ->
        HorizontalDivider()
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        examples.forEach { Text(it) }
    }
    Text("При совпадении названий Коммандер спросит номер таймера. Для своего слова активации есть проверка в настройках.")
}

@Composable
private fun IntentIndicator(state: KitchenState) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val color = MaterialTheme.colorScheme.onPrimaryContainer
        if (state.analyzing) {
            CircularProgressIndicator(Modifier.size(16.dp), color = color, strokeWidth = 2.dp)
        } else {
            Canvas(Modifier.size(16.dp)) {
                val points = listOf(Offset(size.width * 0.18f, center.y), Offset(center.x, size.height * 0.2f),
                    Offset(center.x, size.height * 0.8f), Offset(size.width * 0.82f, center.y))
                drawLine(color, points[0], points[1], 1.dp.toPx())
                drawLine(color, points[0], points[2], 1.dp.toPx())
                drawLine(color, points[1], points[3], 1.dp.toPx())
                drawLine(color, points[2], points[3], 1.dp.toPx())
                points.forEach { drawCircle(color, 1.6.dp.toPx(), it) }
            }
        }
        Text(state.preferences.intentMode.label.uppercase(), style = MaterialTheme.typography.labelLarge, color = color)
        if (state.analyzing) {
            Text("Нейросетевой анализ", style = MaterialTheme.typography.labelMedium, color = color)
        }
    }
    if (state.preferences.intentMode == IntentMode.BERT_ONLY && state.neuralStatus.status == ModelStatus.UNAVAILABLE) {
        Text("Модель недоступна. Выбери другой режим в настройках.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NeuralSettings(state: KitchenState, actions: KitchenActions) {
    var input by rememberSaveable { mutableStateOf("") }
    Text("Интеллектуальный движок", fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IntentMode.entries.forEach { mode ->
            FilterChip(state.preferences.intentMode == mode, { actions.save(state.preferences.copy(intentMode = mode)) },
                label = { Text(mode.label, fontSize = 12.sp) })
        }
    }
    val description = when (state.preferences.intentMode) {
        IntentMode.CLASSIC -> "Распознаёт команды по словарю и шаблонам."
        IntentMode.HYBRID -> "Сначала проверяет шаблоны. BERT анализирует незнакомые и неоднозначные фразы."
        IntentMode.BERT_ONLY -> "Экспериментальный режим. BERT определяет намерение каждой принятой фразы."
    }
    Text(description, style = MaterialTheme.typography.bodySmall)
    val model = state.neuralStatus
    Text("RuBERT-tiny-turbo INT8 · ${model.status.label}", fontWeight = FontWeight.Medium)
    if (model.revision.isNotBlank()) {
        val tenthsMj = model.bytes / 100_000
        Text("Версия ${model.revision.take(12)} · ${tenthsMj / 10},${tenthsMj % 10} МБ",
            style = MaterialTheme.typography.bodySmall)
    }
    model.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    val timing = state.lastInferenceMs?.let { "$it мс" } ?: "—"
    Text("Запусков за сессию: ${state.neuralCalls} · Последний анализ: $timing")
    TextButton(actions.resetNeuralStats, enabled = state.neuralCalls > 0) { Text("Сбросить статистику") }
    OutlinedTextField(input, { input = it.take(256) }, Modifier.fillMaxWidth(), label = { Text("Проверить фразу") },
        singleLine = true)
    FilledTonalButton({ actions.testIntent(input) }, enabled = input.isNotBlank() && !state.testingPhrase) {
        Text(if (state.testingPhrase) "Анализ…" else "Сравнить движки")
    }
    state.phraseTest?.let { (classic, bert) ->
        Text("«${classic.raw}»", style = MaterialTheme.typography.bodySmall)
        Text("Classic · ${classic.classic?.let(IntentKind::of)?.label ?: "—"}")
        Text(classic.outcome, style = MaterialTheme.typography.bodySmall)
        TraceDetails(classic)
        Text("BERT · ${bert.neural?.first?.kind?.label ?: "—"}")
        Text(bert.outcome, style = MaterialTheme.typography.bodySmall)
        TraceDetails(bert)
    }
}

@Composable
private fun TraceDetails(trace: CommandTrace) {
    var expanded by rememberSaveable(trace.raw, trace.mode) { mutableStateOf(false) }
    TextButton({ expanded = !expanded }) { Text(if (expanded) "Свернуть" else "Подробности") }
    if (!expanded) return
    val neural = trace.neural
    val lines = buildList {
        add("ASR: ${trace.raw}")
        add("Нормализовано: ${trace.normalized}")
        add("Режим: ${trace.mode.label}")
        trace.classic?.let { add("Classic: ${IntentKind.of(it).label} · ${argumentsLabel(it)}") }
        trace.neuralReason?.let { add("Запуск BERT: $it") }
        neural?.first?.let { add("Первое намерение: ${it.kind.label} · ${cosineLabel(it.similarity)}") }
        neural?.second?.let { add("Второе намерение: ${it.kind.label} · ${cosineLabel(it.similarity)}") }
        neural?.result?.command?.let { add("Аргументы: ${argumentsLabel(it)}") }
        neural?.result?.reason?.let { add("Проверка: $it") }
        neural?.milliseconds?.let { add("Длительность: $it мс") }
        add("Итог: ${trace.outcome}")
    }
    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

private fun argumentsLabel(command: Command) = when (command) {
    is Command.Start -> "${command.name} · ${spokenTime(command.seconds * 1000)}"
    is Command.Timer -> command.name + if (command.seconds > 0) " · ${spokenTime(command.seconds * 1000)}" else ""
    is Command.Recipe -> command.name
    is Command.Simple -> "без аргументов"
}

private fun cosineLabel(value: Double): String {
    val scaled = (kotlin.math.abs(value).coerceAtMost(1.0) * 1000).toInt()
    val sign = if (value < 0) "−" else ""
    return "$sign${scaled / 1000},${(scaled % 1000).toString().padStart(3, '0')}"
}

private val IntentKind.label: String
    get() = when (this) {
        IntentKind.START -> "Новый таймер"
        IntentKind.ADD -> "Продление таймера"
        IntentKind.SUBTRACT -> "Сокращение таймера"
        IntentKind.SET -> "Установка времени"
        IntentKind.PAUSE -> "Пауза таймера"
        IntentKind.RESUME -> "Возобновление таймера"
        IntentKind.RESET -> "Перезапуск таймера"
        IntentKind.STATUS -> "Остаток времени"
        IntentKind.CANCEL -> "Отмена таймера"
        IntentKind.LIST -> "Список таймеров"
        IntentKind.CANCEL_ALL -> "Отмена всех таймеров"
        IntentKind.RECIPE -> "Запуск рецепта"
        IntentKind.STOP_RECIPE -> "Отмена рецепта"
        IntentKind.NEXT -> "Следующий шаг"
        IntentKind.CONFIRM -> "Подтверждение"
        IntentKind.WAIT -> "Отложить продолжение"
        IntentKind.REPEAT_STEP -> "Повтор шага"
        IntentKind.REPEAT -> "Повтор ответа"
        IntentKind.HELP -> "Справка"
        IntentKind.STOP -> "Завершение сессии"
        IntentKind.UNKNOWN -> "Неизвестно"
    }
