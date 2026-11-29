package com.alto.ai.brain

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import com.alto.ai.memory.LocalMemoryManager
import com.alto.ai.service.AltoAccessibilityService
import com.alto.ai.system.SystemController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AgentState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val statusMessage: String = "ALTO HUD Ready"
)

data class ActionStep(
    val action: String,
    val target: String? = null,
    val text: String? = null,
    val ms: Long = 1000L
)

object AltoBrainEngine {

    private val _agentState = MutableStateFlow(AgentState())
    val agentState: StateFlow<AgentState> = _agentState

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun executeGoal(context: Context, command: String, explicitPackage: String?) {
        activeJob?.cancel()
        activeJob = engineScope.launch {
            _agentState.value = AgentState(isRunning = true, isPaused = false, statusMessage = "Analyzing goal...")

            if (handleSystemShortcut(context, command)) {
                _agentState.value = AgentState(isRunning = false, statusMessage = "System action completed")
                return@launch
            }

            val a11y = AltoAccessibilityService.instance
            if (a11y == null) {
                _agentState.value = AgentState(isRunning = false, statusMessage = "Enable Accessibility Service")
                return@launch
            }

            val targetPkg = explicitPackage ?: inferPackageFromCommand(command)
            if (targetPkg != null) {
                launchApp(context, targetPkg)
                delay(1800)
            }

            val predefinedSteps = buildPredefinedWorkflow(command, targetPkg)
            if (predefinedSteps != null) {
                runStepSequence(a11y, predefinedSteps)
                _agentState.value = AgentState(isRunning = false, statusMessage = "Workflow complete")
                return@launch
            }

            val memory = LocalMemoryManager(context)
            val cachePkg = targetPkg ?: "global"
            val cachedJson = memory.getCachedSequence(cachePkg, command)
            if (cachedJson != null) {
                _agentState.value = AgentState(isRunning = true, statusMessage = "Running cached memory...")
                val steps = parseActionSteps(cachedJson)
                runStepSequence(a11y, steps)
                _agentState.value = AgentState(isRunning = false, statusMessage = "Completed (Offline Cache)")
                return@launch
            }

            _agentState.value = AgentState(isRunning = true, statusMessage = "Inspecting screen via LLM...")
            val screenJson = a11y.dumpScreenToCompactJson()
            val llmStepsJson = queryLlmForActions(context, command, screenJson)

            if (llmStepsJson != null) {
                val steps = parseActionSteps(llmStepsJson)
                if (steps.isNotEmpty()) {
                    val success = runStepSequence(a11y, steps)
                    if (success) {
                        memory.saveSuccessfulSequence(cachePkg, command, llmStepsJson)
                    }
                    _agentState.value = AgentState(isRunning = false, statusMessage = "Task finished")
                    return@launch
                }
            }

            _agentState.value = AgentState(isRunning = false, statusMessage = "No executable actions found")
        }
    }

    fun pause() {
        _agentState.value = _agentState.value.copy(isPaused = true, statusMessage = "Paused by user")
    }

    fun resume() {
        _agentState.value = _agentState.value.copy(isPaused = false, statusMessage = "Resuming...")
    }

    fun forceStop() {
        activeJob?.cancel()
        activeJob = null
        _agentState.value = AgentState(isRunning = false, isPaused = false, statusMessage = "Force stopped")
    }

    private suspend fun runStepSequence(a11y: AltoAccessibilityService, steps: List<ActionStep>): Boolean {
        for ((index, step) in steps.withIndex()) {
            while (_agentState.value.isPaused) {
                delay(250)
            }
            if (!coroutineContext.isActive) return false

            _agentState.value = _agentState.value.copy(
                statusMessage = "Step ${index + 1}/${steps.size}: ${step.action} ${step.target ?: ""}".trim()
            )

            when (step.action.lowercase()) {
                "click" -> step.target?.let { a11y.clickByTarget(it) }
                "type" -> a11y.typeIntoTarget(step.target, step.text.orEmpty())
                "wait" -> delay(step.ms)
                "swipe_up" -> a11y.swipe(540f, 1800f, 540f, 600f)
                "swipe_down" -> a11y.swipe(540f, 600f, 540f, 1800f)
                "home" -> a11y.performSystemGlobal(AccessibilityService.GLOBAL_ACTION_HOME)
                "back" -> a11y.performSystemGlobal(AccessibilityService.GLOBAL_ACTION_BACK)
                "notifications" -> a11y.performSystemGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            }
            delay(750)
        }
        return true
    }

    private fun handleSystemShortcut(context: Context, command: String): Boolean {
        val lower = command.lowercase()
        val sys = SystemController(context)
        return when {
            "flashlight on" in lower || "torch on" in lower -> { sys.setFlashlight(true); true }
            "flashlight off" in lower || "torch off" in lower -> { sys.setFlashlight(false); true }
            "wifi" in lower -> { sys.openWifiPanel(); true }
            "hotspot" in lower -> { sys.openHotspotSettings(); true }
            "bluetooth" in lower -> { sys.openBluetoothSettings(); true }
            "volume" in lower -> {
                val pct = Regex("\\d+").find(lower)?.value?.toIntOrNull() ?: 50
                sys.setVolumePercent(pct)
                true
            }
            "brightness" in lower -> {
                val pct = Regex("\\d+").find(lower)?.value?.toIntOrNull() ?: 60
                sys.setBrightnessPercent(pct)
                true
            }
            else -> false
        }
    }

    private fun buildPredefinedWorkflow(command: String, pkg: String?): List<ActionStep>? {
        val lower = command.lowercase()
        return when (pkg) {
            "com.whatsapp" -> {
                val contact = Regex("to\\s+([a-zA-Z0-9 ]+?)\\s+(?:saying|message|:)").find(lower)?.groupValues?.get(1)?.trim()
                val msg = Regex("(?:saying|message|:)\\s+(.+)").find(command)?.groupValues?.get(1)?.trim()
                if (contact != null && msg != null) {
                    listOf(
                        ActionStep("click", target = "Search"),
                        ActionStep("type", target = "Search", text = contact),
                        ActionStep("wait", ms = 900),
                        ActionStep("click", target = contact),
                        ActionStep("type", target = "Message", text = msg),
                        ActionStep("click", target = "Send")
                    )
                } else null
            }
            "com.google.android.youtube" -> {
                val query = lower.removePrefix("play ").removePrefix("search ").replace("on youtube", "").trim()
                if (query.isNotEmpty()) {
                    listOf(
                        ActionStep("click", target = "Search"),
                        ActionStep("type", target = "Search YouTube", text = query),
                        ActionStep("wait", ms = 1200),
                        ActionStep("click", target = query)
                    )
                } else null
            }
            "com.spotify.music" -> {
                val song = lower.removePrefix("play ").replace("on spotify", "").trim()
                if (song.isNotEmpty()) {
                    listOf(
                        ActionStep("click", target = "Search"),
                        ActionStep("wait", ms = 600),
                        ActionStep("click", target = "What do you want to listen to?"),
                        ActionStep("type", target = null, text = song),
                        ActionStep("wait", ms = 1200),
                        ActionStep("click", target = song)
                    )
                } else null
            }
            else -> null
        }
    }

    private fun queryLlmForActions(context: Context, goal: String, screenNodesJson: String): String? {
        val prefs = context.getSharedPreferences("alto_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("llm_api_key", "") ?: ""
        val provider = prefs.getString("llm_provider", "GEMINI") ?: "GEMINI"
        if (apiKey.isBlank()) return null

        val systemPrompt = """
            You are ALTO AI Android Automation Planner.
            Return ONLY a valid JSON array of steps to achieve the goal on the current screen.
            Supported actions: click (target), type (target, text), wait (ms), swipe_up, swipe_down, back, home.
            Example: [{"action":"click","target":"Search"},{"action":"type","target":"Search","text":"hello"}]
        """.trimIndent()

        val userPrompt = "Goal: $goal\nScreen UI Nodes: $screenNodesJson"

        return try {
            val (url, bodyJson, authHeader) = when (provider) {
                "DEEPSEEK" -> Triple(
                    "https://api.deepseek.com/chat/completions",
                    buildOpenAiCompatiblePayload("deepseek-chat", systemPrompt, userPrompt),
                    "Bearer $apiKey"
                )
                "OPENAI" -> Triple(
                    "https://api.openai.com/v1/chat/completions",
                    buildOpenAiCompatiblePayload("gpt-4o-mini", systemPrompt, userPrompt),
                    "Bearer $apiKey"
                )
                "GROK" -> Triple(
                    "https://api.x.ai/v1/chat/completions",
                    buildOpenAiCompatiblePayload("grok-2-latest", systemPrompt, userPrompt),
                    "Bearer $apiKey"
                )
                else -> Triple(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent?key=$apiKey",
                    buildGeminiPayload("$systemPrompt\n$userPrompt"),
                    null
                )
            }

            val reqBuilder = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
            if (authHeader != null) reqBuilder.addHeader("Authorization", authHeader)

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string() ?: return null
                extractJsonArrayFromLlmResponse(provider, raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildOpenAiCompatiblePayload(model: String, sys: String, user: String): String {
        val msgs = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", sys))
            put(JSONObject().put("role", "user").put("content", user))
        }
        return JSONObject()
            .put("model", model)
            .put("messages", msgs)
            .put("temperature", 0.1)
            .toString()
    }

    private fun buildGeminiPayload(prompt: String): String {
        val part = JSONObject().put("text", prompt)
        val content = JSONObject().put("parts", JSONArray().put(part))
        return JSONObject().put("contents", JSONArray().put(content)).toString()
    }

    private fun extractJsonArrayFromLlmResponse(provider: String, raw: String): String? {
        val text = if (provider == "GEMINI") {
            JSONObject(raw)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
        } else {
            JSONObject(raw)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
        } ?: return null

        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        return if (start != -1 && end > start) text.substring(start, end + 1) else null
    }

    private fun parseActionSteps(jsonStr: String): List<ActionStep> {
        val list = mutableListOf<ActionStep>()
        val arr = JSONArray(jsonStr)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                ActionStep(
                    action = obj.getString("action"),
                    target = obj.optString("target").takeIf { it.isNotBlank() },
                    text = obj.optString("text").takeIf { it.isNotBlank() },
                    ms = obj.optLong("ms", 1000L)
                )
            )
        }
        return list
    }

    private fun inferPackageFromCommand(command: String): String? {
        val lower = command.lowercase()
        return when {
            "whatsapp" in lower -> "com.whatsapp"
            "youtube" in lower -> "com.google.android.youtube"
            "spotify" in lower -> "com.spotify.music"
            "instagram" in lower -> "com.instagram.android"
            "chatgpt" in lower -> "com.openai.chatgpt"
            else -> null
        }
    }

    private fun launchApp(context: Context, packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent != null) context.startActivity(intent)
    }
}
