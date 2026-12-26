package io.github.himanshujain112.skytaps.gemini

import android.content.Context
import io.github.himanshujain112.skytaps.GeminiVision
import io.github.himanshujain112.skytaps.chat.AccountFile
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.intelligence.ActionTraceBus
import io.github.himanshujain112.skytaps.intelligence.TraceCategory
import io.github.himanshujain112.skytaps.intelligence.TraceStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MODEL = "models/gemini-3.8-flash"
private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/$MODEL"

internal data class VisionTargetSpec(val label: String, val x: Int, val y: Int)
internal data class SceneAnalysis(val summary: String, val targets: List<VisionTargetSpec>)

private class HttpStatusError(val code: Int, override val message: String) : Exception(message)
private class RetryableGeminiError(override val message: String) : UserNotice(message)

class GeminiClient(context: Context) {
    private val file = AccountFile(context, "gemini.bin", "skytaps.gemini.v1")
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(22, TimeUnit.SECONDS).readTimeout(16, TimeUnit.SECONDS).build()
    private val lock = Mutex()
    private val pool = GeminiKeyPool()
    private val available = MutableStateFlow(false)
    val configured: StateFlow<Boolean> = available.asStateFlow()
    private val statusesFlow = MutableStateFlow<List<KeyStatus>>(emptyList())
    val keyStatuses: StateFlow<List<KeyStatus>> = statusesFlow.asStateFlow()
    private val capacityFlow = MutableStateFlow("No Gemini API keys added")
    val capacityLabel: StateFlow<String> = capacityFlow.asStateFlow()

    init {
        CoroutineScope(Dispatchers.IO).launch {
            lock.withLock {
                runCatching { pool.loadFromJson(file.read()) }
                publishPoolState()
            }
        }
    }

    private fun publishPoolState() {
        available.value = !pool.isEmpty()
        statusesFlow.value = pool.statuses()
        capacityFlow.value = pool.capacityLabel()
    }

    private suspend fun <T> withStorage(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserNotice) {
                throw e
            } catch (_: UserNotice) {
                throw UserNotice("Couldn’t access the Gemini keys on this phone. Try again.")
            }
        }
    }

    fun visionWorkerCount(): Int = pool.visionWorkerCount()
    fun averageVisionLatencyMs(): Int = pool.averageVisionLatencyMs()

    fun reportVoiceKeyFailure(key: String, code: Int?) {
        val match = pool.allEntries().firstOrNull { it.second == key }?.first ?: return
        pool.recordFailure(match, code)
        publishPoolState()
        if (code == 429) {
            ActionTraceBus.record(
                TraceCategory.KEY,
                "Gemini quota cooldown",
                detail = "Voice requests paused for the shared account quota",
                status = TraceStatus.WARN,
                keyRole = "Voice"
            )
        }
    }

    /** Saves a single key (legacy API kept intact) and validates it against Gemini Flash. */
    suspend fun saveKey(key: String) {
        val added = addKeys(key)
        if (added == 0 && pool.isEmpty()) throw UserNotice("Enter a valid Gemini API key.")
    }

    /** Adds one or multiple comma/newline-separated Gemini API keys, validating them without burst traffic. */
    suspend fun addKeys(raw: String): Int = withContext(Dispatchers.IO) {
        requireRateLimitAvailable()
        val parsed = GeminiKeyPool.parseBatchKeys(raw)
        if (parsed.isEmpty()) throw UserNotice("Paste at least one Gemini API key.")
        val invalidFormat = parsed.filterNot(GeminiKeyPool::isValidFormat)
        val validFormat = parsed.filter(GeminiKeyPool::isValidFormat)
        if (validFormat.isEmpty()) throw UserNotice("No valid Gemini API key format found.")

        val results = mutableListOf<Pair<String, Long>>()
        for (candidate in validFormat) {
            requireRateLimitAvailable()
            val start = System.currentTimeMillis()
            try {
                verifyGeminiModel(request(geminiRequest(candidate)))
                results.add(candidate to (System.currentTimeMillis() - start))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HttpStatusError) {
                if (failure.code == 429) {
                    pool.recordAccountRateLimit()
                    publishPoolState()
                    ActionTraceBus.record(
                        TraceCategory.KEY,
                        "Gemini setup quota cooldown",
                        detail = "Key validation stopped after HTTP 429",
                        status = TraceStatus.WARN,
                        keyRole = "Setup"
                    )
                    throw UserNotice("Gemini usage limit reached. Wait for the quota cooldown before trying again.")
                }
            } catch (_: Exception) {
            }
        }

        val verified = results
        if (verified.isEmpty()) {
            val detail = if (invalidFormat.isNotEmpty()) "Check key formatting and try again."
            else "Gemini rejected those key(s). Check API restrictions."
            throw UserNotice(detail)
        }

        val added = withStorage {
            val count = pool.addKeys(verified.map { it.first })
            file.write(pool.toJson())
            verified.forEach { (key, ms) ->
                pool.allEntries().firstOrNull { it.second == key }?.let { pool.recordSuccess(it.first, ms) }
            }
            publishPoolState()
            count
        }
        added
    }

    suspend fun removeKey(id: String) = withStorage {
        pool.removeKey(id)
        if (pool.isEmpty()) file.clear() else file.write(pool.toJson())
        publishPoolState()
    }

    suspend fun setKeyPinnedRole(id: String, role: PinnedRole) = withStorage {
        if (pool.setPinnedRole(id, role)) {
            file.write(pool.toJson())
            publishPoolState()
            ActionTraceBus.record(TraceCategory.KEY, "Pinned key role → ${role.title}", status = TraceStatus.OK, keyRole = role.title)
        }
    }

    suspend fun forgetKey() = withStorage {
        pool.clear()
        file.clear()
        publishPoolState()
    }

    /** Pings saved keys sequentially, stopping if the provider reports an account quota limit. */
    suspend fun testAllKeys(): Int = withContext(Dispatchers.IO) {
        requireRateLimitAvailable()
        val entries = pool.allEntries()
        if (entries.isEmpty()) return@withContext 0
        var passed = 0
        for ((id, key) in entries) {
            requireRateLimitAvailable()
            val start = System.currentTimeMillis()
            try {
                verifyGeminiModel(request(geminiRequest(key)))
                pool.recordSuccess(id, System.currentTimeMillis() - start)
                passed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: HttpStatusError) {
                pool.recordFailure(id, e.code)
                publishPoolState()
                if (e.code == 429) {
                    throw UserNotice("Gemini usage limit reached. Wait for the quota cooldown before trying again.")
                }
            } catch (_: UserNotice) {
                pool.recordFailure(id, null)
            }
        }
        publishPoolState()
        passed
    }

    suspend fun apiKey(): String = withStorage {
        requireRateLimitAvailable()
        pool.pickVoiceKey()?.second ?: throw UserNotice("Add a Gemini API key in Settings first.")
    }

    suspend fun nextVoiceKey(excludeKeys: Set<String>): Pair<String, String>? = withStorage {
        requireRateLimitAvailable()
        pool.pickNextVoiceKey(excludeKeys)
    }

    fun keyCount(): Int = pool.size()
    fun rateLimitCooldownRemainingMs(): Long = pool.rateLimitCooldownRemainingMs()

    suspend fun plan(body: JSONObject): String =
        withVisionFailover(fastLane = true, label = "Plan step") { key -> geminiText(request(geminiRequest(key, body))) }

    internal suspend fun visualStep(model: GeminiVision, goal: String, history: List<String>, jpeg: String) =
        withVisionFailover(fastLane = true, label = "Visual step") { key -> request(computerRequest(key, model, goal, history, jpeg)) }

    /**
     * Resilient retry + multi-key failover engine:
     * - Urgent tasks route to FAST_TAP-pinned or lowest-latency healthy keys.
     * - Background scene analysis round-robins across WATCH-pinned / non-voice keys.
     * - Stops on 429 for the shared account quota; rotates keys for authentication, server, and network failures.
     */
    private suspend fun <T> withVisionFailover(
        fastLane: Boolean = false,
        label: String = "Gemini call",
        block: suspend (String) -> T
    ): T {
        requireRateLimitAvailable()
        val maxAttempts = maxOf(6, pool.size() * 2)
        var lastError: Exception? = null
        val triedIds = HashSet<String>()
        val roleTag = if (fastLane) "Fast" else "Watch"
        repeat(maxAttempts) { attempt ->
            val picked = if (fastLane) {
                pool.pickFastVisionKey(preferNonVoice = pool.size() > 1, excludeIds = if (attempt > 0) triedIds else emptySet())
                    ?: pool.pickFastVisionKey(preferNonVoice = pool.size() > 1)
            } else {
                pool.pickWatchKey(preferNonVoice = pool.size() > 1)
            } ?: throw UserNotice("Add a healthy Gemini API key in Settings first.")
            val isFreshKey = triedIds.add(picked.first)
            val start = System.currentTimeMillis()
            try {
                val result = block(picked.second)
                val elapsed = (System.currentTimeMillis() - start).toInt()
                pool.recordSuccess(picked.first, elapsed.toLong())
                publishPoolState()
                if (attempt > 0) {
                    ActionTraceBus.record(TraceCategory.KEY, "$label recovered on retry #${attempt + 1}", latencyMs = elapsed, status = TraceStatus.OK, keyRole = roleTag)
                }
                return result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (httpErr: HttpStatusError) {
                pool.recordFailure(picked.first, httpErr.code)
                if (httpErr.code != 429 && attempt + 1 < maxAttempts) pool.recordFailover(picked.first)
                publishPoolState()
                if (httpErr.code == 429) {
                    ActionTraceBus.record(
                        TraceCategory.KEY,
                        "$label quota cooldown",
                        detail = "HTTP 429; key rotation stopped",
                        status = TraceStatus.WARN,
                        keyRole = roleTag
                    )
                    throw UserNotice("Gemini usage limit reached. Wait for the quota cooldown before trying again.")
                }
                val notice = UserNotice(httpErr.message)
                lastError = notice
                val retryable = httpErr.code in setOf(401, 403, 408, 429, 500, 502, 503, 504)
                ActionTraceBus.record(
                    TraceCategory.KEY,
                    "$label HTTP ${httpErr.code} — ${if (retryable) "rotating key" else "stopped"}",
                    detail = httpErr.message,
                    status = if (retryable) TraceStatus.RETRY else TraceStatus.FAIL,
                    keyRole = roleTag
                )
                if (!retryable) throw notice
                if (attempt + 1 < maxAttempts) {
                    val waitMs = if (httpErr.code in setOf(401, 403) || (isFreshKey && pool.minCooldownRemainingMs() == 0L)) {
                        0L
                    } else {
                        val cooldown = pool.minCooldownRemainingMs()
                        val backoff = (250L shl attempt.coerceAtMost(3)).coerceAtMost(1_800L)
                        maxOf(backoff, cooldown.coerceAtMost(2_200L))
                    }
                    if (waitMs > 0L) delay(waitMs)
                }
            } catch (retryable: RetryableGeminiError) {
                pool.recordFailure(picked.first, null)
                if (attempt + 1 < maxAttempts) pool.recordFailover(picked.first)
                publishPoolState()
                lastError = UserNotice(retryable.message)
                ActionTraceBus.record(
                    TraceCategory.KEY,
                    "$label retrying",
                    detail = retryable.message,
                    status = TraceStatus.RETRY,
                    keyRole = roleTag
                )
                if (attempt + 1 < maxAttempts) {
                    val backoff = if (pool.size() > 1 && triedIds.size < pool.size()) 60L
                    else (220L shl attempt.coerceAtMost(3)).coerceAtMost(1_600L)
                    delay(backoff)
                }
            } catch (e: UserNotice) {
                throw e
            } catch (e: Exception) {
                pool.recordFailure(picked.first, null)
                if (attempt + 1 < maxAttempts) pool.recordFailover(picked.first)
                publishPoolState()
                lastError = e
                ActionTraceBus.record(
                    TraceCategory.KEY,
                    "$label network retry",
                    detail = e.message.orEmpty(),
                    status = TraceStatus.RETRY,
                    keyRole = roleTag
                )
                if (attempt + 1 < maxAttempts) delay(250L)
            }
        }
        throw lastError ?: UserNotice("Gemini didn’t reply after several retries.")
    }

    private fun requireRateLimitAvailable() {
        if (pool.rateLimitCooldownRemainingMs() > 0L) {
            throw UserNotice("Gemini usage limit reached. Wait for the quota cooldown before trying again.")
        }
    }

    /** Fast lightweight live screen analyzer for the staggered vision watch ring. */
    internal suspend fun analyzeScene(jpeg: String): SceneAnalysis? {
        val prompt = """
            Analyze this Android screen quickly for live phone control.
            Return ONLY JSON with:
            - "summary": 1 short plain-English sentence naming the app/page and key state.
            - "targets": up to 14 key interactive controls (buttons, tabs, icons, search bars, install/send controls)
              with normalized center coordinates (0..1000).
            NEVER include password fields, OTP inputs, PIN pads, CVVs, or OS permission dialogs.
        """.trimIndent()
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", jpeg)))
        val schema = JSONObject("""{
            "type":"object", "required":["summary","targets"], "additionalProperties":false,
            "properties":{
                "summary":{"type":"string"},
                "targets":{
                    "type":"array",
                    "items":{
                        "type":"object", "required":["label","x","y"], "additionalProperties":false,
                        "properties":{"label":{"type":"string"},"x":{"type":"integer"},"y":{"type":"integer"}}
                    }
                }
            }
        }""")
        val config = JSONObject()
            .put("responseFormat", JSONObject().put("text", JSONObject().put("mimeType", "APPLICATION_JSON").put("schema", schema)))
            .put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
            .put("maxOutputTokens", 512)
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", config)
        return withVisionFailover(fastLane = false, label = "Scene watch") { key ->
            val req = Request.Builder()
                .header("X-goog-api-key", key)
                .url("$ENDPOINT:generateContent")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val obj = extractJsonObject(geminiText(request(req)))
            val summary = obj.optString("summary").trim().take(240)
            val arr = obj.optJSONArray("targets") ?: JSONArray()
            val targets = mutableListOf<VisionTargetSpec>()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val label = t.optString("label").trim()
                val x = t.optInt("x", -1)
                val y = t.optInt("y", -1)
                if (label.isNotEmpty() && x in 0..1000 && y in 0..1000) {
                    targets.add(VisionTargetSpec(label.take(64), x, y))
                }
            }
            if (summary.isBlank() && targets.isEmpty()) null else SceneAnalysis(summary, targets)
        }
    }

    /** Fast OCR tool to read visible non-sensitive text from images, charts, games, or custom canvases. */
    internal suspend fun readScreenText(jpeg: String, query: String = ""): String {
        val focus = query.trim().take(160)
        val prompt = buildString {
            append("Extract all clearly readable visible text from this Android screenshot in logical reading order.")
            if (focus.isNotEmpty()) append(" Focus especially on: $focus.")
            append(" Return ONLY JSON with {\"text\":\"...\",\"note\":\"short context\"}.")
            append(" Strictly omit any passwords, OTPs, PINs, CVVs, card numbers, or API secrets—replace them with [redacted].")
        }
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", jpeg)))
        val schema = JSONObject("""{
            "type":"object", "required":["text"], "additionalProperties":false,
            "properties":{"text":{"type":"string"},"note":{"type":"string"}}
        }""")
        val config = JSONObject()
            .put("responseFormat", JSONObject().put("text", JSONObject().put("mimeType", "APPLICATION_JSON").put("schema", schema)))
            .put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
            .put("maxOutputTokens", 1024)
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", config)
        return withVisionFailover(fastLane = true, label = "OCR read") { key ->
            val req = Request.Builder()
                .header("X-goog-api-key", key)
                .url("$ENDPOINT:generateContent")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val obj = extractJsonObject(geminiText(request(req)))
            obj.optString("text").trim().take(3500)
        }
    }

    /** Finds a visual target's normalized (0..1000) center coordinates on screen using the vision key pool. */
    internal suspend fun locateTarget(goal: String, jpeg: String): Pair<Int, Int>? {
        val prompt = """
            Locate the single UI control or visual target described below on this Android screenshot.
            Return ONLY JSON with {"found":true,"x":0..1000,"y":0..1000} using exact normalized center coordinates
            where (0,0) is top-left and (1000,1000) is bottom-right.
            Aim strictly at the exact clickable button/icon center, never margins, labels outside the button, or empty space.
            If not clearly visible, return {"found":false,"x":-1,"y":-1}.
            Never target password fields, OTP inputs, or OS permission dialogs.
            Target: $goal
        """.trimIndent()
        return queryCoords(prompt, jpeg)
    }

    /** Stage 2 zoomed-in precision locator returning normalized (0..1000) coordinates inside the cropped image. */
    internal suspend fun refineTarget(goal: String, cropJpeg: String): Pair<Int, Int>? {
        val prompt = """
            This is a zoomed-in close-up of an Android screen region containing the target below.
            Pinpoint the EXACT clickable center inside THIS cropped image.
            Return ONLY JSON with {"found":true,"x":0..1000,"y":0..1000} where (0,0) is top-left and (1000,1000) is bottom-right of THIS cropped image.
            If the target is NOT inside this crop, return {"found":false,"x":-1,"y":-1}.
            Never target password fields, OTP inputs, or OS permission dialogs.
            Target: $goal
        """.trimIndent()
        return queryCoords(prompt, cropJpeg)
    }

    private suspend fun queryCoords(prompt: String, jpeg: String): Pair<Int, Int>? {
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", jpeg)))
        val schema = JSONObject("""{
            "type":"object", "required":["found","x","y"], "additionalProperties":false,
            "properties":{"found":{"type":"boolean"},"x":{"type":"integer"},"y":{"type":"integer"}}
        }""")
        val config = JSONObject()
            .put("responseFormat", JSONObject().put("text", JSONObject().put("mimeType", "APPLICATION_JSON").put("schema", schema)))
            .put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
            .put("maxOutputTokens", 256)
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", config)
        return withVisionFailover(fastLane = true, label = "Locate target") { key ->
            val req = Request.Builder()
                .header("X-goog-api-key", key)
                .url("$ENDPOINT:generateContent")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val obj = extractJsonObject(geminiText(request(req)))
            if (!obj.optBoolean("found", false)) return@withVisionFailover null
            val x = obj.optInt("x", -1)
            val y = obj.optInt("y", -1)
            if (x in 0..1000 && y in 0..1000) x to y else null
        }
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) throw RetryableGeminiError("Gemini returned non-JSON output.")
        return try {
            JSONObject(trimmed.substring(start, end + 1))
        } catch (_: Exception) {
            throw RetryableGeminiError("Gemini returned malformed JSON.")
        }
    }

    private suspend fun request(req: Request): JSONObject = suspendCancellableCoroutine { result ->
        val call = http.newCall(req)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWithException(RetryableGeminiError("Connection interrupted. Retrying…"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val json = response.use {
                        if (!it.isSuccessful) {
                            val msg = when (it.code) {
                                400, 401, 403 -> "Gemini denied access. Check your API key and its restrictions."
                                404 -> "The Gemini model is unavailable for this key."
                                429 -> "Gemini usage limit reached. Wait for the quota cooldown before trying again."
                                else -> "Gemini request interrupted (HTTP ${it.code})."
                            }
                            throw HttpStatusError(it.code, msg)
                        }
                        val source = it.body?.source() ?: invalidResponse()
                        if (source.request(1024L * 1024)) invalidResponse()
                        val parser = JSONTokener(source.readUtf8())
                        val body = parser.nextValue() as? JSONObject ?: invalidResponse()
                        if (parser.nextClean() != '\u0000') invalidResponse()
                        body
                    }
                    result.resume(json)
                } catch (e: HttpStatusError) {
                    result.resumeWithException(e)
                } catch (e: RetryableGeminiError) {
                    result.resumeWithException(e)
                } catch (e: UserNotice) {
                    result.resumeWithException(e)
                } catch (_: Exception) {
                    result.resumeWithException(RetryableGeminiError("Incomplete response from Gemini. Retrying…"))
                }
            }
        })
    }
}

internal fun geminiRequest(key: String, body: JSONObject? = null): Request {
    if (key.isEmpty() || key.any { it !in '!'..'~' }) throw UserNotice("Enter a valid Gemini API key.")
    val request = Request.Builder().header("X-goog-api-key", key)
    if (body == null) return request.url(ENDPOINT).build()

    fun content(text: String) = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
    val input = body.getJSONArray("input").getJSONObject(0).getString("content")
    val schema = JSONObject("""{
        "type":"object", "required":["action"], "additionalProperties":false,
        "properties":{"action":{"type":"string"},"target":{"type":"integer"},"text":{"type":"string"},"sensitive":{"type":"boolean"}}
    }""")
    val format = JSONObject().put("mimeType", "APPLICATION_JSON").put("schema", schema)
    val config = JSONObject().put("responseFormat", JSONObject().put("text", format))
        .put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
        .put("maxOutputTokens", 2048)
    val payload = JSONObject().put("systemInstruction", content(body.getString("instructions")))
        .put("contents", JSONArray().put(content(input).put("role", "user")))
        .put("generationConfig", config)
    return request.url("$ENDPOINT:generateContent")
        .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
}

internal fun verifyGeminiModel(json: JSONObject) {
    val methods = json.optJSONArray("supportedGenerationMethods") ?: invalidResponse()
    if (json.opt("name") != MODEL || (0 until methods.length()).none { methods.opt(it) == "generateContent" })
        throw UserNotice("Gemini Flash is unavailable for this key.")
}

private fun invalidResponse(): Nothing = throw RetryableGeminiError("Gemini returned an empty or unexpected response. Retrying…")

internal fun geminiText(json: JSONObject): String {
    if (json.has("error") || json.optJSONObject("promptFeedback")?.has("blockReason") == true)
        invalidResponse()
    val candidates = json.optJSONArray("candidates") ?: invalidResponse()
    if (candidates.length() != 1) invalidResponse()
    val candidate = candidates.optJSONObject(0) ?: invalidResponse()
    if (candidate.opt("finishReason") != "STOP") invalidResponse()
    candidate.optJSONArray("safetyRatings")?.let { ratings ->
        if ((0 until ratings.length()).any { ratings.optJSONObject(it)?.optBoolean("blocked") == true })
            invalidResponse()
    }
    val content = candidate.optJSONObject("content") ?: invalidResponse()
    if (content.has("role") && content.opt("role") != "model") invalidResponse()
    val parts = content.optJSONArray("parts") ?: invalidResponse()
    var answer: String? = null
    for (i in 0 until parts.length()) {
        val part = parts.optJSONObject(i) ?: invalidResponse()
        if (part.opt("thought") == true) continue
        if (part.has("thought") && part.opt("thought") != false) invalidResponse()
        if (answer != null || part.has("functionCall") || part.has("executableCode")) invalidResponse()
        answer = part.opt("text") as? String ?: invalidResponse()
    }
    return answer?.takeIf { it.isNotBlank() } ?: invalidResponse()
}
