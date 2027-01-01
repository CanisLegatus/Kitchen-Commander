package kitchen.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import kitchen.Calibration
import kitchen.IntentContext
import kitchen.IntentTokenizer
import kitchen.Interpretation
import kitchen.ModelStatus
import kitchen.NeuralClassifier
import kitchen.NeuralDecision
import kitchen.NeuralEngine
import kitchen.NeuralStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.channels.FileChannel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource

/** Main-thread API. The mutex protects one native session through load, inference and close. */
internal class AndroidNeuralEngine(
    private val assets: AssetManager,
    private val scope: CoroutineScope,
    private val statusChanged: (NeuralStatus) -> Unit,
) : NeuralEngine {
    private val lock = Mutex()
    private val metadata = runCatching {
        assets.open("neural/model.properties").bufferedReader().use { reader ->
            val lines = reader.readLines()
            val size = assets.openFd("neural/intent.onnx").use { it.length }
            require(size == lines[1].toLong())
            NeuralStatus(revision = lines[0], bytes = size) to Calibration(lines[2].toDouble(), lines[3].toDouble(), lines[4].toDouble())
        }
    }
    private var runtime: Runtime? = null
    private var keepLoaded = false
    private var failed = false
    private var failures = 0
    private var retryAt = 0L
    private var permanentFailure = false

    private fun resetFailure() {
        failed = false
        failures = 0
        retryAt = 0L
        permanentFailure = false
    }

    fun publishStatus() {
        status(if (metadata.isSuccess) ModelStatus.READY else ModelStatus.UNAVAILABLE,
            metadata.exceptionOrNull()?.localizedMessage)
    }

    fun retain(value: Boolean) {
        if (value == keepLoaded) return
        keepLoaded = value
        resetFailure()
        scope.launch {
            lock.withLock {
                if (keepLoaded && !failed && runtime == null) load()
                if (!keepLoaded) release()
            }
        }
    }

    private fun status(value: ModelStatus, error: String? = null) {
        statusChanged((metadata.getOrNull()?.first ?: NeuralStatus()).copy(status = value, error = error))
    }

    private suspend fun load(): Runtime? {
        if (metadata.isFailure || permanentFailure || SystemClock.elapsedRealtime() < retryAt) return null
        failed = false
        status(ModelStatus.LOADING)
        return try {
            // Transfer native ownership before a cancellation can drop the result.
            withContext(NonCancellable) {
                runtime = withContext(Dispatchers.IO) { open() }
            }
            status(ModelStatus.LOADED)
            if (BuildConfig.DEBUG) Log.i("KitchenCommander", "RuBERT ONNX session ready")
            runtime
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error(e)
        } catch (e: LinkageError) {
            error(e)
        } catch (e: OutOfMemoryError) {
            error(e)
        }
    }

    private fun error(failure: Throwable): Runtime? {
        failed = true
        failures = (failures + 1).coerceAtMost(5)
        permanentFailure = failure is LinkageError
        val delayMillis = if (failure is OutOfMemoryError) 60_000L else 5_000L
        retryAt = SystemClock.elapsedRealtime() + (delayMillis * (1 shl (failures - 1))).coerceAtMost(300_000L)
        Log.w("KitchenCommander", "RuBERT runtime error", failure)
        status(ModelStatus.UNAVAILABLE, failure.localizedMessage ?: failure.javaClass.simpleName)
        return null
    }

    private suspend fun release() {
        val owned = runtime ?: return
        runtime = null
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { owned.session.close() }.onFailure { Log.w("KitchenCommander", "RuBERT close failed", it) }
        }
        if (!failed) status(ModelStatus.READY)
    }

    override suspend fun analyze(phrase: String, context: IntentContext, started: () -> Unit): NeuralDecision =
        lock.withLock {
            try {
                val engine = runtime ?: load() ?: return@withLock unavailable()
                currentCoroutineContext().ensureActive()
                started()
                val decision = withContext(Dispatchers.IO) {
                    val timer = TimeSource.Monotonic.markNow()
                    val vector = engine.embed(phrase)
                    engine.classifier.decide(phrase, vector, context)
                        .copy(milliseconds = timer.elapsedNow().inWholeMilliseconds)
                }
                resetFailure()
                decision
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error(e)
                unavailable()
            } catch (e: LinkageError) {
                error(e)
                unavailable()
            } catch (e: OutOfMemoryError) {
                error(e)
                unavailable()
            } finally {
                if (!keepLoaded || failed) release()
            }
        }

    private fun unavailable() = NeuralDecision(Interpretation(reason = "Модель недоступна"), unavailable = true)

    private fun open(): Runtime {
        val tokenizer = assets.open("neural/vocab.txt").bufferedReader().use { IntentTokenizer(it.readLines()) }
        val classifier = assets.open("neural/prototypes.tsv").bufferedReader().useLines { examples ->
            assets.open("neural/directions.tsv").bufferedReader().useLines { directions ->
                NeuralClassifier.load(examples, directions, metadata.getOrThrow().second)
            }
        }
        val environment = OrtEnvironment.getEnvironment()
        require(environment.version.startsWith("1.28."))
        environment.setTelemetry(false)
        val session = assets.openFd("neural/intent.onnx").use { descriptor ->
            descriptor.createInputStream().channel.use { channel ->
                val model = channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.length)
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(2)
                    options.setInterOpNumThreads(1)
                    environment.createSession(model, options)
                }
            }
        }
        return Runtime(environment, session, tokenizer, classifier)
    }

    private class Runtime(
        private val environment: OrtEnvironment,
        val session: OrtSession,
        private val tokenizer: IntentTokenizer,
        val classifier: NeuralClassifier,
    ) {
        fun embed(phrase: String): FloatArray {
            val ids = tokenizer.encode(phrase)
            return OnnxTensor.createTensor(environment, arrayOf(ids)).use { tokens ->
                OnnxTensor.createTensor(environment, arrayOf(LongArray(ids.size) { 1 })).use { mask ->
                    session.run(mapOf("input_ids" to tokens, "attention_mask" to mask)).use { result ->
                        val embedding = (result[0] as OnnxTensor).floatBuffer
                        FloatArray(embedding.remaining()).also { embedding.get(it) }
                    }
                }
            }
        }
    }
}
