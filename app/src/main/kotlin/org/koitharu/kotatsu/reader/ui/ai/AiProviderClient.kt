package org.koitharu.kotatsu.reader.ui.ai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.koitharu.kotatsu.core.model.TranslationEngine
import org.koitharu.kotatsu.core.prefs.AppSettings
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-provider LLM client with:
 * - Zero hardcoded model names (live /models auto-discovery + ranking + auto-heal on HTTP 404)
 * - OpenAI-compatible support (Groq, OpenAI/ChatGPT, OpenRouter, Custom third-party APIs)
 * - Native Google AI Studio (Gemini) and Anthropic (Claude) support
 * - Optional compact grayscale numbered-bubble image (Set-of-Marks) vision payload
 *   with automatic fallback to text-only if a chosen model rejects image inputs
 * - Minimal rolling story-context memory so character names, genders, pronouns, and tone stay consistent
 */
class AiProviderClient(
	private val settings: AppSettings,
	private val client: OkHttpClient,
) {

	data class LlmBatchResult(
		val translations: Map<Int, String>,
		val memoryNote: String?,
	)

	private data class CachedModels(
		val models: List<String>,
		val fetchedAtMs: Long,
	)

	@Volatile
	var lastErrorMessage: String? = null
		private set

	private val json = Json { ignoreUnknownKeys = true }
	private val modelCache = ConcurrentHashMap<String, CachedModels>()
	private val jsonMedia = "application/json; charset=utf-8".toMediaType()

	private fun cacheKey(engine: TranslationEngine): String {
		val keyHash = settings.getApiKeyForEngine(engine)?.hashCode() ?: 0
		val baseUrl = effectiveBaseUrl(engine)
		return "${engine.name}:$keyHash:$baseUrl"
	}

	private fun effectiveBaseUrl(engine: TranslationEngine): String = when (engine) {
		TranslationEngine.CUSTOM -> settings.customApiBaseUrl.orEmpty()
		else -> engine.defaultBaseUrl
	}.trimEnd('/')

	fun clearModelCache() {
		modelCache.clear()
	}

	suspend fun fetchAvailableModels(
		engine: TranslationEngine,
		forceRefresh: Boolean = false,
	): List<String> = withContext(Dispatchers.IO) {
		if (!engine.isLlm) return@withContext emptyList()
		val ck = cacheKey(engine)
		if (!forceRefresh) {
			modelCache[ck]?.let { cached ->
				if (System.currentTimeMillis() - cached.fetchedAtMs < MODEL_CACHE_TTL_MS && cached.models.isNotEmpty()) {
					return@withContext cached.models
				}
			}
		}

		val apiKey = settings.getApiKeyForEngine(engine)
		val baseUrl = effectiveBaseUrl(engine)
		if (engine != TranslationEngine.CUSTOM && apiKey.isNullOrBlank()) return@withContext emptyList()
		if (baseUrl.isBlank()) return@withContext emptyList()

		val fetched = try {
			when (engine) {
				TranslationEngine.GEMINI -> fetchGeminiModels(baseUrl, apiKey.orEmpty())
				TranslationEngine.ANTHROPIC -> fetchAnthropicModels(baseUrl, apiKey.orEmpty())
				else -> fetchOpenAiCompatibleModels(baseUrl, apiKey)
			}
		} catch (e: Exception) {
			Log.w(TAG, "Failed to fetch models for $engine", e)
			emptyList()
		}

		if (fetched.isNotEmpty()) {
			val ranked = rankModels(fetched)
			modelCache[ck] = CachedModels(ranked, System.currentTimeMillis())
			ranked
		} else {
			emptyList()
		}
	}

	private fun fetchOpenAiCompatibleModels(baseUrl: String, apiKey: String?): List<String> {
		val url = if (baseUrl.endsWith("/models")) baseUrl else "$baseUrl/models"
		val builder = Request.Builder().url(url).get()
		if (!apiKey.isNullOrBlank()) {
			builder.addHeader("Authorization", "Bearer $apiKey")
		}
		client.newCall(builder.build()).execute().use { resp ->
			if (!resp.isSuccessful) {
				Log.w(TAG, "GET $url -> HTTP ${resp.code}")
				return emptyList()
			}
			val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
			val data = root["data"]?.jsonArray ?: return emptyList()
			return data.mapNotNull { elem ->
				val obj = elem.jsonObject
				val active = obj["active"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
				if (!active) return@mapNotNull null
				obj["id"]?.jsonPrimitive?.content?.trim()?.takeIf { isChatCapableModelId(it) }
			}.distinct()
		}
	}

	private fun fetchGeminiModels(baseUrl: String, apiKey: String): List<String> {
		val url = "$baseUrl/models?key=$apiKey"
		val req = Request.Builder().url(url).get().build()
		client.newCall(req).execute().use { resp ->
			if (!resp.isSuccessful) {
				Log.w(TAG, "GET Gemini models -> HTTP ${resp.code}")
				return emptyList()
			}
			val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
			val models = root["models"]?.jsonArray ?: return emptyList()
			return models.mapNotNull { elem ->
				val obj = elem.jsonObject
				val methods = obj["supportedGenerationMethods"]?.jsonArray?.mapNotNull {
					runCatching { it.jsonPrimitive.content }.getOrNull()
				}.orEmpty()
				if ("generateContent" !in methods) return@mapNotNull null
				val name = obj["name"]?.jsonPrimitive?.content?.removePrefix("models/")?.trim()
				name?.takeIf { it.isNotEmpty() && isChatCapableModelId(it) }
			}.distinct()
		}
	}

	private fun fetchAnthropicModels(baseUrl: String, apiKey: String): List<String> {
		val url = "$baseUrl/models"
		val req = Request.Builder()
			.url(url)
			.addHeader("x-api-key", apiKey)
			.addHeader("anthropic-version", ANTHROPIC_VERSION)
			.get()
			.build()
		client.newCall(req).execute().use { resp ->
			if (!resp.isSuccessful) {
				Log.w(TAG, "GET Anthropic models -> HTTP ${resp.code}")
				return emptyList()
			}
			val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
			val data = root["data"]?.jsonArray ?: return emptyList()
			return data.mapNotNull { elem ->
				elem.jsonObject["id"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
			}.distinct()
		}
	}

	private fun isChatCapableModelId(id: String): Boolean {
		val lower = id.lowercase()
		val blocked = listOf(
			"whisper", "tts", "orpheus", "prompt-guard", "safeguard",
			"embed", "moderation", "dall-e", "imagen", "audio",
			"realtime", "transcribe", "aqa", "babbage", "davinci",
		)
		return blocked.none { it in lower }
	}

	private fun rankModels(models: List<String>): List<String> {
		fun score(id: String): Int {
			val l = id.lowercase()
			return when {
				// Prefer strong multimodal/general translation models automatically
				"gemini-2.5-flash" in l -> 100
				"gemini-2.5-pro" in l -> 98
				"gemini-2.0-flash" in l -> 94
				"claude-sonnet-4" in l || "claude-3-7-sonnet" in l -> 99
				"claude-3-5-sonnet" in l -> 96
				"claude-3-5-haiku" in l || "haiku-4" in l -> 92
				"gpt-4.1" in l && "mini" !in l -> 97
				"gpt-4o" in l && "mini" !in l -> 96
				"gpt-oss-120b" in l -> 95
				"gpt-5" in l -> 99
				"gpt-4.1-mini" in l || "gpt-4o-mini" in l -> 91
				"vision" in l -> 90
				"flash" in l -> 88
				"sonnet" in l -> 87
				"120b" in l || "70b" in l || "72b" in l -> 85
				"deepseek" in l -> 82
				"qwen" in l -> 78
				"llama" in l && "guard" !in l -> 76
				"pro" in l -> 75
				"20b" in l || "27b" in l || "32b" in l -> 70
				"mini" in l || "lite" in l -> 60
				else -> 40
			}
		}
		return models.sortedWith(compareByDescending<String> { score(it) }.thenBy { it })
	}

	private suspend fun resolveActiveModel(engine: TranslationEngine, forceRefresh: Boolean = false): String? {
		if (!forceRefresh) {
			settings.getSelectedModelForEngine(engine)?.let { return it }
		}
		val models = fetchAvailableModels(engine, forceRefresh = forceRefresh)
		val best = models.firstOrNull() ?: return null
		settings.setSelectedModelForEngine(engine, best)
		return best
	}

	suspend fun translateBatch(
		engine: TranslationEngine,
		sourceLanguageName: String,
		targetLanguageName: String,
		isJapaneseSource: Boolean,
		items: List<Pair<Int, String>>,
		storyMemory: String,
		numberedImageBase64: String?,
	): LlmBatchResult? = withContext(Dispatchers.IO) {
		lastErrorMessage = null
		if (items.isEmpty() || !engine.isLlm) return@withContext null
		val apiKey = settings.getApiKeyForEngine(engine)
		val baseUrl = effectiveBaseUrl(engine)
		if (engine != TranslationEngine.CUSTOM && apiKey.isNullOrBlank()) {
			lastErrorMessage = "${engine.name}: missing API key"
			return@withContext null
		}
		if (baseUrl.isBlank()) {
			lastErrorMessage = "${engine.name}: missing base URL"
			return@withContext null
		}

		var model = resolveActiveModel(engine)
		if (model.isNullOrBlank()) {
			lastErrorMessage = "${engine.name}: could not fetch models (check API key/URL)"
			return@withContext null
		}
		val useImageInitially = settings.isAiVisionModeEnabled && !numberedImageBase64.isNullOrBlank()

		val systemPrompt = buildSystemPrompt(
			sourceLanguageName = sourceLanguageName,
			targetLanguageName = targetLanguageName,
			isJapaneseSource = isJapaneseSource,
			hasImage = useImageInitially,
			storyMemory = storyMemory,
		)
		val userJson = buildJsonObject {
			putJsonArray("items") {
				items.forEach { (id, text) ->
					add(buildJsonObject {
						put("i", id)
						put("t", text)
					})
				}
			}
		}.toString()

		// Attempt 1: chosen model (+ vision image if enabled)
		val first = executeRequest(engine, baseUrl, apiKey, model, systemPrompt, userJson, if (useImageInitially) numberedImageBase64 else null)
		if (first.result != null) return@withContext first.result

		// Auto-heal HTTP 404 (deprecated/renamed model): refresh /models, pick best live model, retry once
		if (first.httpCode == 404) {
			Log.w(TAG, "Model '$model' returned 404 on $engine; auto-refreshing /models")
			val freshModel = resolveActiveModel(engine, forceRefresh = true)
			if (!freshModel.isNullOrBlank() && freshModel != model) {
				model = freshModel
				val retryModel = executeRequest(engine, baseUrl, apiKey, model, systemPrompt, userJson, if (useImageInitially) numberedImageBase64 else null)
				if (retryModel.result != null) return@withContext retryModel.result
				// Fallback to text-only if the newly selected model rejects image input
				if (useImageInitially && retryModel.httpCode in IMAGE_UNSUPPORTED_CODES) {
					val textPrompt = buildSystemPrompt(sourceLanguageName, targetLanguageName, isJapaneseSource, false, storyMemory)
					return@withContext executeRequest(engine, baseUrl, apiKey, model, textPrompt, userJson, null).result
				}
			}
		}

		// Graceful fallback: if model is text-only and rejected the image payload, retry without image
		if (useImageInitially && first.httpCode in IMAGE_UNSUPPORTED_CODES) {
			Log.i(TAG, "Model '$model' rejected image input (HTTP ${first.httpCode}); retrying text-only")
			val textPrompt = buildSystemPrompt(sourceLanguageName, targetLanguageName, isJapaneseSource, false, storyMemory)
			return@withContext executeRequest(engine, baseUrl, apiKey, model, textPrompt, userJson, null).result
		}

		null
	}

	private fun buildSystemPrompt(
		sourceLanguageName: String,
		targetLanguageName: String,
		isJapaneseSource: Boolean,
		hasImage: Boolean,
		storyMemory: String,
	): String {
		val furiganaHint = if (isJapaneseSource) {
			"Ignore furigana beside kanji and mentally rejoin vertical columns."
		} else {
			"Fix minor OCR artifacts."
		}
		val visionHint = if (hasImage) {
			"IMAGE-FIRST MODE: The attached grayscale manga page has red numbered badges (1, 2, ...) matching each item id `i`. Read the ACTUAL $sourceLanguageName text directly inside the speech bubble beside badge `i` in the image—treat the supplied `t` OCR text ONLY as a noisy fallback hint (OCR frequently misreads kanji and mixes furigana). Use the speaker's face, gender, expression, held objects, bubble tail, and scene to determine exact meaning (for example, これやる while handing something over means \"Here, take this\", not \"I'll do it\")."
		} else {
			"Infer speaker tone, gender, and pronouns from dialogue flow."
		}
		val memorySection = if (storyMemory.isNotBlank()) {
			"\nPrior story context (names/pronouns/scene):\n$storyMemory"
		} else ""

		return buildString {
			append("You are an expert manga localizer. Translate $sourceLanguageName dialogue into natural, idiomatic, spoken $targetLanguageName that reads like professional comic lettering—never stiff word-for-word phrasing. Keep lines concise to fit inside speech bubbles. ")
			append(furiganaHint)
			append(' ')
			append(visionHint)
			append(" If an item is already in $targetLanguageName, return it unchanged. ")
			append("Reply ONLY with JSON: {\"t\":[{\"i\":1,\"s\":\"...\"}],\"m\":\"<=25-word updated character/pronoun/scene note\"}.")
			append(memorySection)
		}
	}

	private data class RequestAttempt(
		val result: LlmBatchResult?,
		val httpCode: Int,
	)

	private fun executeRequest(
		engine: TranslationEngine,
		baseUrl: String,
		apiKey: String?,
		model: String,
		systemPrompt: String,
		userJson: String,
		imageBase64: String?,
	): RequestAttempt = try {
		when (engine) {
			TranslationEngine.GEMINI -> callGemini(baseUrl, apiKey.orEmpty(), model, systemPrompt, userJson, imageBase64)
			TranslationEngine.ANTHROPIC -> callAnthropic(baseUrl, apiKey.orEmpty(), model, systemPrompt, userJson, imageBase64)
			else -> callOpenAiCompatible(baseUrl, apiKey, model, systemPrompt, userJson, imageBase64)
		}
	} catch (e: Exception) {
		Log.w(TAG, "Translation call failed for $engine ($model)", e)
		RequestAttempt(null, -1)
	}

	private fun callOpenAiCompatible(
		baseUrl: String,
		apiKey: String?,
		model: String,
		systemPrompt: String,
		userJson: String,
		imageBase64: String?,
		useResponseFormat: Boolean = true,
	): RequestAttempt {
		val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
		val body = buildJsonObject {
			put("model", model)
			if (useResponseFormat) {
				put("response_format", buildJsonObject { put("type", "json_object") })
			}
			putJsonArray("messages") {
				add(buildJsonObject {
					put("role", "system")
					put("content", systemPrompt)
				})
				if (!imageBase64.isNullOrBlank()) {
					add(buildJsonObject {
						put("role", "user")
						putJsonArray("content") {
							add(buildJsonObject {
								put("type", "text")
								put("text", userJson)
							})
							add(buildJsonObject {
								put("type", "image_url")
								put("image_url", buildJsonObject {
									put("url", "data:image/jpeg;base64,$imageBase64")
									put("detail", "auto")
								})
							})
						}
					})
				} else {
					add(buildJsonObject {
						put("role", "user")
						put("content", userJson)
					})
				}
			}
		}
		val reqBuilder = Request.Builder()
			.url(url)
			.post(body.toString().toRequestBody(jsonMedia))
		if (!apiKey.isNullOrBlank()) {
			reqBuilder.addHeader("Authorization", "Bearer $apiKey")
		}
		if (baseUrl.contains("openrouter.ai", ignoreCase = true)) {
			reqBuilder.addHeader("HTTP-Referer", "https://github.com/salmanbappi/Tsukimi")
			reqBuilder.addHeader("X-Title", "Tsukimi")
		}
		client.newCall(reqBuilder.build()).execute().use { resp ->
			val rawBody = resp.body?.string().orEmpty()
			if (!resp.isSuccessful) {
				Log.w(TAG, "OpenAI-compat HTTP ${resp.code} for $model: ${rawBody.take(220)}")
				// Many OpenAI-compatible/custom endpoints reject response_format: json_object with HTTP 400
				if (resp.code == 400 && useResponseFormat && imageBase64.isNullOrBlank()) {
					return callOpenAiCompatible(baseUrl, apiKey, model, systemPrompt, userJson, null, useResponseFormat = false)
				}
				lastErrorMessage = formatHttpError(baseUrl, resp.code, rawBody)
				return RequestAttempt(null, resp.code)
			}
			val root = json.parseToJsonElement(rawBody).jsonObject
			val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
				?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content
				?: return RequestAttempt(null, resp.code)
			return RequestAttempt(parseBatchJson(content), resp.code)
		}
	}

	private fun formatHttpError(label: String, code: Int, rawBody: String): String {
		val host = when {
			label.contains("groq", true) -> "Groq"
			label.contains("openai", true) -> "OpenAI"
			label.contains("openrouter", true) -> "OpenRouter"
			label.contains("anthropic", true) -> "Anthropic"
			label.contains("googleapis", true) -> "Gemini"
			else -> "API"
		}
		val reason = when (code) {
			401, 403 -> "invalid or unauthorized API key"
			404 -> "model or endpoint not found"
			429 -> "rate limited / quota exceeded"
			else -> rawBody.take(80).replace('\n', ' ').trim()
		}
		return "$host HTTP $code: $reason"
	}

	private fun callGemini(
		baseUrl: String,
		apiKey: String,
		model: String,
		systemPrompt: String,
		userJson: String,
		imageBase64: String?,
	): RequestAttempt {
		val url = "$baseUrl/models/$model:generateContent?key=$apiKey"
		val body = buildJsonObject {
			put("systemInstruction", buildJsonObject {
				putJsonArray("parts") {
					add(buildJsonObject { put("text", systemPrompt) })
				}
			})
			putJsonArray("contents") {
				add(buildJsonObject {
					put("role", "user")
					putJsonArray("parts") {
						add(buildJsonObject { put("text", userJson) })
						if (!imageBase64.isNullOrBlank()) {
							add(buildJsonObject {
								put("inline_data", buildJsonObject {
									put("mime_type", "image/jpeg")
									put("data", imageBase64)
								})
							})
						}
					}
				})
			}
			put("generationConfig", buildJsonObject {
				put("responseMimeType", "application/json")
			})
		}
		val req = Request.Builder()
			.url(url)
			.post(body.toString().toRequestBody(jsonMedia))
			.build()
		client.newCall(req).execute().use { resp ->
			val rawBody = resp.body?.string().orEmpty()
			if (!resp.isSuccessful) {
				Log.w(TAG, "Gemini HTTP ${resp.code} for $model: ${rawBody.take(220)}")
				lastErrorMessage = formatHttpError(baseUrl, resp.code, rawBody)
				return RequestAttempt(null, resp.code)
			}
			val root = json.parseToJsonElement(rawBody).jsonObject
			val content = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
				?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
				?.get("text")?.jsonPrimitive?.content
				?: return RequestAttempt(null, resp.code)
			return RequestAttempt(parseBatchJson(content), resp.code)
		}
	}

	private fun callAnthropic(
		baseUrl: String,
		apiKey: String,
		model: String,
		systemPrompt: String,
		userJson: String,
		imageBase64: String?,
	): RequestAttempt {
		val url = "$baseUrl/messages"
		val body = buildJsonObject {
			put("model", model)
			put("max_tokens", 1024)
			put("system", systemPrompt)
			putJsonArray("messages") {
				add(buildJsonObject {
					put("role", "user")
					putJsonArray("content") {
						if (!imageBase64.isNullOrBlank()) {
							add(buildJsonObject {
								put("type", "image")
								put("source", buildJsonObject {
									put("type", "base64")
									put("media_type", "image/jpeg")
									put("data", imageBase64)
								})
							})
						}
						add(buildJsonObject {
							put("type", "text")
							put("text", userJson)
						})
					}
				})
			}
		}
		val req = Request.Builder()
			.url(url)
			.addHeader("x-api-key", apiKey)
			.addHeader("anthropic-version", ANTHROPIC_VERSION)
			.post(body.toString().toRequestBody(jsonMedia))
			.build()
		client.newCall(req).execute().use { resp ->
			val rawBody = resp.body?.string().orEmpty()
			if (!resp.isSuccessful) {
				Log.w(TAG, "Anthropic HTTP ${resp.code} for $model: ${rawBody.take(220)}")
				lastErrorMessage = formatHttpError(baseUrl, resp.code, rawBody)
				return RequestAttempt(null, resp.code)
			}
			val root = json.parseToJsonElement(rawBody).jsonObject
			val content = root["content"]?.jsonArray?.firstOrNull()?.jsonObject
				?.get("text")?.jsonPrimitive?.content
				?: return RequestAttempt(null, resp.code)
			return RequestAttempt(parseBatchJson(content), resp.code)
		}
	}

	private fun parseBatchJson(raw: String): LlmBatchResult? {
		val cleaned = extractJsonObject(raw) ?: return null
		return try {
			val obj: JsonObject = json.parseToJsonElement(cleaned).jsonObject
			val map = mutableMapOf<Int, String>()
			val arr: JsonArray? = obj["t"]?.jsonArray ?: obj["translations"]?.jsonArray
			if (arr != null) {
				arr.forEachIndexed { idx, elem ->
					if (elem is JsonObject) {
						val id = elem["i"]?.jsonPrimitive?.intOrNull ?: (idx + 1)
						val text = elem["s"]?.jsonPrimitive?.content?.trim()
						if (!text.isNullOrBlank()) map[id] = text
					} else {
						val text = runCatching { elem.jsonPrimitive.content.trim() }.getOrNull()
						if (!text.isNullOrBlank()) map[idx + 1] = text
					}
				}
			}
			if (map.isEmpty()) return null
			val note = obj["m"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
			LlmBatchResult(map, note)
		} catch (e: Exception) {
			Log.w(TAG, "Failed to parse LLM JSON: ${cleaned.take(180)}", e)
			null
		}
	}

	private fun extractJsonObject(raw: String): String? {
		var s = raw.trim()
		if (s.startsWith("```")) {
			s = s.substringAfter('\n', s)
			if (s.endsWith("```")) s = s.dropLast(3)
			s = s.trim()
		}
		val start = s.indexOf('{')
		val end = s.lastIndexOf('}')
		if (start < 0 || end <= start) return null
		return s.substring(start, end + 1)
	}

	companion object {
		private const val TAG = "AiProviderClient"
		private const val ANTHROPIC_VERSION = "2023-06-01"
		private const val MODEL_CACHE_TTL_MS = 30L * 60L * 1000L
		private val IMAGE_UNSUPPORTED_CODES = setOf(400, 415, 422)
	}
}
