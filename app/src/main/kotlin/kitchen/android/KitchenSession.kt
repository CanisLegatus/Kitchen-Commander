package kitchen.android

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kitchen.RussianSpeech
import kitchen.WakeTestStatus
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import kitchen.VoiceState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class KitchenSession : Service() {
    private val app get() = application as KitchenApp
    private val core get() = app.commander
    private val power get() = getSystemService(PowerManager::class.java)
    var testOnly = false
        private set
    private var noticeStatus: String? = null
    private var lastAppliedPitch: Float? = null
    private val wakeTestTimeout = Runnable {
        core.updateWakeTest(WakeTestStatus.TIMEOUT)
        if (testOnly) stopSelf()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Reply(val text: String, val urgent: Boolean, val finished: (() -> Unit)?)
    private val urgentQueue = LinkedBlockingDeque<Reply>()
    private val regularQueue = LinkedBlockingDeque<Reply>()
    private val lostFocus = AtomicBoolean(false)
    private val wakeReplyAt = AtomicLong(0)
    private var wake: PowerManager.WakeLock? = null
    private var engineFailed = false
    private val renewWakeLock = object : Runnable {
        override fun run() {
            wake?.acquire(WAKE_LEASE_MS)
            app.handler.postDelayed(this, WAKE_REFRESH_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val testPhrase = intent?.getStringExtra(TEST_PHRASE)
        if (app.session === this) {
            if (testPhrase != null) requestWakeTest(testPhrase)
            return START_NOT_STICKY
        }
        testOnly = testPhrase != null
        try {
            val notice = app.sessionNotice(testOnly)
            if (Build.VERSION.SDK_INT >= 30) {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    if (testOnly) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                startForeground(KitchenApp.SESSION_NOTICE_ID, notice, types)
            } else startForeground(KitchenApp.SESSION_NOTICE_ID, notice)
            app.session = this
            core.session(!testOnly)
            if (testPhrase != null) {
                core.voice(VoiceState.INITIALIZING)
                requestWakeTest(testPhrase)
            }
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:session").apply {
                setReferenceCounted(false)
            }
            renewWakeLock.run()
            scope.launch { runVoice() }
        } catch (e: RuntimeException) {
            core.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            core.log("Запуск сессии · ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        app.handler.removeCallbacks(wakeTestTimeout)
        if (app.session === this) {
            app.session = null
            core.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            core.session(false)
            if (engineFailed) core.voice(VoiceState.ERROR)
        }
        app.handler.removeCallbacks(renewWakeLock)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    fun requestWakeTest(phrase: String) {
        wakeReplyAt.set(0)
        core.prepareWakeTest(phrase)
        app.handler.removeCallbacks(wakeTestTimeout)
        app.handler.postDelayed(wakeTestTimeout, 60000)
    }

    fun cancelWakeTest() {
        app.handler.removeCallbacks(wakeTestTimeout)
        core.cancelWakeTest()
        if (testOnly) stopSelf()
    }

    fun refreshNotice() {
        app.updateSessionNotice(testOnly, noticeStatus)
    }

    private fun notice(status: String?) {
        if (noticeStatus != status) {
            noticeStatus = status
            refreshNotice()
        }
    }

    fun acknowledgeWake() {
        wakeReplyAt.set(SystemClock.elapsedRealtime() + WAKE_REPLY_DELAY_MS)
    }

    fun say(text: String, urgent: Boolean, finished: (() -> Unit)?) {
        wakeReplyAt.set(0)
        (if (urgent) urgentQueue else regularQueue).offer(Reply(text, urgent, finished))
    }

    private fun onMain(block: () -> Unit) {
        app.handler.post { if (app.session === this) block() }
    }

    private fun state(value: VoiceState, level: Float = 0f) = onMain {
        core.voice(value, level)
        when (value) {
            VoiceState.IDLE -> {
                notice(null)
                if (core.state.value.wakeTest?.status == WakeTestStatus.PREPARING) {
                    core.updateWakeTest(WakeTestStatus.LISTENING)
                    app.handler.removeCallbacks(wakeTestTimeout)
                    app.handler.postDelayed(wakeTestTimeout, 15000)
                }
            }
            VoiceState.RECOVERING -> notice("Переподключаю микрофон")
            VoiceState.PAUSED -> notice("Android приостановил доступ к микрофону")
            else -> Unit
        }
    }

    private suspend fun runVoice() {
        var asr: OfflineRecognizer? = null
        var tts: OfflineTts? = null
        try {
            asr = OfflineRecognizer(assets, OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "voice/asr/encoder.onnx", decoder = "voice/asr/decoder.onnx", joiner = "voice/asr/joiner.onnx",
                ), tokens = "voice/asr/tokens.txt", numThreads = 2,
            )))
            if (!testOnly) {
                tts = runCatching { loadTts() }.onFailure { failure ->
                    onMain { core.log("Синтез речи · ${failure.message}") }
                }.getOrNull()
                say("Кухонная сессия началась. Скажи «${core.state.value.preferences.wakeLabel}».", false, null)
            }
            var failures = 0
            while (scope.isActive) {
                val threshold = core.state.value.preferences.vad
                val vad = Vad(assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
                    model = "voice/silero.onnx", threshold = threshold, minSilenceDuration = 0.43f,
                    minSpeechDuration = 0.12f, maxSpeechDuration = MAX_SPEECH_SECONDS.toFloat(),
                )))
                try {
                    val source = if (failures == 0) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.MIC
                    listen(asr, vad, tts, threshold, source) { failures = 0 }
                } catch (e: AudioFailure) {
                    if (!scope.isActive) break
                    if (++failures >= 5) throw e
                    state(VoiceState.RECOVERING)
                    onMain { core.log("Микрофон · ${e.message}. Повторное подключение.") }
                    delay(500L * failures)
                } finally {
                    vad.release()
                }
            }
        } catch (e: Exception) {
            if (scope.isActive) failed(e)
        } catch (e: LinkageError) {
            if (scope.isActive) failed(e)
        } finally {
            asr?.release()
            tts?.release()
        }
    }

    private fun failed(error: Throwable) {
        onMain {
            engineFailed = true
            core.voice(VoiceState.ERROR)
            core.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            core.log("Голосовой движок · ${error.message ?: error.javaClass.simpleName}")
            for (queue in listOf(urgentQueue, regularQueue)) {
                while (true) {
                    val reply = queue.poll() ?: break
                    if (reply.urgent) app.beep()
                    reply.finished?.invoke()
                }
            }
            stopSelf()
        }
    }

    private val pronunciation by lazy {
        assets.open("voice/ru-ipa.tsv").bufferedReader().use { RussianSpeech(it.readText()) }
    }

    private fun loadTts() = OfflineTts(
        assets,
        OfflineTtsConfig(model = OfflineTtsModelConfig(
            numThreads = 2,
            vits = OfflineTtsVitsModelConfig(
                model = "voice/tts/dmitri.onnx",
                tokens = "voice/tts/tokens.txt",
            ),
        ), maxNumSentences = 1),
    )

    @SuppressLint("MissingPermission")
    private fun openMic(source: Int): AudioRecord {
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw AudioFailure("Формат записи недоступен ($minimum)")
        val recorder = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 2, RATE * Short.SIZE_BYTES))
        } catch (e: RuntimeException) {
            throw AudioFailure("Не удалось открыть микрофон", e)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw AudioFailure("Микрофон не инициализировался")
        }
        return recorder
    }

    private suspend fun listen(asr: OfflineRecognizer, vad: Vad, tts: OfflineTts?, threshold: Float, source: Int, healthy: () -> Unit) {
        val recorder = openMic(source)
        val pcm = ShortArray(WINDOW)
        val floats = FloatArray(WINDOW)
        // VAD reports completed segments after the trailing silence. Keep
        // their onset until then so the wake word can use the actual pre-roll.
        val lookback = SampleHistory((MAX_SPEECH_SECONDS + 2) * RATE)
        var used = 0
        var chunks = 0
        var recording = false
        var silenced = false
        var firstReply = true
        var checkSilencedAt = 0L
        var startedRecordingAt = 0L
        var lastReadAt = 0L
        var screenOff = false
        var loggedOffCapture = false
        var signalSeen = false
        var lastSignalAt = 0L
        try {
            while (scope.isActive) {
                val reply = urgentQueue.poll() ?: regularQueue.poll()
                if (reply != null) {
                    if (recording) {
                        recorder.stop()
                        recording = false
                    }
                    state(VoiceState.RESPONDING)
                    val played = tts != null && speak(tts, reply.text)
                    if (firstReply) {
                        Log.i("KitchenCommander", "Session audio initialized, first response played=$played")
                        firstReply = false
                    }
                    if (!played) {
                        onMain { core.playbackFailed(reply.text) }
                        if (reply.urgent) {
                            onMain { app.beep() }
                            delay(2600)
                        }
                    }
                    onMain { reply.finished?.invoke() }
                    delay(120)
                    vad.reset()
                    lookback.clear()
                    used = 0
                    continue
                }
                if (core.state.value.preferences.vad != threshold) return
                if (!recording) {
                    recorder.startRecording()
                    if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AudioFailure("Запись не запустилась")
                    recording = true
                    startedRecordingAt = SystemClock.elapsedRealtime()
                    lastReadAt = startedRecordingAt
                    lastSignalAt = startedRecordingAt
                    signalSeen = false
                    checkSilencedAt = 0
                    state(if (silenced) VoiceState.PAUSED else VoiceState.IDLE)
                }
                if (SystemClock.elapsedRealtime() >= checkSilencedAt) {
                    checkSilencedAt = SystemClock.elapsedRealtime() + 1000
                    val nowOff = !power.isInteractive
                    if (screenOff != nowOff) {
                        screenOff = nowOff
                        loggedOffCapture = false
                        lastSignalAt = SystemClock.elapsedRealtime()
                    }
                    val dropped = Build.VERSION.SDK_INT >= 29 && recorder.activeRecordingConfiguration?.isClientSilenced == true
                    if (silenced != dropped) {
                        silenced = dropped
                        startedRecordingAt = SystemClock.elapsedRealtime()
                        lastReadAt = startedRecordingAt
                        signalSeen = false
                        lastSignalAt = startedRecordingAt
                        used = 0
                        vad.reset()
                        lookback.clear()
                        state(if (silenced) VoiceState.PAUSED else VoiceState.IDLE)
                    }
                }
                val count = recorder.read(pcm, used, WINDOW - used, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) throw AudioFailure("Сбой чтения ($count)")
                val capturedAt = SystemClock.elapsedRealtime()
                if (count == 0) {
                    if (!silenced && capturedAt - lastReadAt >= AUDIO_STALL_MS) {
                        throw AudioFailure("Микрофон перестал передавать звук")
                    }
                    delay(12)
                    continue
                }
                lastReadAt = capturedAt
                used += count
                if (used < WINDOW) continue
                used = 0
                if (silenced) continue
                if (capturedAt - startedRecordingAt >= AUDIO_STALL_MS) healthy()
                var energy = 0f
                for (i in floats.indices) {
                    floats[i] = pcm[i] / 32768f
                    energy += floats[i] * floats[i]
                }
                if (energy > 0f) {
                    lastSignalAt = capturedAt
                    signalSeen = true
                } else if (screenOff && signalSeen && capturedAt - lastSignalAt >= LOCKED_SILENCE_MS) {
                    throw AudioFailure("Микрофон начал возвращать только нули после блокировки")
                }
                if (screenOff && !loggedOffCapture) {
                    Log.i("KitchenCommander", "Microphone PCM frame received with screen off")
                    onMain { if (!testOnly) core.log("Микрофон передаёт аудиоданные при выключенном экране.") }
                    loggedOffCapture = true
                }
                lookback.append(floats)
                vad.acceptWaveform(floats)
                if (++chunks % 2 == 0) state(VoiceState.IDLE, (sqrt(energy / WINDOW) * 9).coerceAtMost(1f))
                while (!vad.empty()) {
                    val speech = vad.front()
                    vad.pop()
                    state(VoiceState.RECOGNIZING)
                    val speechStartSample = speech.start.toLong()
                    val elapsedSinceSpeechStarted = lookback.samplesSince(speechStartSample) * 1000 / RATE
                    val speechStartedAt = (capturedAt - elapsedSinceSpeechStarted).coerceAtLeast(startedRecordingAt)
                    val input = lookback.before(speechStartSample, PRE_ROLL) + speech.samples
                    val samples = if (speech.samples.size < RATE) input.copyOf(input.size + SHORT_ASR_TAIL) else input
                    val stream = asr.createStream()
                    val text = try {
                        stream.acceptWaveform(samples, RATE)
                        asr.decode(stream)
                        asr.getResult(stream).text
                    } finally {
                        stream.release()
                    }
                    val handled = CompletableDeferred<Unit>()
                    app.handler.post {
                        try {
                            if (app.session === this) {
                                core.voice(VoiceState.PROCESSING)
                                if (core.receivedWakeTest(text, speechStartedAt)) {
                                    app.handler.removeCallbacks(wakeTestTimeout)
                                    if (testOnly) stopSelf()
                                } else if (!testOnly && core.state.value.wakeTest?.active != true) {
                                    core.heard(text, speechStartedAt)
                                }
                            }
                        } finally {
                            handled.complete(Unit)
                        }
                    }
                    handled.await()
                    if (urgentQueue.isNotEmpty() || regularQueue.isNotEmpty()) break
                    state(VoiceState.IDLE)
                }
                wakeReply(vad)?.let(regularQueue::offer)
            }
        } catch (e: IllegalStateException) {
            throw AudioFailure("Аудиозахват прерван", e)
        } finally {
            if (recording) runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun wakeReply(vad: Vad): Reply? {
        val deadline = wakeReplyAt.get()
        if (deadline == 0L) return null
        if (vad.isSpeechDetected()) {
            wakeReplyAt.compareAndSet(deadline, 0)
            return null
        }
        if (SystemClock.elapsedRealtime() < deadline || !wakeReplyAt.compareAndSet(deadline, 0)) return null
        return Reply("Слушаю.", false, null)
    }

    private suspend fun speak(tts: OfflineTts, text: String): Boolean {
        val audioManager = getSystemService(AudioManager::class.java)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change -> lostFocus.set(change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) }, app.handler)
            .build()
        lostFocus.set(false)
        if (audioManager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        var track: AudioTrack? = null
        return try {
            val prefs = core.state.value.preferences
            val audio = tts.generateWithConfig(text, GenerationConfig(
                speed = prefs.speed, phonemeCodepoints = pronunciation.phonemes(text),
            ))
            if (audio.samples.isEmpty() || !scope.isActive || lostFocus.get()) return false
            val player = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(audio.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(audio.samples.size * 4).build()
            track = player
            check(player.write(audio.samples, 0, audio.samples.size, AudioTrack.WRITE_BLOCKING) == audio.samples.size)
            player.setVolume(prefs.volume)
            if (prefs.pitch != 1f) {
                runCatching { player.playbackParams = PlaybackParams().setSpeed(1f).setPitch(prefs.pitch) }
                    .onSuccess {
                        if (lastAppliedPitch != prefs.pitch) Log.i("KitchenCommander", "Voice pitch applied: ${prefs.pitch}")
                        lastAppliedPitch = prefs.pitch
                    }
                    .onFailure { onMain { core.log("Устройство отклонило высоту голоса · ${it.message}") } }
            }
            player.play()
            val deadline = SystemClock.elapsedRealtime() + 1000L * audio.samples.size / audio.sampleRate + 1000
            while (scope.isActive && !lostFocus.get() && player.playbackHeadPosition < audio.samples.size &&
                SystemClock.elapsedRealtime() < deadline) delay(24)
            !lostFocus.get() && player.playbackHeadPosition >= audio.samples.size
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onMain { core.log("Воспроизведение · ${e.message}") }
            false
        } finally {
            track?.release()
            audioManager.abandonAudioFocusRequest(focus)
        }
    }

    private class AudioFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

    private class SampleHistory(capacity: Int) {
        private val buffer = FloatArray(capacity)
        private var written = 0L
        fun append(samples: FloatArray) {
            for (sample in samples) {
                buffer[(written % buffer.size).toInt()] = sample
                written++
            }
        }
        fun samplesSince(index: Long) = written - index.coerceIn(0, written)
        fun before(end: Long, length: Int): FloatArray {
            val safeEnd = end.coerceIn(0, written)
            val start = maxOf(0L, written - buffer.size, safeEnd - length)
            return FloatArray((safeEnd - start).coerceAtLeast(0).toInt()) { buffer[((start + it) % buffer.size).toInt()] }
        }
        fun clear() { written = 0 }
    }

    companion object {
        const val TEST_PHRASE = "wakeTestPhrase"
        const val STOP = "kitchen.android.STOP_SESSION"
        private const val RATE = 16000
        private const val WINDOW = 512
        private const val PRE_ROLL = 1600
        private const val SHORT_ASR_TAIL = 1920
        private const val MAX_SPEECH_SECONDS = 12
        private const val AUDIO_STALL_MS = 2500L
        private const val LOCKED_SILENCE_MS = 8000L
        private const val WAKE_REPLY_DELAY_MS = 600L
        private const val WAKE_LEASE_MS = 30 * 60 * 1000L
        private const val WAKE_REFRESH_MS = 20 * 60 * 1000L
    }
}
