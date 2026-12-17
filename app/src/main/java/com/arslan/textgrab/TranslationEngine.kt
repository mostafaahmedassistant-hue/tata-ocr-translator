package com.arslan.textgrab

import android.content.Context
import androidx.annotation.StringRes
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TranslationRequest(
    val texts: List<String>,

    val sources: List<String>,
    val target: String,

    val onPrepare: () -> Unit = {},
    val onPartial: (Int, String) -> Unit = { _, _ -> },
    // Called once per cloud request with its token usage, or null when the
    // response carried no usage block (request still counts against quota).
    val onUsage: (TokenUsage?) -> Unit = {},
)

class TokenUsage(val prompt: Int?, val candidates: Int?, val total: Int?)

// Gemini quota bookkeeping: session totals in memory, today + all-time
// totals in private prefs (today resets by local date). Daily limits are
// editable estimates — Google free limits vary by model/account. Counts
// only — the API key is never stored or logged here.
object GeminiQuota {
    class Totals(val requests: Long, val prompt: Long, val candidates: Long, val total: Long)

    private const val PREFS = "gemini_quota"
    const val DEFAULT_DAILY_REQUESTS = 250L
    const val DEFAULT_DAILY_TOKENS = 1_000_000L
    private var sRequests = 0L; private var sPrompt = 0L
    private var sCandidates = 0L; private var sTotal = 0L

    @Synchronized
    fun record(context: Context, usage: TokenUsage?): Totals {
        sRequests++
        sPrompt += usage?.prompt ?: 0; sCandidates += usage?.candidates ?: 0
        sTotal += usage?.total ?: 0
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ensureDay(p)
        p.edit()
            .putLong("requests", p.getLong("requests", 0) + 1)
            .putLong("prompt", p.getLong("prompt", 0) + (usage?.prompt ?: 0))
            .putLong("candidates", p.getLong("candidates", 0) + (usage?.candidates ?: 0))
            .putLong("total", p.getLong("total", 0) + (usage?.total ?: 0))
            .putLong("day_requests", p.getLong("day_requests", 0) + 1)
            .putLong("day_prompt", p.getLong("day_prompt", 0) + (usage?.prompt ?: 0))
            .putLong("day_candidates", p.getLong("day_candidates", 0) + (usage?.candidates ?: 0))
            .putLong("day_total", p.getLong("day_total", 0) + (usage?.total ?: 0))
            .apply()
        return session()
    }

    @Synchronized
    fun session() = Totals(sRequests, sPrompt, sCandidates, sTotal)

    fun allTime(context: Context): Totals {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Totals(p.getLong("requests", 0), p.getLong("prompt", 0),
            p.getLong("candidates", 0), p.getLong("total", 0))
    }

    private fun todayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    private fun ensureDay(p: android.content.SharedPreferences) {
        if (p.getString("day_date", null) != todayKey()) {
            p.edit().putString("day_date", todayKey())
                .putLong("day_requests", 0).putLong("day_prompt", 0)
                .putLong("day_candidates", 0).putLong("day_total", 0).apply()
        }
    }

    @Synchronized
    fun today(context: Context): Totals {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ensureDay(p)
        return Totals(p.getLong("day_requests", 0), p.getLong("day_prompt", 0),
            p.getLong("day_candidates", 0), p.getLong("day_total", 0))
    }

    fun limits(context: Context): Pair<Long, Long> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var req = p.getLong("limit_requests", DEFAULT_DAILY_REQUESTS)
        // v8 phone showed 100000 daily requests (field mixup); no free tier
        // is anywhere near that, so treat absurd saved values as the bug
        // and reset to the default instead of showing ~0% forever.
        if (req < 1 || req > 10_000) {
            req = DEFAULT_DAILY_REQUESTS
            p.edit().putLong("limit_requests", req).apply()
        }
        return req to p.getLong("limit_tokens", DEFAULT_DAILY_TOKENS).coerceAtLeast(1)
    }

    fun setLimits(context: Context, requests: Long, tokens: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("limit_requests", requests.coerceAtLeast(1))
            .putLong("limit_tokens", tokens.coerceAtLeast(1)).apply()
    }

    private fun pct(part: Long, limit: Long): String =
        String.format(java.util.Locale.US, "%.1f%%", part * 100.0 / limit.coerceAtLeast(1))

    private fun num(n: Long): String = String.format(java.util.Locale.US, "%,d", n)

    fun todayLine(context: Context): String {
        val t = today(context); val (reqLimit, tokLimit) = limits(context)
        return "today ${pct(t.requests, reqLimit)} of daily requests (${t.requests}/$reqLimit) \u2022 " +
            "${pct(t.total, tokLimit)} of token budget (${num(t.total)}/${num(tokLimit)})"
    }

    fun summary(context: Context): String {
        val s = session(); val a = allTime(context); val t = today(context)
        val (reqLimit, tokLimit) = limits(context)
        return "Gemini quota\n" +
            "Today: ${pct(t.requests, reqLimit)} of daily requests (${t.requests}/$reqLimit) \u2022 " +
            "${pct(t.total, tokLimit)} of token budget (${num(t.total)}/${num(tokLimit)} tokens)\n" +
            "Session: ${s.requests} requests \u2022 ${num(s.total)} tokens (in ${num(s.prompt)} / out ${num(s.candidates)})\n" +
            "All-time: ${a.requests} requests \u2022 ${num(a.total)} tokens (in ${num(a.prompt)} / out ${num(a.candidates)})\n" +
            "Daily limits are editable estimates; Google free limits vary by model/account."
    }
}

interface TranslationEngine {
    suspend fun translate(request: TranslationRequest): List<String>
}

class TranslationException(message: String, cause: Throwable? = null) : Exception(message, cause)

object EngineSettings {
    const val ON_DEVICE = "on_device"
    const val DEEPL = "deepl"
    const val GOOGLE = "google"
    const val OPENAI = "openai"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"

    class Preset(val label: String, val endpoint: String, val model: String)

    class Info(
        val id: String,
        @get:StringRes val title: Int,
        @get:StringRes val summary: Int,
        val needsKey: Boolean,
        val hasEndpoint: Boolean,
        val hasModel: Boolean,
        val defaultEndpoint: String = "",
        val defaultModel: String = "",
        @get:StringRes val keyHelp: Int = 0,
        val presets: List<Preset> = emptyList(),
    ) {
        val isCloud get() = needsKey
    }

    val engines: List<Info> = listOf(
        Info(
            id = ON_DEVICE,
            title = R.string.engine_on_device,
            summary = R.string.engine_on_device_summary,
            needsKey = false, hasEndpoint = false, hasModel = false,
        ),
        Info(
            id = GEMINI,
            title = R.string.engine_gemini,
            summary = R.string.engine_gemini_summary,
            needsKey = true, hasEndpoint = true, hasModel = true,
            defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta/openai",
            defaultModel = "gemini-3.5-flash-lite",
            keyHelp = R.string.engine_key_help_gemini,
        ),
        Info(
            id = DEEPL,
            title = R.string.engine_deepl,
            summary = R.string.engine_deepl_summary,
            needsKey = true, hasEndpoint = true, hasModel = false,
            defaultEndpoint = "",
            keyHelp = R.string.engine_key_help_deepl,
        ),
        Info(
            id = GOOGLE,
            title = R.string.engine_google,
            summary = R.string.engine_google_summary,
            needsKey = true, hasEndpoint = true, hasModel = false,
            defaultEndpoint = "https://translation.googleapis.com/language/translate/v2",
            keyHelp = R.string.engine_key_help_google,
        ),
        Info(
            id = OPENAI,
            title = R.string.engine_openai,
            summary = R.string.engine_openai_summary,
            needsKey = true, hasEndpoint = true, hasModel = true,
            defaultEndpoint = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
            keyHelp = R.string.engine_key_help_openai,

            presets = listOf(
                Preset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
                Preset("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
                Preset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
                Preset("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
                Preset("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
                Preset("Mistral", "https://api.mistral.ai/v1", "mistral-small-latest"),
                Preset("Together", "https://api.together.xyz/v1", "meta-llama/Llama-3.3-70B-Instruct-Turbo"),
                Preset("Ollama", "http://localhost:11434/v1", "llama3.1"),
                Preset("LM Studio", "http://localhost:1234/v1", "local-model"),
            ),
        ),
        Info(
            id = ANTHROPIC,
            title = R.string.engine_anthropic,
            summary = R.string.engine_anthropic_summary,
            needsKey = true, hasEndpoint = true, hasModel = true,
            defaultEndpoint = "https://api.anthropic.com/v1/messages",
            defaultModel = "claude-haiku-4-5-20251001",
            keyHelp = R.string.engine_key_help_anthropic,
            presets = listOf(
                Preset("Haiku 4.5", "https://api.anthropic.com/v1/messages", "claude-haiku-4-5-20251001"),
                Preset("Sonnet 5", "https://api.anthropic.com/v1/messages", "claude-sonnet-5"),
            ),
        ),
    )

    fun info(id: String): Info = engines.firstOrNull { it.id == id } ?: engines.first()

    class Config(val endpoint: String, val model: String, val key: String) {
        val hasKey get() = key.isNotBlank()

        val isLocal get() = LOCAL.containsMatchIn(endpoint)
    }

    private const val PREFS = "translate_engines"
    private const val KEY_SELECTED = "selected"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun selectedId(context: Context): String =
        prefs(context).getString(KEY_SELECTED, ON_DEVICE)
            ?.takeIf { id -> engines.any { it.id == id } } ?: ON_DEVICE

    fun selected(context: Context): Info = info(selectedId(context))

    fun select(context: Context, id: String) {
        prefs(context).edit().putString(KEY_SELECTED, id).apply()
    }

    // Models Google has retired for new users (404 on 2026-12-17 log):
    // a saved pref equal to one of these was our old default, not a user
    // choice worth keeping, so migrate it to the current default.
    private val DEAD_MODELS = mapOf("gemini-2.5-flash" to "gemini-3.5-flash-lite")

    fun config(context: Context, id: String): Config {
        val info = info(id)
        val p = prefs(context)
        var savedModel = p.getString("$id.model", null)?.takeIf { it.isNotBlank() }
        val migrated = savedModel?.let { DEAD_MODELS[it.trim().lowercase()] }
        if (migrated != null) {
            savedModel = migrated
            p.edit().putString("$id.model", migrated).apply()
        }
        return Config(
            endpoint = p.getString("$id.endpoint", null)?.takeIf { it.isNotBlank() } ?: info.defaultEndpoint,
            model = savedModel ?: info.defaultModel,
            key = p.getString("$id.key", null).orEmpty(),
        )
    }

    fun saveConfig(context: Context, id: String, endpoint: String, model: String, key: String) {
        prefs(context).edit()
            .putString("$id.endpoint", endpoint.trim())
            .putString("$id.model", model.trim())
            .putString("$id.key", key.trim())
            .apply()
    }

    fun clear(context: Context, id: String) {
        prefs(context).edit()
            .remove("$id.endpoint").remove("$id.model").remove("$id.key").apply()
    }

    fun isReady(context: Context, id: String): Boolean =
        isUsable(info(id), config(context, id))

    fun isUsable(info: Info, config: Config): Boolean =
        !info.needsKey || config.hasKey || config.isLocal

    private val LOCAL = Regex(
        """^https?://(localhost|127\.0\.0\.1|10\.0\.2\.2|\[::1])([:/]|$)""",
        RegexOption.IGNORE_CASE
    )

    fun engine(context: Context, id: String = selectedId(context)): TranslationEngine {
        val info = info(id)
        val config = config(context, id)
        if (!isUsable(info, config)) {
            throw TranslationException(
                context.getString(R.string.engine_needs_key, context.getString(info.title))
            )
        }
        return when (id) {
            DEEPL -> DeepLEngine(config)
            GOOGLE -> GoogleTranslateEngine(config)
            OPENAI, GEMINI -> OpenAiEngine(config)
            ANTHROPIC -> AnthropicEngine(config)
            else -> MlKitEngine
        }
    }
}

internal object Http {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 90_000

    suspend fun postJson(url: String, headers: Map<String, String>, body: String): String =
        withContext(Dispatchers.IO) {
            val connection = try {
                URL(url).openConnection() as HttpURLConnection
            } catch (e: Exception) {
                throw TranslationException(badUrl(url), e)
            }
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json")
                for ((name, value) in headers) connection.setRequestProperty(name, value)
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (status !in 200..299) throw TranslationException(describe(status, text))
                text
            } catch (e: TranslationException) {
                throw e
            } catch (e: IOException) {
                throw TranslationException("Network error: ${e.message ?: e.javaClass.simpleName}", e)
            } finally {
                connection.disconnect()
            }
        }

    private fun badUrl(url: String) = "Invalid endpoint: $url"

    private fun describe(status: Int, body: String): String {
        val detail = detail(body)
        val reason = when (status) {
            400 -> "Request rejected"
            401, 403 -> "API key rejected"
            404 -> "Endpoint not found"
            413 -> "Too much text for one request"
            429 -> "Rate limit or quota reached"
            456 -> "Translation quota exhausted"
            in 500..599 -> "The service is having trouble"
            else -> "HTTP $status"
        }
        return if (detail.isEmpty()) "$reason ($status)" else "$reason ($status): $detail"
    }

    private fun detail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val message = runCatching {
            val json = org.json.JSONObject(trimmed)
            val error = json.opt("error")
            when (error) {
                is org.json.JSONObject -> error.optString("message").ifEmpty { error.toString() }
                is String -> error
                else -> json.optString("message")
            }
        }.getOrNull().orEmpty().ifEmpty { trimmed }
        return message.take(200)
    }
}
