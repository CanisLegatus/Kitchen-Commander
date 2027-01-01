package kitchen.android

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.Manifest
import kitchen.CaptureRecovery
import kitchen.CaptureEvidence
import kitchen.CaptureSpill
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.AudioRecord
import android.media.AudioRouting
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
import kitchen.SpeechVoice
import kitchen.WakeTestStatus
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import kitchen.VoiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable

class KitchenSession : Service() {
    private val app get() = application as KitchenApp
    private val core get() = app.commander
    private val power get() = getSystemService(PowerManager::class.java)
    var testOnly = false
        private set
    private var noticeStatus: String? = null
    private var lastVoiceState: VoiceState? = null
    private var lastVoiceLevelAt = 0L
    private var lastVoiceDetail: String? = null
    private var lastAppliedPitch: Float? = null
    private var firstReply = true
    private var activeSpeechVoice: SpeechVoice? = null
    private var tts: OfflineTts? = null
    private val wakeTestTimeout = Runnable {
        core.updateWakeTest(WakeTestStatus.TIMEOUT)
        if (testOnly) stopSelf()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Reply(val text: String, val urgent: Boolean, val finished: (() -> Unit)?)
    private val urgentQueue = LinkedBlockingDeque<Reply>(64)
    private val regularQueue = LinkedBlockingDeque<Reply>(64)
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
            stopRequested()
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
            if (!testOnly) app.markSessionStarted()
            core.session(!testOnly)
            app.updateNeuralSession()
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

    fun stopRequested() {
        if (!testOnly) app.markSessionStopped()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        app.handler.removeCallbacks(wakeTestTimeout)
        if (app.session === this) {
            app.session = null
            core.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            core.session(false)
            app.updateNeuralSession()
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
        if (!(if (urgent) urgentQueue else regularQueue).offer(Reply(text, urgent, finished))) {
            onMain {
                core.playbackFailed(text)
                finished?.invoke()
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        app.handler.post { if (app.session === this) block() }
    }

    private fun state(value: VoiceState, level: Float = 0f, detail: String? = null) = onMain {
        val now = SystemClock.elapsedRealtime()
        if (lastVoiceState == value && lastVoiceDetail == detail &&
            (value != VoiceState.IDLE || now - lastVoiceLevelAt < 125)) return@onMain
        lastVoiceState = value
        lastVoiceDetail = detail
        lastVoiceLevelAt = now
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
            VoiceState.RECOVERING -> notice(detail ?: "Переподключаю микрофон")
            VoiceState.PAUSED -> notice(detail ?: "Android приостановил доступ к микрофону")
            VoiceState.RESPONDING -> notice("Отвечаю, микрофон временно выключен")
            VoiceState.RECOGNIZING, VoiceState.PROCESSING -> notice("Обрабатываю команду")
            else -> Unit
        }
    }

    private suspend fun runVoice() {
        var asr: OfflineRecognizer? = null
        var stage = "Загрузка распознавания"
        try {
            asr = OfflineRecognizer(assets, OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "voice/asr/encoder.onnx", decoder = "voice/asr/decoder.onnx", joiner = "voice/asr/joiner.onnx",
            ), tokens = "voice/asr/tokens.txt", numThreads = 2, modelingUnit = "bpe",
                bpeVocab = "voice/ru-bpe.vocab",
            ), decodingMethod = "modified_beam_search", hotwordsScore = 0.6f))
            if (!testOnly) {
                say("Кухонная сессия началась. Скажи «${core.state.value.preferences.wakeLabel}».", false, null)
            }
            val recovery = CaptureRecovery()
            var source = MediaRecorder.AudioSource.VOICE_RECOGNITION
            var vad: Vad? = null
            var loadedThreshold: Float? = null
            try {
                while (scope.isActive) {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        state(VoiceState.PAUSED, detail = "Нет разрешения на микрофон. Открой настройки приложения.")
                        waitForRecovery(1_000, VoiceState.PAUSED, "Нет разрешения на микрофон. Открой настройки приложения.")
                        continue
                    }
                    val threshold = core.state.value.preferences.vad
                    if (vad == null || loadedThreshold != threshold) {
                        vad?.release()
                        vad = null
                        stage = "Загрузка детектора речи"
                        vad = Vad(assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
                            model = "voice/silero.onnx", threshold = threshold, minSilenceDuration = 0.43f,
                            minSpeechDuration = 0.12f, maxSpeechDuration = MAX_SPEECH_SECONDS.toFloat(),
                        )))
                        loadedThreshold = threshold
                    }
                    try {
                        stage = "Обработка речи"
                        vad.reset()
                        listen(asr, vad, threshold, source) { recovery.healthy() }
                    } catch (e: AudioFailure) {
                        if (!scope.isActive) break
                        val retryDelay = recovery.failed()
                        Log.w("KitchenCommander", "Microphone interrupted (source=$source, interactive=${power.isInteractive}, failures=${recovery.failures})", e)
                        onMain { core.log("Микрофон · ${e.message}. Следующая проверка через ${retryDelay / 1000.0} с.") }
                        state(if (recovery.degraded) VoiceState.PAUSED else VoiceState.RECOVERING,
                            detail = if (recovery.degraded) "Нет надёжного захвата. Проверю снова через минуту." else null)
                        source = if (source == MediaRecorder.AudioSource.MIC) MediaRecorder.AudioSource.VOICE_RECOGNITION
                            else MediaRecorder.AudioSource.MIC
                        waitForRecovery(retryDelay, if (recovery.degraded) VoiceState.PAUSED else VoiceState.RECOVERING,
                            if (recovery.degraded) "Нет надёжного захвата. Проверю снова через минуту." else null)
                    }
                }
            } finally {
                vad?.release()
            }
        } catch (e: Exception) {
            if (scope.isActive) failed(stage, e)
        } catch (e: LinkageError) {
            if (scope.isActive) failed(stage, e)
        } finally {
            asr?.release()
            tts?.release()
        }
    }

    private suspend fun waitForRecovery(ms: Long, status: VoiceState, detail: String?) {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (scope.isActive && SystemClock.elapsedRealtime() < deadline) {
            val reply = urgentQueue.poll() ?: regularQueue.poll()
            if (reply != null) {
                playReply(reply)
                state(status, detail = detail)
            } else delay(100)
        }
    }

    private suspend fun captureSuspended() = withContext(Dispatchers.Main.immediate) {
        if (app.session === this@KitchenSession) core.captureSuspended()
    }

    private suspend fun captureReady() = withContext(Dispatchers.Main.immediate) {
        if (app.session === this@KitchenSession) core.captureReady()
    }

    private fun failed(stage: String, error: Throwable) {
        Log.e("KitchenCommander", stage, error)
        onMain {
            engineFailed = true
            core.voice(VoiceState.ERROR)
            core.updateWakeTest(WakeTestStatus.UNAVAILABLE)
            core.log("$stage · ${error.message ?: error.javaClass.simpleName}")
            for (queue in listOf(urgentQueue, regularQueue)) {
                while (true) {
                    val reply = queue.poll() ?: break
                    reply.finished?.invoke()
                }
            }
            stopSelf()
        }
    }

    private val pronunciation by lazy {
        assets.open("voice/ru-ipa.tsv").bufferedReader().use { RussianSpeech(it.readText()) }
    }

    private fun loadTts(voice: SpeechVoice): OfflineTts {
        val (model, tokens) = when (voice) {
            SpeechVoice.DMITRI -> "dmitri.onnx" to "tokens.txt"
            SpeechVoice.DENIS -> "denis/denis.onnx" to "denis/tokens.txt"
        }
        return OfflineTts(
            assets,
            OfflineTtsConfig(model = OfflineTtsModelConfig(
                numThreads = 2,
                vits = OfflineTtsVitsModelConfig(
                    model = "voice/tts/$model",
                    tokens = "voice/tts/$tokens",
                    noiseScale = if (voice == SpeechVoice.DENIS) 0.5f else 0.667f,
                    noiseScaleW = if (voice == SpeechVoice.DENIS) 0.333f else 0.8f,
                ),
            ), maxNumSentences = 1),
        )
    }

    private fun ttsForReply(): OfflineTts? {
        val selected = core.state.value.preferences.speechVoice
        if (activeSpeechVoice == selected) return tts
        tts?.release()
        tts = null
        activeSpeechVoice = selected
        tts = runCatching { loadTts(selected) }.onFailure { failure ->
            onMain { core.log("Синтез речи · ${selected.label} · ${failure.message}") }
        }.getOrNull() ?: if (selected == SpeechVoice.DMITRI) null else runCatching {
            loadTts(SpeechVoice.DMITRI)
        }.onFailure { failure ->
            onMain { core.log("Синтез речи · ${SpeechVoice.DMITRI.label} · ${failure.message}") }
        }.getOrNull()
        return tts
    }

    private suspend fun playReply(reply: Reply) {
        state(VoiceState.RESPONDING)
        val played = try {
            ttsForReply()?.let { speak(it, reply.text) } == true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onMain { core.log("Воспроизведение · ${e.message}") }
            false
        } catch (e: LinkageError) {
            onMain { core.log("Воспроизведение · ${e.message}") }
            false
        }
        if (firstReply) {
            Log.i("KitchenCommander", "Session audio initialized, first response played=$played")
            firstReply = false
        }
        if (!played) {
            onMain { core.playbackFailed(reply.text) }
        }
        onMain { reply.finished?.invoke() }
        if (BuildConfig.DEBUG) Log.d("KitchenCommander", "Voice response finished")
    }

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

    private suspend fun listen(asr: OfflineRecognizer, vad: Vad, threshold: Float, source: Int, healthy: () -> Unit) {
        val recorder = openMic(source)
        val pcm = ShortArray(WINDOW)
        val floats = FloatArray(WINDOW)
        // VAD reports completed segments after the trailing silence. Keep
        // their onset until then so the wake word can use the actual pre-roll.
        val lookback = SampleHistory((MAX_SPEECH_SECONDS + 2) * RATE)
        var used = 0
        val spill = CaptureSpill(RATE * 4)
        var chunks = 0
        var recording = false
        var silenced = false
        var checkSilencedAt = 0L
        var startedRecordingAt = 0L
        var evidence = CaptureEvidence(SystemClock.elapsedRealtime())
        var captureIsReady = false
        var effectiveRoute: Int? = null
        var screenOff = false
        var loggedOffCapture = false
        val configurationChanged = AtomicBoolean(true)
        val routingListener = AudioRouting.OnRoutingChangedListener { configurationChanged.set(true) }
        val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                configurationChanged.set(true)
            }
        }
        try {
            recorder.addOnRoutingChangedListener(routingListener, app.handler)
            if (Build.VERSION.SDK_INT >= 29) {
                recorder.registerAudioRecordingCallback(mainExecutor, recordingCallback)
            }
            while (scope.isActive) {
                val reply = urgentQueue.poll() ?: regularQueue.poll()
                if (reply != null) {
                    if (recording) {
                        try {
                            audioOperation("Не удалось приостановить запись") { recorder.stop() }
                        } catch (e: AudioFailure) {
                            if (!(if (reply.urgent) urgentQueue else regularQueue).offerFirst(reply)) {
                                onMain { core.playbackFailed(reply.text); reply.finished?.invoke() }
                            }
                            throw e
                        }
                        recording = false
                    }
                    captureSuspended()
                    captureIsReady = false
                    playReply(reply)
                    delay(120)
                    vad.reset()
                    lookback.clear()
                    spill.clear()
                    used = 0
                    continue
                }
                if (core.state.value.preferences.vad != threshold && !vad.isSpeechDetected() && vad.empty() && !spill.hasPending) return
                if (!recording) {
                    audioOperation("Запись не запустилась") { recorder.startRecording() }
                    if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AudioFailure("Запись не запустилась")
                    recording = true
                    startedRecordingAt = SystemClock.elapsedRealtime()
                    evidence = CaptureEvidence(startedRecordingAt)
                    evidence.screenChanged(screenOff, startedRecordingAt)
                    captureIsReady = false
                    checkSilencedAt = 0
                    state(if (silenced) VoiceState.PAUSED else VoiceState.RECOVERING)
                }
                val changed = configurationChanged.getAndSet(false)
                if (changed || SystemClock.elapsedRealtime() >= checkSilencedAt) {
                    checkSilencedAt = SystemClock.elapsedRealtime() + 1000
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        throw AudioFailure("Разрешение на микрофон отозвано")
                    }
                    val nowOff = !power.isInteractive
                    if (screenOff != nowOff) {
                        screenOff = nowOff
                        loggedOffCapture = false
                        evidence.screenChanged(nowOff, SystemClock.elapsedRealtime())
                    }
                    val dropped = Build.VERSION.SDK_INT >= 29 && audioOperation("Не удалось проверить состояние микрофона") {
                        recorder.activeRecordingConfiguration?.isClientSilenced == true
                    }
                    val route = recorder.routedDevice?.id
                    if (silenced != dropped || effectiveRoute != route) {
                        if (silenced != dropped) {
                            val message = if (dropped) "Android приостановил микрофон." else "Android восстановил микрофон."
                            onMain { core.log(message) }
                        }
                        silenced = dropped
                        effectiveRoute = route
                        evidence.discontinuity(SystemClock.elapsedRealtime())
                        if (captureIsReady) captureSuspended()
                        captureIsReady = false
                        // A route callback cannot manufacture a successful read.
                        if (silenced) wakeReplyAt.set(0)
                        used = 0
                        vad.reset()
                        lookback.clear()
                        spill.clear()
                        state(if (silenced) VoiceState.PAUSED else VoiceState.RECOVERING)
                    }
                }
                val queued = spill.read(pcm, used, WINDOW - used)
                val count = queued?.count ?: audioOperation("Сбой чтения микрофона") {
                    recorder.read(pcm, used, WINDOW - used, AudioRecord.READ_NON_BLOCKING)
                }
                if (count < 0) throw AudioFailure("Сбой чтения ($count)")
                val capturedAt = queued?.capturedAt ?: SystemClock.elapsedRealtime()
                if (count == 0) {
                    if (!silenced && evidence.stalled(capturedAt)) {
                        throw AudioFailure("Микрофон перестал передавать звук")
                    }
                    delay(12)
                    continue
                }
                evidence.frameArrived(capturedAt)
                used += count
                if (used < WINDOW) continue
                used = 0
                if (silenced) continue

                var energy = 0f
                for (i in floats.indices) {
                    floats[i] = pcm[i] / 32768f
                    energy += floats[i] * floats[i]
                }
                if (BuildConfig.DEBUG && screenOff && !evidence.hasSignal && energy > 0f) {
                    Log.d("KitchenCommander", "Voice PCM signal available while locked")
                }
                evidence.signal(capturedAt, energy > 0f)
                if (evidence.uncertain(capturedAt)) {
                    throw AudioFailure("Нет сигнала PCM после блокировки; возможна системная блокировка")
                }
                if (evidence.healthy(capturedAt)) healthy()
                if (!captureIsReady) {
                    captureReady()
                    captureIsReady = true
                    if (BuildConfig.DEBUG) Log.d("KitchenCommander", "Voice capture resumed")
                    state(if (screenOff && !evidence.hasSignal) VoiceState.RECOVERING else VoiceState.IDLE,
                        detail = if (screenOff && !evidence.hasSignal) "Проверяю сигнал микрофона" else null)
                }
                if (screenOff && !loggedOffCapture) {
                    Log.i("KitchenCommander", "Microphone PCM frame received with screen off")
                    onMain { if (!testOnly) core.log("Получен PCM при выключенном экране; слышимость не подтверждена.") }
                    loggedOffCapture = true
                }
                lookback.append(floats)
                vad.acceptWaveform(floats)
                if (++chunks % 2 == 0) {
                    if (screenOff && !evidence.hasSignal) state(VoiceState.RECOVERING, detail = "Проверяю сигнал микрофона")
                    else state(VoiceState.IDLE, (sqrt(energy / WINDOW) * 9).coerceAtMost(1f))
                }
                while (!vad.empty()) {
                    val speech = vad.front()
                    vad.pop()
                    state(VoiceState.RECOGNIZING)
                    val speechStartSample = speech.start.toLong()
                    val elapsedSinceSpeechStarted = lookback.samplesSince(speechStartSample) * 1000 / RATE
                    val speechStartedAt = (capturedAt - elapsedSinceSpeechStarted).coerceAtLeast(startedRecordingAt)
                    val input = lookback.before(speechStartSample, PRE_ROLL) + speech.samples
                    val samples = if (speech.samples.size < RATE) input.copyOf(input.size + SHORT_ASR_TAIL) else input
                    processCapturedSpeech(asr, recorder, spill, samples, speechStartedAt)
                    if (spill.overflowed) {
                        // Never interpret a segment assembled across discarded PCM.
                        spill.lastCapturedAt?.let(evidence::frameArrived)
                        spill.clear()
                        vad.reset()
                        lookback.clear()
                        used = 0
                        onMain { core.log("Слишком долгая обработка речи; повтори команду.") }
                        break
                    }
                    if (urgentQueue.isNotEmpty() || regularQueue.isNotEmpty()) break
                    state(VoiceState.IDLE)
                }
                if (!spill.hasPending) wakeReply(vad)?.let(regularQueue::offer)
            }
        } finally {
            if (Build.VERSION.SDK_INT >= 29) runCatching { recorder.unregisterAudioRecordingCallback(recordingCallback) }
            runCatching { recorder.removeOnRoutingChangedListener(routingListener) }
            if (recording) runCatching { recorder.stop() }
            recorder.release()
            if (scope.isActive && captureIsReady) captureSuspended()
        }
    }

    private suspend fun processCapturedSpeech(
        asr: OfflineRecognizer, recorder: AudioRecord, spill: CaptureSpill,
        samples: FloatArray, speechStartedAt: Long,
    ) {
        val hints = core.state.value.recognitionHints()
        drainDuringInference(recorder, spill) {
            val stream = if (hints.isEmpty()) asr.createStream() else asr.createStream(hints.joinToString("/"))
            val text = try {
                stream.acceptWaveform(samples, RATE)
                asr.decode(stream)
                asr.getResult(stream).text
            } finally {
                stream.release()
            }
            withContext(Dispatchers.Main.immediate) {
                if (app.session === this@KitchenSession) {
                    core.voice(VoiceState.PROCESSING)
                    if (core.receivedWakeTest(text, speechStartedAt)) {
                        app.handler.removeCallbacks(wakeTestTimeout)
                        if (testOnly) stopSelf()
                    } else if (!testOnly && core.state.value.wakeTest?.active != true) {
                        val timerCount = core.state.value.timers.size
                        core.heardWithNeural(text, speechStartedAt, app.neural)
                        if (BuildConfig.DEBUG && !power.isInteractive && core.state.value.timers.size > timerCount) {
                            Log.d("KitchenCommander", "Voice command started a timer with the screen off")
                        }
                    }
                }
            }
        }
    }

    /** The caller owns the recorder. Only the child reads until joined; the main capture
     * loop is suspended while decoding and analyzing. A short in-memory spill preserves
     * speech arriving during inference, not during deliberate half-duplex playback. */
    private suspend fun drainDuringInference(recorder: AudioRecord, spill: CaptureSpill, consume: suspend () -> Unit) =
        coroutineScope {
            val reader = launch(Dispatchers.IO) {
                val temp = ShortArray(WINDOW)
                while (isActive) {
                    val count = audioOperation("Сбой чтения микрофона во время распознавания") {
                        recorder.read(temp, 0, temp.size, AudioRecord.READ_NON_BLOCKING)
                    }
                    if (count < 0) throw AudioFailure("Сбой чтения ($count)")
                    if (count == 0) delay(12)
                    else spill.append(temp, count, SystemClock.elapsedRealtime())
                }
            }
            try { consume() } finally { withContext(NonCancellable) { reader.cancelAndJoin() } }
        }

    private fun <T> audioOperation(message: String, operation: () -> T): T = try {
        operation()
    } catch (e: RuntimeException) {
        throw AudioFailure(message, e)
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
            runCatching { track?.release() }
            runCatching { audioManager.abandonAudioFocusRequest(focus) }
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
        private const val WAKE_REPLY_DELAY_MS = 600L
        private const val WAKE_LEASE_MS = 30 * 60 * 1000L
        private const val WAKE_REFRESH_MS = 20 * 60 * 1000L
    }
}
