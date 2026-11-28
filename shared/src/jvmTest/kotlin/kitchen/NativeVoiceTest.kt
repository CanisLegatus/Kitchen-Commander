package kitchen

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

class NativeVoiceTest {
    @Test
    fun russianAudioReachesTypedCommandsAndTimerEvents() {
        val python = System.getenv("KC_VOICE_PYTHON")
        assumeTrue("Set KC_VOICE_PYTHON to a Python environment with sherpa-onnx 2.0.3", !python.isNullOrBlank())
        val current = Path.of("").toAbsolutePath()
        val root = if (Files.exists(current.resolve("scripts/smoke-voice.py"))) current else current.parent
        val voice = root.resolve(".cache/voice")
        val pronunciation = RussianSpeech(Files.readString(root.resolve("app/src/main/assets/voice/ru-ipa.tsv")))
        val expected = linkedMapOf(
            "Коммандер, макароны на две минуты!" to Command.Start("макароны", 120),
            "Таймер, пельмени на десять минут!" to Command.Start("пельмени", 600),
            "Коммандер, закончили готовить!" to Command.Simple.STOP,
        )
        val wakeOnly = "Коммандер!"
        val customWake = "Макароны"
        val customAudio = "$customWake!"
        val recipeReply = "Готова!"
        val audioPhrases = expected.keys + listOf(wakeOnly, customAudio, recipeReply)
        val process = ProcessBuilder(python, root.resolve("scripts/smoke-voice.py").toString(), voice.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process.outputStream.bufferedWriter().use {
            it.write(Json.encodeToString(audioPhrases.associateWith(pronunciation::phonemes)))
        }
        val report = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), report)
        Files.writeString(voice.resolve("smoke-report.json"), report)
        val data = Json.parseToJsonElement(report).jsonObject
        assertTrue(data.getValue("upstream").jsonArray.size >= 2)
        val commands = data.getValue("commands").jsonArray
        assertEquals(audioPhrases.size, commands.size)
        commands.forEach { entry ->
            val item = entry.jsonObject
            val phrase = item.getValue("phrase").jsonPrimitive.content
            val transcript = item.getValue("transcript").jsonPrimitive.content
            when (phrase) {
                wakeOnly -> assertEquals("", Intent.activation(transcript), transcript)
                customAudio -> assertEquals("", Intent.activation(transcript, customWake), transcript)
                recipeReply -> {
                    assertEquals("denis", item.getValue("voice").jsonPrimitive.content)
                    assertEquals(Command.Simple.NEXT, Intent.parse(transcript, awaitingRecipe = true), transcript)
                }
                else -> assertEquals(expected[phrase], Intent.activation(transcript)?.let { Intent.parse(it) }, transcript)
            }
        }

        var now = 1000L
        val clock = object : KitchenClock {
            override fun elapsed() = now
            override fun wall() = now
            override val boot = "test"
        }
        val store = object : TimerStore {
            override fun load() = emptyList<CookingTimer>()
            override fun save(timer: CookingTimer) = Unit
            override fun delete(id: Long) = Unit
        }
        val output = mutableListOf<String>()
        val completed = mutableListOf<CookingTimer>()
        var stopped = false
        var wakeAcknowledged = false
        val core = Commander(clock, TimerEngine(clock, store), emptyList(), object : KitchenOutput {
            override fun acknowledgeWake() { wakeAcknowledged = true }
            override fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) {
                output.add(text)
                finished?.invoke()
            }
            override fun timerFinished(timer: CookingTimer) { completed.add(timer) }
            override fun timerScheduleChanged(next: Long?) = Unit
            override fun stopSession() { stopped = true }
        }, Preferences())
        core.session(true)
        commands.take(2).forEach { core.heard(it.jsonObject.getValue("transcript").jsonPrimitive.content) }
        assertEquals(listOf("макароны", "пельмени"), core.state.value.timers.map { it.name })
        now += 120_000
        core.tick()
        assertEquals("макароны", completed.single().name)
        assertTrue(output.last().contains("Макароны"))
        core.prepareWakeTest(customWake)
        core.updateWakeTest(WakeTestStatus.LISTENING)
        assertTrue(core.receivedWakeTest(commands[4].jsonObject.getValue("transcript").jsonPrimitive.content))
        assertEquals(WakeTestStatus.MATCHED, core.state.value.wakeTest?.status)
        core.heard(commands[3].jsonObject.getValue("transcript").jsonPrimitive.content)
        core.voice(VoiceState.IDLE)
        assertEquals(VoiceState.COMMAND_LISTENING, core.state.value.voice)
        assertTrue(wakeAcknowledged)
        core.startRecipe(Recipe("test", "Тест", "", listOf(
            RecipeStep("wait_confirmation", text = "Скажи готово"),
            RecipeStep("complete", text = "Рецепт завершён"),
        )))
        assertTrue(core.state.value.recipe?.waiting == true)
        core.heard(commands.last().jsonObject.getValue("transcript").jsonPrimitive.content)
        assertEquals(null, core.state.value.recipe)
        core.heard(commands[2].jsonObject.getValue("transcript").jsonPrimitive.content)
        assertTrue(stopped)
    }
}
