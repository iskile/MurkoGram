package tw.nekomimi.nekogram.summary

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.Session
import com.google.ai.edge.litertlm.SessionConfig
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * A loaded on-device model. No Android dependencies, so it can be run with a real model on a computer.
 * [prepare], [answer] and [decide] are called by one thread, [cancel] by any.
 */
internal class AiEngine {

    private var engine: Engine? = null
    private var engineKey: String? = null
    // the eyes of the model take memory too: only after the first question with pictures
    private var enginePictures = 0

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var session: Session? = null

    /** An answer is being written, or a decision made. */
    val isBusy: Boolean
        get() = conversation != null || session != null

    /** Loads the model if another one, or none, is loaded. [onNoGpu]: the GPU did not work, also without pictures, and the CPU is used. */
    fun prepare(path: String, cache: String, contextTokens: Int, gpu: Boolean, pictures: Int, onNoGpu: (Throwable) -> Unit) {
        val key = "$path|$contextTokens|$gpu"
        engine?.let {
            if (key == engineKey && pictures <= enginePictures) {
                return
            }
            engine = null
            it.close()
        }
        File(cache).mkdirs()
        engine = if (gpu) {
            try {
                load(path, cache, contextTokens, pictures, Backend.GPU(), Backend.GPU())
            } catch (first: Throwable) {
                try {
                    if (pictures == 0) throw first
                    // the GPU can be able to write and not to see
                    load(path, cache, contextTokens, pictures, Backend.GPU(), Backend.CPU())
                } catch (e: Throwable) {
                    onNoGpu(e)
                    load(path, cache, contextTokens, pictures, Backend.CPU(), Backend.CPU())
                }
            }
        } else {
            load(path, cache, contextTokens, pictures, Backend.CPU(), Backend.CPU())
        }
        engineKey = key
        enginePictures = pictures
    }

    private fun load(path: String, cache: String, contextTokens: Int, pictures: Int, backend: Backend, visionBackend: Backend): Engine {
        val engine = Engine(
            EngineConfig(
                modelPath = path,
                backend = backend,
                visionBackend = if (pictures > 0) visionBackend else null,
                maxNumTokens = contextTokens,
                maxNumImages = if (pictures > 0) pictures else null,
                cacheDir = cache,
            )
        )
        try {
            engine.initialize()
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        return engine
    }

    /** Blocks until the answer is complete, canceled or has [maxOutputTokens]. [onProgress] is called for every piece of it. */
    fun answer(system: String, user: String, pictures: List<ByteArray>, maxOutputTokens: Int, isCanceled: () -> Boolean, onProgress: () -> Unit): AiProtocol.Answer {
        val config = ConversationConfig(
            systemInstruction = Contents.of(SummaryPrompt.basicPlane(system)),
            // a summary repeats facts: less random than the defaults of the model
            samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.3),
        )
        val text = StringBuilder()
        var cut = false
        var failure: Throwable? = null
        var pieces = 0
        val created = engine!!.createConversation(config)
        try {
            conversation = created
            if (!isCanceled()) {
                val finished = CountDownLatch(1)
                created.sendMessageStream(Contents.of(pictures.map { Content.ImageBytes(it) } + Content.Text(AiDevicePrompt.withoutMarks(SummaryPrompt.basicPlane(user)))), object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (message.finishReason != null) {
                            cut = cut || message.finishReason == "max_tokens"
                            return
                        }
                        if (cut) {
                            return
                        }
                        text.append(message.toString())
                        // a piece is a token; a small model can fall into a loop and never stop
                        if (++pieces >= maxOutputTokens) {
                            cut = true
                            // not from the thread that delivers the pieces
                            Thread { cancel() }.start()
                        }
                        onProgress()
                    }

                    override fun onDone() {
                        finished.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        failure = throwable
                        finished.countDown()
                    }
                })
                finished.await()
            }
        } finally {
            conversation = null
            created.close()
        }
        // cutting the answer off ends in an error too
        failure?.let { if (!cut) throw it }
        return AiProtocol.Answer(text.toString(), cut)
    }

    /**
     * How probable "Yes" is as the answer to [prompt], the raw text of [AiDevicePrompt.raw]; NaN if the model would say
     * something else than "Yes" or "No".
     */
    fun decide(prompt: String, isCanceled: () -> Boolean): Double {
        // the marks are in the prompt: with its own template the library does not begin the turn of the model here
        val created = engine!!.createSession(SessionConfig(applyPromptTemplate = false))
        try {
            session = created
            if (isCanceled()) {
                return Double.NaN
            }
            created.runPrefill(listOf(InputData.Text(prompt)))
            if (isCanceled()) {
                return Double.NaN
            }
            // both at once and in a session of their own: a second call would see the first word, and Qwen mixes up the copies of a session
            val scores = created.runTextScoring(listOf("Yes", "No"))
            return DecisionProtocol.fromScores(scores[0].score.toDouble(), scores[1].score.toDouble())
        } finally {
            session = null
            created.close()
        }
    }

    fun cancel() {
        runCatching { conversation?.cancelProcess() }
        // it does not stop what the model is reading now, only what comes after it
        runCatching { session?.cancelProcess() }
    }
}
