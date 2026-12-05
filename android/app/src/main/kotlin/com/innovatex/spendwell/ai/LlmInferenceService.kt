package com.innovatex.spendwell.ai

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executors

/**
 * Runs native MediaPipe / LiteRT-LM inference inside an isolated `:llm` process.
 * If the native C++ runtime aborts (SIGABRT/SIGSEGV), only `:llm` exits and the
 * main Spendwell UI process remains completely unaffected.
 */
class LlmInferenceService : Service() {

    companion object {
        private const val TAG = "LlmInferenceService"
        const val MSG_RUN_INFERENCE = 1
        const val MSG_RESULT = 2
        const val KEY_MODEL_PATH = "model_path"
        const val KEY_PROMPT = "prompt"
        const val KEY_RESPONSE = "response"
        const val KEY_ERROR = "error"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val llmLock = Any()

    @Volatile
    private var llmInstance: Any? = null

    @Volatile
    private var loadedModelPath: String? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what != MSG_RUN_INFERENCE) {
                super.handleMessage(msg)
                return
            }
            val data = msg.data
            val modelPath = data.getString(KEY_MODEL_PATH).orEmpty()
            val prompt = data.getString(KEY_PROMPT).orEmpty()
            val replyTo = msg.replyTo ?: return

            executor.execute {
                val bundle = Bundle()
                try {
                    val (response, errorDetail) = executeNativeInference(File(modelPath), prompt)
                    if (!response.isNullOrBlank()) {
                        bundle.putString(KEY_RESPONSE, response)
                    } else {
                        bundle.putString(KEY_ERROR, errorDetail ?: "Empty response from on-device model")
                    }
                } catch (t: Throwable) {
                    bundle.putString(KEY_ERROR, t.cause?.message ?: t.message ?: t.javaClass.simpleName)
                }
                try {
                    val replyMsg = Message.obtain(null, MSG_RESULT).apply {
                        this.data = bundle
                    }
                    replyTo.send(replyMsg)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to send reply to main process: ${t.message}")
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun recordStage(stage: String) {
        try {
            File(filesDir, "llm_last_stage.txt").writeText(stage)
        } catch (_: Throwable) {}
    }

    private fun executeNativeInference(modelFile: File, prompt: String): Pair<String?, String?> = synchronized(llmLock) {
        if (!modelFile.exists()) return@synchronized Pair(null, "Model file not found at ${modelFile.absolutePath}")

        var initError: String? = null
        if (llmInstance == null || loadedModelPath != modelFile.absolutePath) {
            val (instance, err) = initNativeEngine(modelFile)
            llmInstance = instance
            initError = err
            if (llmInstance != null) {
                loadedModelPath = modelFile.absolutePath
            }
        }
        val instance = llmInstance ?: return@synchronized Pair(null, initError ?: "Failed to initialize on-device LLM runtime")

        val inferenceErrors = mutableListOf<String>()

        // 1. MediaPipe generateResponse
        try {
            recordStage("mediapipe_generateResponse(chars=${prompt.length})")
            val generateMethod = instance.javaClass.getMethod("generateResponse", String::class.java)
            val response = generateMethod.invoke(instance, prompt) as? String
            recordStage("idle")
            if (!response.isNullOrBlank()) return@synchronized Pair(response.trim(), null)
        } catch (t: Throwable) {
            recordStage("idle")
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "MediaPipe generateResponse failed: $msg")
            inferenceErrors.add("MediaPipe: $msg")
        }

        // 2. LiteRT-LM createConversation + sendMessage
        try {
            val createConvMethod = instance.javaClass.getMethod("createConversation")
            val conversation = createConvMethod.invoke(instance)
            if (conversation != null) {
                val sendMethod = conversation.javaClass.methods.firstOrNull {
                    it.name == "sendMessage" && it.parameterTypes.size == 1
                } ?: conversation.javaClass.methods.firstOrNull {
                    it.name == "sendMessageAsync" && it.parameterTypes.size == 1
                }
                if (sendMethod != null) {
                    val result = sendMethod.invoke(conversation, prompt)
                    if (result is String && result.isNotBlank()) {
                        return@synchronized Pair(result.trim(), null)
                    } else if (result != null) {
                        val textProp = result.javaClass.methods.firstOrNull {
                            it.name == "getText" || it.name == "getContent"
                        }
                        val str = (textProp?.invoke(result) as? String) ?: result.toString()
                        if (str.isNotBlank() && !str.startsWith(result.javaClass.name)) {
                            return@synchronized Pair(str.trim(), null)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "LiteRT-LM sendMessage failed: $msg")
            inferenceErrors.add("LiteRT-LM: $msg")
        }

        Pair(null, inferenceErrors.joinToString("; ").ifBlank { "Empty response from on-device model" })
    }

    private fun initNativeEngine(modelFile: File): Pair<Any?, String?> {
        val errors = mutableListOf<String>()
        // 1. MediaPipe Tasks GenAI LlmInference (CPU backend preferred)
        try {
            val optionsClass = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference\$LlmInferenceOptions")
            val builder = optionsClass.getMethod("builder").invoke(null)
            builder.javaClass.getMethod("setModelPath", String::class.java).invoke(builder, modelFile.absolutePath)
            builder.javaClass.getMethod("setMaxTokens", Int::class.javaPrimitiveType).invoke(builder, 1536)
            try {
                val backendEnum = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference\$Backend")
                val cpuVal = backendEnum.enumConstants?.firstOrNull { it.toString() == "CPU" }
                if (cpuVal != null) {
                    builder.javaClass.methods.firstOrNull {
                        it.name == "setPreferredBackend" && it.parameterTypes.size == 1
                    }?.invoke(builder, cpuVal)
                }
            } catch (_: Throwable) {}
            val options = builder.javaClass.getMethod("build").invoke(builder)
            val llmClass = Class.forName("com.google.mediapipe.tasks.genai.llminference.LlmInference")
            recordStage("mediapipe_createFromOptions(size=${modelFile.length()})")
            val instance = llmClass.getMethod("createFromOptions", Context::class.java, optionsClass).invoke(null, this, options)
            recordStage("idle")
            return Pair(instance, null)
        } catch (t: Throwable) {
            recordStage("idle")
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "MediaPipe init failed in :llm: $msg")
            errors.add("MediaPipe init: $msg")
        }

        // 2. LiteRT-LM Engine fallback (only for .litertlm / .task models; .bin is MediaPipe-only)
        if (!modelFile.name.endsWith(".bin", ignoreCase = true)) {
            try {
                recordStage("litert_initialize")
            val engineConfigClass = Class.forName("com.google.ai.edge.litertlm.EngineConfig")
            val backendClass = Class.forName("com.google.ai.edge.litertlm.Backend\$CPU")
            val backendInstance = backendClass.getDeclaredConstructor().newInstance()
            val constructors = engineConfigClass.constructors
            val targetConstructor = constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.isNotEmpty() && p[0] == String::class.java && (p.size == 1 || (p.size == 2 && p[1].isAssignableFrom(backendClass)))
            } ?: constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.isNotEmpty() && p[0] == String::class.java
            }
            if (targetConstructor != null) {
                val paramTypes = targetConstructor.parameterTypes
                val args = arrayOfNulls<Any>(paramTypes.size)
                args[0] = modelFile.absolutePath
                if (paramTypes.size > 1 && paramTypes[1].isAssignableFrom(backendClass)) {
                    args[1] = backendInstance
                }
                for (i in 2 until paramTypes.size) {
                    args[i] = when (paramTypes[i]) {
                        Int::class.javaPrimitiveType -> 0
                        Boolean::class.javaPrimitiveType -> false
                        Long::class.javaPrimitiveType -> 0L
                        Float::class.javaPrimitiveType -> 0.0f
                        Double::class.javaPrimitiveType -> 0.0
                        else -> null
                    }
                }
                val config = targetConstructor.newInstance(*args)
                if (config != null) {
                    val engineClass = Class.forName("com.google.ai.edge.litertlm.Engine")
                    val engineInstance = engineClass.getConstructor(engineConfigClass).newInstance(config)
                    engineClass.getMethod("initialize").invoke(engineInstance)
                    recordStage("idle")
                    return Pair(engineInstance, null)
                }
            }
        } catch (t: Throwable) {
            recordStage("idle")
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "LiteRT-LM init failed in :llm: $msg")
            errors.add("LiteRT-LM init: $msg")
        }
        }
        return Pair(null, errors.joinToString("; ").ifBlank { "No compatible LLM runtime found" })
    }
}

/**
 * Main-process client that communicates with [LlmInferenceService] in `:llm`.
 * Keeps the service bound so the 1.4GB model stays warm across turns, and
 * uses a 120s timeout to accommodate cold-start CPU loading.
 * Returns Pair(responseText, errorOrCrashReason).
 */
object LlmProcessClient {
    suspend fun runIsolatedInference(
        context: Context,
        modelPath: String,
        prompt: String,
        timeoutMs: Long = 120_000L
    ): Pair<String?, String?> {
        val resultDeferred = CompletableDeferred<Pair<String?, String?>>()
        val replyHandler = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (msg.what == LlmInferenceService.MSG_RESULT && !resultDeferred.isCompleted) {
                    val resp = msg.data.getString(LlmInferenceService.KEY_RESPONSE)
                    val err = msg.data.getString(LlmInferenceService.KEY_ERROR)
                    resultDeferred.complete(Pair(resp, err))
                }
            }
        }
        val replyMessenger = Messenger(replyHandler)
        var bound = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                try {
                    val serviceMessenger = Messenger(service)
                    val msg = Message.obtain(null, LlmInferenceService.MSG_RUN_INFERENCE).apply {
                        data = Bundle().apply {
                            putString(LlmInferenceService.KEY_MODEL_PATH, modelPath)
                            putString(LlmInferenceService.KEY_PROMPT, prompt)
                        }
                        replyTo = replyMessenger
                    }
                    serviceMessenger.send(msg)
                } catch (t: Throwable) {
                    if (!resultDeferred.isCompleted) {
                        resultDeferred.complete(Pair(null, "IPC send failed: ${t.message}"))
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!resultDeferred.isCompleted) {
                    val stage = try {
                        File(context.filesDir, "llm_last_stage.txt").takeIf { it.exists() }?.readText()?.trim()
                    } catch (_: Throwable) {
                        null
                    }
                    val detail = if (!stage.isNullOrBlank() && stage != "idle") " at stage=$stage" else ""
                    resultDeferred.complete(Pair(null, "Native :llm worker process terminated unexpectedly$detail"))
                }
            }
        }

        return try {
            val intent = Intent(context.applicationContext, LlmInferenceService::class.java)
            bound = context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!bound) {
                Pair(null, "Unable to bind :llm inference service")
            } else {
                withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
                    ?: Pair(null, "On-device inference timed out after ${timeoutMs / 1000}s")
            }
        } catch (t: Throwable) {
            Pair(null, t.message ?: "Isolated inference failed")
        } finally {
            if (bound) {
                try {
                    context.applicationContext.unbindService(connection)
                } catch (_: Throwable) {}
            }
        }
    }
}
