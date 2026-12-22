package org.koitharu.kotatsu.reader.ui.ai

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import android.util.Log
import android.util.LruCache
import java.io.ByteArrayOutputStream
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import org.koitharu.kotatsu.core.model.TranslationEngine
import org.koitharu.kotatsu.core.network.BaseHttpClient
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.reader.ui.upscale.ImageUpscalerEngine
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface AiEntryPoint {
	fun aiFeatureManager(): AiFeatureManager
	fun appSettings(): AppSettings
	fun imageUpscalerEngine(): ImageUpscalerEngine
}

@Singleton
class AiFeatureManager @Inject constructor(
	@ApplicationContext private val context: Context,
	private val settings: AppSettings,
	@BaseHttpClient private val client: OkHttpClient
) : SharedPreferences.OnSharedPreferenceChangeListener {

	private val json = Json { ignoreUnknownKeys = true }
	// Dedicated clean HTTP client without manga scraper interceptors (CloudFlareInterceptor,
	// RateLimitInterceptor, manga CookieJar) so DeepL / Groq / OpenAI / Gemini / Anthropic
	// API requests never stall, get rate-limited internally, or leak scraper headers.
	private val apiClient = OkHttpClient.Builder()
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(45, TimeUnit.SECONDS)
		.writeTimeout(30, TimeUnit.SECONDS)
		.build()
	private val providerClient = AiProviderClient(settings, apiClient)
	private val _translationErrors = MutableSharedFlow<String>(extraBufferCapacity = 4)
	val translationErrors: SharedFlow<String> = _translationErrors.asSharedFlow()
	private val recognizers = mutableMapOf<String, TextRecognizer>()
	private val chapterMemories = LruCache<String, LinkedHashMap<Int, String>>(12)

	suspend fun fetchAvailableModels(
		engine: TranslationEngine,
		forceRefresh: Boolean = true,
	): List<String> = providerClient.fetchAvailableModels(engine, forceRefresh)
	private val languageIdentifier by lazy {
		LanguageIdentification.getClient(
			LanguageIdentificationOptions.Builder()
				.setConfidenceThreshold(0.55f)
				.build()
		)
	}

	private fun getRecognizer(sourceLang: String): TextRecognizer {
		return synchronized(recognizers) {
			recognizers.getOrPut(sourceLang) {
				when (sourceLang) {
					"ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
					"zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
					"la", "en", "fr", "es", "de", "it" -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
					else -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
				}
			}
		}
	}

	private fun toMlKitLanguageOrNull(code: String): String? {
		return when (code.lowercase().substringBefore('-')) {
			"ja" -> TranslateLanguage.JAPANESE
			"ko" -> TranslateLanguage.KOREAN
			"zh" -> TranslateLanguage.CHINESE
			"fr" -> TranslateLanguage.FRENCH
			"es" -> TranslateLanguage.SPANISH
			"de" -> TranslateLanguage.GERMAN
			"it" -> TranslateLanguage.ITALIAN
			"ru" -> TranslateLanguage.RUSSIAN
			"pt" -> TranslateLanguage.PORTUGUESE
			"en" -> TranslateLanguage.ENGLISH
			else -> TranslateLanguage.fromLanguageTag(code.lowercase().substringBefore('-'))
		}
	}

	private fun toMlKitLanguage(code: String): String {
		return when (code.lowercase().substringBefore('-')) {
			"ko" -> TranslateLanguage.KOREAN
			"zh" -> TranslateLanguage.CHINESE
			"fr" -> TranslateLanguage.FRENCH
			"es" -> TranslateLanguage.SPANISH
			"de" -> TranslateLanguage.GERMAN
			"it" -> TranslateLanguage.ITALIAN
			"ru" -> TranslateLanguage.RUSSIAN
			"pt" -> TranslateLanguage.PORTUGUESE
			"en", "la" -> TranslateLanguage.ENGLISH
			else -> TranslateLanguage.JAPANESE
		}
	}

	private fun normalizeOcrText(raw: String, sourceLang: String): String {
		val lang = sourceLang.lowercase().substringBefore('-')
		return if (lang == "ja" || lang == "zh") {
			raw.replace(Regex("[\\r\\n\\s]+"), "").trim()
		} else {
			raw.replace(Regex("[\\r\\n\\s]+"), " ").trim()
		}
	}

	private fun hasExpectedScript(text: String, sourceLang: String): Boolean {
		return when (sourceLang.lowercase().substringBefore('-')) {
			"ja" -> text.any { c ->
				c in '\u3040'..'\u309F' || // Hiragana
					c in '\u30A0'..'\u30FF' || // Katakana
					c in '\u4E00'..'\u9FFF' || // CJK Kanji
					c in '\u3400'..'\u4DBF'    // CJK Extension A
			}
			"ko" -> text.any { c ->
				c in '\uAC00'..'\uD7AF' || // Hangul Syllables
					c in '\u1100'..'\u11FF' || // Hangul Jamo
					c in '\u3130'..'\u318F'    // Hangul Compat Jamo
			}
			"zh" -> text.any { c ->
				c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF'
			}
			else -> text.any { it.isLetter() }
		}
	}

	private fun isPureNoiseOrPunctuation(text: String): Boolean {
		return text.none { it.isLetter() }
	}

	private fun isLikelyLatinAlreadyTarget(text: String, sourceLang: String, targetLang: String): Boolean {
		val target = targetLang.lowercase().substringBefore('-')
		val src = sourceLang.lowercase().substringBefore('-')
		if (target == "en" && (src == "ja" || src == "ko" || src == "zh") && !hasExpectedScript(text, src)) {
			// Text has no CJK/Hangul characters at all in a CJK manga page (e.g. English text or OCR ASCII noise)
			return true
		}
		var cjkOrHangul = 0
		var latin = 0
		for (c in text) {
			when {
				c in '\u3040'..'\u30FF' || c in '\u4E00'..'\u9FFF' || c in '\uAC00'..'\uD7AF' -> cjkOrHangul++
				(c in 'a'..'z' || c in 'A'..'Z' || c in '\u00C0'..'\u024F') -> latin++
			}
		}
		return target == "en" && cjkOrHangul == 0 && latin > 0
	}

	private suspend fun detectLanguageCode(text: String): String? {
		if (text.length < 3) return null
		return try {
			val code = languageIdentifier.identifyLanguage(text).await()
			if (code.isNullOrBlank() || code == "und") null else code.lowercase().substringBefore('-')
		} catch (e: Exception) {
			null
		}
	}

	suspend fun isLocalModelDownloaded(
		sourceLang: String = settings.aiSourceLang,
		targetLang: String = settings.aiTargetLang,
	): Boolean = withContext(Dispatchers.IO) {
		try {
			val mgr = RemoteModelManager.getInstance()
			val srcModel = TranslateRemoteModel.Builder(toMlKitLanguage(sourceLang)).build()
			val dstModel = TranslateRemoteModel.Builder(toMlKitLanguage(targetLang)).build()
			mgr.isModelDownloaded(srcModel).await() && mgr.isModelDownloaded(dstModel).await()
		} catch (e: Exception) {
			Log.e("AiFeatureManager", "Failed to check ML Kit model state", e)
			false
		}
	}

	suspend fun downloadLocalModel(
		sourceLang: String = settings.aiSourceLang,
		targetLang: String = settings.aiTargetLang,
	): Result<Unit> = withContext(Dispatchers.IO) {
		runCatching {
			val src = toMlKitLanguage(sourceLang)
			val dst = toMlKitLanguage(targetLang)
			val options = TranslatorOptions.Builder()
				.setSourceLanguage(src)
				.setTargetLanguage(dst)
				.build()
			val translator = Translation.getClient(options)
			try {
				val conditions = DownloadConditions.Builder().build()
				translator.downloadModelIfNeeded(conditions).await()
			} finally {
				translator.close()
			}
			Unit
		}.onFailure { e ->
			Log.e("AiFeatureManager", "ML Kit model download failed", e)
		}
	}
	
	private val translationCache = LruCache<String, List<TranslatedBlock>>(50)
	private val translationMutexes = mutableMapOf<String, Mutex>()
	private val globalMutex = Mutex()

	init {
		settings.subscribe(this)
	}

	override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
		when (key) {
			AppSettings.KEY_AI_TRANSLATION,
			AppSettings.KEY_AI_AUTO_TRANSLATION,
			AppSettings.KEY_AI_TRANSLATION_ENGINE,
			AppSettings.KEY_AI_TRANSLATION_DEEPL_KEY,
			AppSettings.KEY_AI_TRANSLATION_GROQ_KEY,
			AppSettings.KEY_AI_TRANSLATION_OPENAI_KEY,
			AppSettings.KEY_AI_TRANSLATION_GEMINI_KEY,
			AppSettings.KEY_AI_TRANSLATION_ANTHROPIC_KEY,
			AppSettings.KEY_AI_TRANSLATION_OPENROUTER_KEY,
			AppSettings.KEY_AI_TRANSLATION_CUSTOM_KEY,
			AppSettings.KEY_AI_TRANSLATION_CUSTOM_URL,
			AppSettings.KEY_AI_VISION_MODE,
			AppSettings.KEY_AI_CONTEXT_PAGES,
			AppSettings.KEY_AI_SEAMLESS_TRANSLATION,
			AppSettings.KEY_AI_SOURCE_LANG,
			AppSettings.KEY_AI_TARGET_LANG -> {
				providerClient.clearModelCache()
				clearCache()
			}
			else -> if (key != null && key.startsWith(AppSettings.KEY_AI_MODEL_PREFIX)) {
				clearCache()
			}
		}
	}

	fun isCached(pageKey: String): Boolean = translationCache.get(pageKey) != null
	
	fun getFromCache(pageKey: String): List<TranslatedBlock>? = translationCache.get(pageKey)

	fun clearCache() {
		translationCache.evictAll()
		synchronized(chapterMemories) {
			chapterMemories.evictAll()
		}
	}

	private fun parsePageKey(pageKey: String): Pair<String, Int>? {
		val sep = pageKey.lastIndexOf('_')
		if (sep <= 0 || sep >= pageKey.lastIndex) return null
		val chapterId = pageKey.substring(0, sep)
		val pageIndex = pageKey.substring(sep + 1).toIntOrNull() ?: return null
		return chapterId to pageIndex
	}

	private fun buildStoryContext(chapterId: String, currentPageIndex: Int, windowPages: Int): String {
		val entries = synchronized(chapterMemories) {
			val map = chapterMemories.get(chapterId) ?: return ""
			map.entries
				.filter { (idx, _) -> idx < currentPageIndex && idx >= currentPageIndex - windowPages }
				.sortedBy { it.key }
				.map { (idx, note) -> "P${idx + 1}: $note" }
		}
		if (entries.isEmpty()) return ""
		val joined = entries.joinToString("\n")
		return if (joined.length > 1200) joined.takeLast(1200) else joined
	}

	private fun saveStoryMemory(chapterId: String, pageIndex: Int, note: String) {
		val trimmed = note.trim().take(240)
		if (trimmed.isEmpty()) return
		synchronized(chapterMemories) {
			val map = chapterMemories.get(chapterId) ?: LinkedHashMap<Int, String>().also {
				chapterMemories.put(chapterId, it)
			}
			map[pageIndex] = trimmed
			while (map.size > 12) {
				val firstKey = map.entries.firstOrNull()?.key ?: break
				map.remove(firstKey)
			}
		}
	}

	/**
	 * Renders a sharp compact grayscale JPEG (max 1024px edge, quality 75%) with high-contrast numbered
	 * marker badges (1, 2, ...) drawn beside each detected speech bubble so vision models can READ
	 * the actual kanji/dialogue straight from the image and identify exactly who is speaking.
	 */
	private fun renderNumberedPanelJpeg(source: Bitmap, blockRects: List<Rect>): String? {
		if (source.width <= 0 || source.height <= 0 || blockRects.isEmpty()) return null
		val maxDim = 1024
		val scale = minOf(1f, maxDim.toFloat() / maxOf(source.width, source.height))
		val outW = (source.width * scale).toInt().coerceAtLeast(1)
		val outH = (source.height * scale).toInt().coerceAtLeast(1)
		val tagged = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
		return try {
			val canvas = Canvas(tagged)
			val grayPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
				colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
			}
			canvas.drawBitmap(source, null, Rect(0, 0, outW, outH), grayPaint)

			val badgeRadius = (minOf(outW, outH) * 0.022f).coerceIn(11f, 22f)
			val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
				color = Color.rgb(220, 40, 40)
				style = Paint.Style.FILL
			}
			val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
				color = Color.WHITE
				style = Paint.Style.STROKE
				strokeWidth = (badgeRadius * 0.2f).coerceAtLeast(1.5f)
			}
			val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
				color = Color.WHITE
				textAlign = Paint.Align.CENTER
				textSize = badgeRadius * 1.25f
				typeface = Typeface.DEFAULT_BOLD
			}
			val textHalfH = (numPaint.descent() + numPaint.ascent()) / 2f

			blockRects.forEachIndexed { idx, rect ->
				val cx = (rect.left * scale).coerceIn(badgeRadius + 2f, outW - badgeRadius - 2f)
				val cy = (rect.top * scale).coerceIn(badgeRadius + 2f, outH - badgeRadius - 2f)
				canvas.drawCircle(cx, cy, badgeRadius, bgPaint)
				canvas.drawCircle(cx, cy, badgeRadius, ringPaint)
				canvas.drawText((idx + 1).toString(), cx, cy - textHalfH, numPaint)
			}

			val out = ByteArrayOutputStream()
			tagged.compress(Bitmap.CompressFormat.JPEG, 75, out)
			Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
		} catch (e: Exception) {
			Log.w("AiFeatureManager", "Failed to render numbered panel image", e)
			null
		} finally {
			if (!tagged.isRecycled) tagged.recycle()
		}
	}

	suspend fun translatePage(
		pageKey: String,
		bitmap: Bitmap,
		viewScale: Float,
		vTranslateX: Float,
		vTranslateY: Float,
		captureScale: Float = 1f,
		targetLanguage: String = settings.aiTargetLang
	): List<TranslatedBlock> = withContext(Dispatchers.Default) {
		if (!settings.isAiTranslationEnabled) return@withContext emptyList()

		val sourceLang = settings.aiSourceLang.lowercase().substringBefore('-')
		val targetLangNorm = targetLanguage.lowercase().substringBefore('-')
		// Never attempt same-language translation (e.g. English -> English, Japanese -> Japanese)
		if (sourceLang != "la" && sourceLang == targetLangNorm) return@withContext emptyList()

		translationCache.get(pageKey)?.let { return@withContext it }

		val mutex = globalMutex.withLock {
			translationMutexes.getOrPut(pageKey) { Mutex() }
		}

		mutex.withLock {
			// Double-check cache after acquiring lock
			translationCache.get(pageKey)?.let { return@withLock it }

			// Optimization: Downscale bitmap for faster OCR processing if needed
			// Note: bitmap is already scaled by captureScale in ReaderActivity
			val maxDim = 2400
			val ocrScale = if (bitmap.width > 0 && bitmap.height > 0) {
				Math.min(1f, maxDim.toFloat() / Math.max(bitmap.width, bitmap.height))
			} else 1f
			
			val cleanOcrSource = if (ocrScale < 1f) {
				val targetW = (bitmap.width * ocrScale).toInt().coerceAtLeast(1)
				val targetH = (bitmap.height * ocrScale).toInt().coerceAtLeast(1)
				Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
			} else {
				bitmap
			}
			val ocrBitmap = enhanceForOcr(
				cleanOcrSource.copy(cleanOcrSource.config ?: Bitmap.Config.ARGB_8888, true)
			)

			val mlKitSource = toMlKitLanguage(sourceLang)
			val mlKitTarget = toMlKitLanguage(targetLangNorm)
			val inputImage = InputImage.fromBitmap(ocrBitmap, 0)
			val visionText = getRecognizer(sourceLang).process(inputImage).await()
			
			val engine = settings.aiTranslationEngine
			val isMultiLatinSource = sourceLang == "la"
			val dynamicTranslators = mutableMapOf<String, Translator>()
			val translatorMutex = Mutex()
			
			val mlKitTranslator = if (engine == TranslationEngine.ML_KIT && !isMultiLatinSource && mlKitSource != mlKitTarget) {
				try {
					val options = TranslatorOptions.Builder()
						.setSourceLanguage(mlKitSource)
						.setTargetLanguage(mlKitTarget)
						.build()
					val mlKit = Translation.getClient(options)
					val conditions = DownloadConditions.Builder().build()
					mlKit.downloadModelIfNeeded(conditions).await()
					mlKit
				} catch (e: Exception) {
					Log.e("AiFeatureManager", "ML Kit translator init/download failed", e)
					null
				}
			} else null

			suspend fun getDynamicMlKitTranslator(detectedSrc: String): Translator? {
				val srcMlKit = toMlKitLanguageOrNull(detectedSrc) ?: return null
				if (srcMlKit == mlKitTarget) return null
				return translatorMutex.withLock {
					dynamicTranslators[srcMlKit] ?: try {
						val opts = TranslatorOptions.Builder()
							.setSourceLanguage(srcMlKit)
							.setTargetLanguage(mlKitTarget)
							.build()
						val t = Translation.getClient(opts)
						t.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
						dynamicTranslators[srcMlKit] = t
						t
					} catch (e: Exception) {
						Log.e("AiFeatureManager", "Dynamic ML Kit translator failed for $srcMlKit->$mlKitTarget", e)
						null
					}
				}
			}

			val result = mutableListOf<TranslatedBlock>()
			
			try {
				val textBlocks = visionText.textBlocks
				val isRtlManga = sourceLang == "ja" || sourceLang == "zh"
				val mergedBlocks = mergeNearbyBlocks(textBlocks, cleanOcrSource, isRtlManga).let { blocks ->
					if (isRtlManga) {
						blocks.sortedWith(
							compareByDescending<IntermediateBlock> { it.boundingBox.right / 100 }
								.thenBy { it.boundingBox.top }
						)
					} else {
						blocks.sortedWith(
							compareBy<IntermediateBlock> { it.boundingBox.top / 100 }
								.thenBy { it.boundingBox.left }
						)
					}
				}

				// Filter candidates up front: skip noise, SFX, and blocks already in targetLanguage
				val candidateBlocks = mergedBlocks.mapNotNull { block ->
					val cleanText = normalizeOcrText(block.text.toString(), sourceLang)
					if (cleanText.length < 2 || isPureNoiseOrPunctuation(cleanText)) return@mapNotNull null

					// Only skip short katakana-only sound effects (e.g. ドンッ, ゴゴゴ) or repeated single chars;
					// preserve valid short hiragana dialogue like これやる ("I'll give you this") or また ("again").
					if (sourceLang == "ja") {
						val isKatakanaSfx = cleanText.length <= 4 &&
							cleanText.all { c -> c in '\u30A0'..'\u30FF' || c == 'ー' || c == 'ッ' || c == 'っ' }
						if (isKatakanaSfx) return@mapNotNull null
					}
					if (!hasExpectedScript(cleanText, sourceLang)) return@mapNotNull null
					if (isLikelyLatinAlreadyTarget(cleanText, sourceLang, targetLangNorm)) return@mapNotNull null

					val detectedLang = if (isMultiLatinSource || !hasExpectedScript(cleanText, sourceLang) || cleanText.any { it in 'a'..'z' || it in 'A'..'Z' }) {
						detectLanguageCode(cleanText)
					} else null

					// Never translate text that is already in the user's target language (e.g. English -> English)
					if (detectedLang != null && detectedLang == targetLangNorm) return@mapNotNull null
					if (isMultiLatinSource && detectedLang == null) return@mapNotNull null

					Triple(block, cleanText, detectedLang)
				}

				val parsedKey = parsePageKey(pageKey)
				val storyMemory = if (engine.isLlm && parsedKey != null) {
					buildStoryContext(parsedKey.first, parsedKey.second, settings.aiContextPages)
				} else ""

				val llmBatchResult = if (engine.isLlm && candidateBlocks.isNotEmpty()) {
					val numberedImage = if (settings.isAiVisionModeEnabled) {
						renderNumberedPanelJpeg(cleanOcrSource, candidateBlocks.map { it.first.boundingBox })
					} else null
					val srcLabel = if (sourceLang == "la") "source" else getLanguageName(sourceLang)
					val dstLabel = getLanguageName(targetLangNorm)
					val batch = providerClient.translateBatch(
						engine = engine,
						sourceLanguageName = srcLabel,
						targetLanguageName = dstLabel,
						isJapaneseSource = sourceLang == "ja",
						items = candidateBlocks.mapIndexed { idx, (_, text, _) -> (idx + 1) to text },
						storyMemory = storyMemory,
						numberedImageBase64 = numberedImage,
					)
					if (batch == null) {
						providerClient.lastErrorMessage?.let { _translationErrors.tryEmit(it) }
					} else if (batch.memoryNote != null && parsedKey != null) {
						saveStoryMemory(parsedKey.first, parsedKey.second, batch.memoryNote)
					}
					batch?.translations
				} else null

				// Batch ALL bubbles on a page into ONE DeepL request (prevents HTTP 429 burst errors
				// and passes sibling lines as context so pronouns/tone translate accurately).
				val deeplBatchResult = if (engine == TranslationEngine.DEEPL && candidateBlocks.isNotEmpty()) {
					translateBatchWithDeepL(
						texts = candidateBlocks.map { it.second },
						sourceLanguage = sourceLang,
						targetLanguage = targetLangNorm,
					)
				} else null

				val translationJobs = candidateBlocks.mapIndexed { index, (it, cleanText, detectedLang) ->
					async {
						val translatedText = when {
							engine.isLlm -> llmBatchResult?.get(index + 1)
							engine == TranslationEngine.DEEPL -> deeplBatchResult?.getOrNull(index)
							else -> try {
								val translator = if (isMultiLatinSource && detectedLang != null) {
									getDynamicMlKitTranslator(detectedLang)
								} else mlKitTranslator
								translateWithMlKitClean(translator, cleanText, sourceLang)
							} catch (e: Exception) {
								null
							}
						}

						if (translatedText.isNullOrBlank()) return@async null
						val trimmedTranslation = translatedText.trim()
						// Guard against no-op / same-language echoes and empty punctuation noise
						if (trimmedTranslation.equals(cleanText.trim(), ignoreCase = true)) return@async null
						if (isPureNoiseOrPunctuation(trimmedTranslation)) return@async null

						val bubbleRect = tightTextBounds(it.boundingBox, ocrBitmap.width, ocrBitmap.height)
						val bubbleRectInOriginal = Rect(
							(bubbleRect.left / ocrScale).toInt(),
							(bubbleRect.top / ocrScale).toInt(),
							(bubbleRect.right / ocrScale).toInt(),
							(bubbleRect.bottom / ocrScale).toInt()
						)
						val backgroundColor = detectBackgroundColor(bubbleRectInOriginal, bitmap)
						val safeFitRect = measureSafeBubbleInterior(bubbleRect, cleanOcrSource, backgroundColor)
						
						// Map both tight erasure rect and contour-contained fit rect back to source image coordinates
						fun toSourceRect(r: Rect): RectF {
							val rectInViewX1 = (r.left / ocrScale) / captureScale
							val rectInViewY1 = (r.top / ocrScale) / captureScale
							val rectInViewX2 = (r.right / ocrScale) / captureScale
							val rectInViewY2 = (r.bottom / ocrScale) / captureScale
							return RectF(
								(rectInViewX1 - vTranslateX) / viewScale,
								(rectInViewY1 - vTranslateY) / viewScale,
								(rectInViewX2 - vTranslateX) / viewScale,
								(rectInViewY2 - vTranslateY) / viewScale
							)
						}

						val sourceRect = toSourceRect(bubbleRect)
						val fitSourceRect = toSourceRect(safeFitRect)
						
						// Safety guard: skip giant broken OCR blocks (>50% width or >35% height)
						// Compare in the same view coordinate space so zoom level (viewScale) does not skew results.
						val rectInViewW = (bubbleRect.width() / ocrScale) / captureScale
						val rectInViewH = (bubbleRect.height() / ocrScale) / captureScale
						val viewW = bitmap.width / captureScale
						val viewH = bitmap.height / captureScale
						if (rectInViewW > viewW * 0.50f || 
							rectInViewH > viewH * 0.35f) return@async null

						TranslatedBlock(
							text = trimmedTranslation,
							boundingBox = sourceRect,
							fitBounds = fitSourceRect,
							backgroundColor = backgroundColor
						)
					}
				}
				
				val rawBlocks = translationJobs.awaitAll().filterNotNull()
				val cleanedBlocks = resolveOverlappingBlocks(rawBlocks)
				result.addAll(cleanedBlocks)
				
				if (result.isNotEmpty()) {
					translationCache.put(pageKey, result)
				}
			} finally {
				mlKitTranslator?.close()
				dynamicTranslators.values.forEach { runCatching { it.close() } }
				if (cleanOcrSource != bitmap && !cleanOcrSource.isRecycled) cleanOcrSource.recycle()
				if (ocrBitmap != bitmap && !ocrBitmap.isRecycled) ocrBitmap.recycle()
				globalMutex.withLock {
					translationMutexes.remove(pageKey)
				}
			}
			
			result
		}
	}

	private fun resolveOverlappingBlocks(blocks: List<TranslatedBlock>): List<TranslatedBlock> {
		if (blocks.size <= 1) return blocks
		
		val resolved = mutableListOf<TranslatedBlock>()
		// Sort by area descending so we process the largest expanded bubbles first
		val sorted = blocks.sortedByDescending { it.boundingBox.width() * it.boundingBox.height() }
		
		for (block in sorted) {
			var merged = false
			for (i in resolved.indices) {
				val existing = resolved[i]
				val intersection = RectF(existing.boundingBox)
				
				if (intersection.intersect(block.boundingBox)) {
					val overlapArea = intersection.width() * intersection.height()
					val blockArea = block.boundingBox.width() * block.boundingBox.height()
					
					// If the new block is highly engulfed by an existing bubble (e.g., > 40%), merge them
					if (overlapArea > blockArea * 0.4f) {
						val newBounds = RectF(existing.boundingBox).apply { union(block.boundingBox) }
						val newFitBounds = RectF(existing.fitBounds).apply { union(block.fitBounds) }
						// Combine the text before caching
						val newText = if (existing.text.contains(block.text) || block.text.contains(existing.text)) {
							// Simple deduplication if one text is a subset of another (common with OCR fragments)
							if (existing.text.length >= block.text.length) existing.text else block.text
						} else {
							existing.text + " " + block.text
						}
						resolved[i] = existing.copy(text = newText, boundingBox = newBounds, fitBounds = newFitBounds)
						merged = true
						break
					}
				}
			}
			if (!merged) {
				resolved.add(block)
			}
		}
		return resolved
	}

	/**
	 * Normalizes manga OCR quirks specifically for ML Kit's compact offline translation model:
	 * - Collapses elongated Japanese/Korean cries & vowels (え〜〜〜っ -> えっ, すごーーい -> すごい)
	 * - Strips stray OCR symbols & decorative punctuation that break offline seq2seq decoding
	 * - Splits multi-sentence bubbles on 。/！/？ so each sentence translates crisply
	 */
	private suspend fun translateWithMlKitClean(
		translator: Translator?,
		rawText: String,
		sourceLang: String,
	): String? {
		if (translator == null) return null
		val cleaned = normalizeMangaTextForMlKit(rawText, sourceLang)
		if (cleaned.isBlank()) return null
		if (sourceLang != "ja" && sourceLang != "zh") {
			return translator.translate(cleaned).await()
		}
		// Split on sentence-ending punctuation while retaining the mark so ML Kit translates
		// short natural sentences instead of choking on one run-on block.
		val parts = Regex("[^。！？!?]+[。！？!?]*").findAll(cleaned)
			.map { it.value.trim() }
			.filter { it.isNotEmpty() }
			.toList()
		if (parts.size <= 1) {
			return translator.translate(cleaned).await()
		}
		return parts.mapNotNull { seg ->
			runCatching { translator.translate(seg).await()?.trim() }.getOrNull()
		}.filter { it.isNotEmpty() }.joinToString(" ").ifBlank { null }
	}

	private fun normalizeMangaTextForMlKit(text: String, sourceLang: String): String {
		var s = text
			.replace(Regex("[><|_■□◆◇♥♡♪☆★○●◎「」『』]"), "")
			.replace('〜', 'ー')
			.replace('～', 'ー')
			.replace("・・・", "…")
			.replace("...", "…")
		if (sourceLang == "ja") {
			// Replace kanji '一' mistakenly read instead of katakana prolongation mark 'ー' between kana
			s = s.replace(Regex("(?<=[\u3040-\u30FF])一(?=[\u3040-\u30FF])"), "ー")
			// Collapse elongated vowels/cries (e.g., えーーーっ -> えっ, ああああ -> ああ)
			s = s.replace(Regex("ー{2,}"), "ー")
			s = s.replace(Regex("([あ-んア-ン])\\1{2,}"), "$1$1")
			s = s.replace(Regex("…{2,}"), "…")
			s = s.replace(Regex("[、]{2,}"), "、")
			// Remove trailing lone ASCII artifact characters (e.g. "w" misread from a swoosh)
			s = s.replace(Regex("\\s+[a-zA-Z]$"), "")
		}
		return s.trim()
	}

	private suspend fun translateBatchWithDeepL(
		texts: List<String>,
		sourceLanguage: String,
		targetLanguage: String,
	): List<String>? = withContext(Dispatchers.IO) {
		val apiKey = settings.deeplApiKey
		if (apiKey.isNullOrBlank()) {
			_translationErrors.tryEmit("DeepL: missing API key")
			return@withContext null
		}
		val isFree = apiKey.endsWith(":fx")
		val url = if (isFree) "https://api-free.deepl.com/v2/translate" else "https://api.deepl.com/v2/translate"
		val targetCode = when (val upper = targetLanguage.uppercase().substringBefore('-')) {
			"EN" -> "EN-US"
			"PT" -> "PT-BR"
			else -> upper
		}
		val sourceCode = when (sourceLanguage.lowercase().substringBefore('-')) {
			"ja" -> "JA"
			"ko" -> "KO"
			"zh" -> "ZH"
			"fr" -> "FR"
			"es" -> "ES"
			"de" -> "DE"
			"it" -> "IT"
			"ru" -> "RU"
			"pt" -> "PT"
			"en" -> "EN"
			else -> null
		}

		val body = buildJsonObject {
			putJsonArray("text") { texts.forEach { add(it) } }
			put("target_lang", targetCode)
			if (sourceCode != null) put("source_lang", sourceCode)
			if (texts.size > 1) {
				put("context", texts.joinToString(" ").take(500))
			}
		}

		val request = Request.Builder()
			.url(url)
			.addHeader("Authorization", "DeepL-Auth-Key $apiKey")
			.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
			.build()

		try {
			apiClient.newCall(request).execute().use { response ->
				val rawBody = response.body?.string().orEmpty()
				if (!response.isSuccessful) {
					val reason = when (response.code) {
						401, 403 -> "invalid API key (check Free :fx vs Pro)"
						456 -> "character quota exceeded"
						429 -> "rate limited"
						else -> rawBody.take(80).replace('\n', ' ').trim()
					}
					Log.w("AiFeatureManager", "DeepL HTTP ${response.code}: $reason")
					_translationErrors.tryEmit("DeepL HTTP ${response.code}: $reason")
					return@withContext null
				}
				val jsonResult = json.parseToJsonElement(rawBody)
				jsonResult.jsonObject["translations"]?.jsonArray?.mapNotNull { elem ->
					elem.jsonObject["text"]?.jsonPrimitive?.content
				}
			}
		} catch (e: Exception) {
			Log.w("AiFeatureManager", "DeepL request failed", e)
			_translationErrors.tryEmit("DeepL error: ${e.message?.take(60) ?: "network failure"}")
			null
		}
	}

	private fun getLanguageName(code: String): String {
		return when (code.lowercase()) {
			"en" -> "English"
			"ru" -> "Russian"
			"es" -> "Spanish"
			"fr" -> "French"
			"de" -> "German"
			"it" -> "Italian"
			"ja" -> "Japanese"
			"ko" -> "Korean"
			"zh" -> "Chinese"
			else -> code
		}
	}

	private fun mergeNearbyBlocks(
		blocks: List<com.google.mlkit.vision.text.Text.TextBlock>,
		bitmap: Bitmap,
		preferVertical: Boolean = false,
	): List<IntermediateBlock> {
		if (blocks.isEmpty()) return emptyList()

		// Determine dominant orientation (Vertical vs Horizontal)
		var verticalCount = 0
		var horizontalCount = 0
		for (block in blocks) {
			val rect = block.boundingBox ?: continue
			if (rect.height() > rect.width() * 1.15f) verticalCount++
			else if (rect.width() > rect.height() * 1.2f) horizontalCount++
		}
		val isLikelyVertical = if (verticalCount == horizontalCount) preferVertical else verticalCount > horizontalCount

		val sorted = if (isLikelyVertical) {
			blocks.sortedWith(
				compareByDescending<com.google.mlkit.vision.text.Text.TextBlock> { it.boundingBox?.right ?: 0 }
					.thenBy { it.boundingBox?.top ?: 0 }
			)
		} else {
			blocks.sortedWith(
				compareBy<com.google.mlkit.vision.text.Text.TextBlock> { it.boundingBox?.top ?: 0 }
					.thenBy { it.boundingBox?.left ?: 0 }
			)
		}
		
		val merged = mutableListOf<IntermediateBlock>()

		for (block in sorted) {
			val rect = block.boundingBox ?: continue
			val text = extractCleanBlockText(block, isLikelyVertical, preferVertical)

			var isMerged = false
			for (i in merged.indices.reversed()) {
				val m = merged[i]
				if (areBlocksClose(m.boundingBox, rect, isLikelyVertical, bitmap.width, bitmap.height) &&
					!hasDarkDividerBetween(m.boundingBox, rect, bitmap, isLikelyVertical)
				) {
					if (isLikelyVertical) {
						m.text.append("\n").append(text)
					} else {
						m.text.append(" ").append(text)
					}
					m.boundingBox.union(rect)
					isMerged = true
					break
				}
			}

			if (!isMerged) {
				merged.add(IntermediateBlock(StringBuilder(text), Rect(rect)))
			}
		}
		return merged
	}

	/**
	 * Strips tiny ruby/furigana lines from a Japanese manga TextBlock using line geometry:
	 * furigana columns sit beside main kanji columns at roughly 35-55% of the main column width
	 * and contain only kana. Dropping them dramatically improves offline ML Kit translation.
	 */
	private fun extractCleanBlockText(
		block: com.google.mlkit.vision.text.Text.TextBlock,
		isVertical: Boolean,
		isCjkVerticalHint: Boolean,
	): String {
		if (!isCjkVerticalHint || block.lines.size <= 1) return block.text
		val lineThicknesses = block.lines.mapNotNull { line ->
			val b = line.boundingBox ?: return@mapNotNull null
			(if (isVertical) b.width() else b.height()).takeIf { it > 0 }
		}
		val maxThickness = lineThicknesses.maxOrNull() ?: return block.text
		val furiganaCutoff = maxThickness * 0.58f
		val kept = block.lines.filter { line ->
			val b = line.boundingBox ?: return@filter true
			val thickness = if (isVertical) b.width() else b.height()
			val raw = line.text.trim()
			val isKanaOnly = raw.isNotEmpty() && raw.all { c ->
				c in '\u3040'..'\u309F' || c in '\u30A0'..'\u30FF' || c == 'ー' || c == '・'
			}
			// Drop thin kana-only lines (furigana) while keeping all kanji and main-size lines
			!(isKanaOnly && thickness < furiganaCutoff)
		}
		if (kept.isEmpty()) return block.text
		return kept.joinToString(if (isVertical) "\n" else " ") { it.text }
	}

	/**
	 * Samples pixels along the gap between two candidate text blocks.
	 * Uses 9 evenly spaced sample lines plus a continuous-column/row check so isolated furigana
	 * or ellipsis dots inside the SAME speech bubble never falsely split the bubble, while a true
	 * black bubble outline or panel border reliably blocks merging.
	 */
	private fun hasDarkDividerBetween(r1: Rect, r2: Rect, bitmap: Bitmap, isVertical: Boolean): Boolean {
		val w = bitmap.width
		val h = bitmap.height
		if (w <= 0 || h <= 0) return false
		val lumThreshold = 105.0
		val sampleCount = 9
		if (isVertical) {
			val gapLeft = minOf(r1.right, r2.right).coerceIn(0, w - 1)
			val gapRight = maxOf(r1.left, r2.left).coerceIn(0, w - 1)
			if (gapRight <= gapLeft) return false
			val yStart = maxOf(r1.top, r2.top).coerceIn(0, h - 1)
			val yEnd = minOf(r1.bottom, r2.bottom).coerceIn(yStart, h - 1)
			val span = yEnd - yStart
			if (span < 6) return false

			var rowHits = 0
			for (s in 0 until sampleCount) {
				val py = (yStart + span * s / (sampleCount - 1)).coerceIn(0, h - 1)
				for (x in gapLeft..gapRight) {
					val c = bitmap.getPixel(x, py)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < lumThreshold) {
						rowHits++
						break
					}
				}
			}
			if (rowHits >= 7) return true

			// Check for a continuous dark vertical line (panel border) spanning >= 65% of overlap
			val stepY = (span / 24).coerceAtLeast(1)
			val checkedRows = ((span) / stepY) + 1
			for (x in gapLeft..gapRight) {
				var darkInCol = 0
				var y = yStart
				while (y <= yEnd) {
					val c = bitmap.getPixel(x, y)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < lumThreshold) darkInCol++
					y += stepY
				}
				if (darkInCol >= checkedRows * 0.65f) return true
			}
			return false
		} else {
			val gapTop = minOf(r1.bottom, r2.bottom).coerceIn(0, h - 1)
			val gapBottom = maxOf(r1.top, r2.top).coerceIn(0, h - 1)
			if (gapBottom <= gapTop) return false
			val xStart = maxOf(r1.left, r2.left).coerceIn(0, w - 1)
			val xEnd = minOf(r1.right, r2.right).coerceIn(xStart, w - 1)
			val span = xEnd - xStart
			if (span < 6) return false

			var colHits = 0
			for (s in 0 until sampleCount) {
				val px = (xStart + span * s / (sampleCount - 1)).coerceIn(0, w - 1)
				for (y in gapTop..gapBottom) {
					val c = bitmap.getPixel(px, y)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < lumThreshold) {
						colHits++
						break
					}
				}
			}
			if (colHits >= 7) return true

			val stepX = (span / 24).coerceAtLeast(1)
			val checkedCols = (span / stepX) + 1
			for (y in gapTop..gapBottom) {
				var darkInRow = 0
				var x = xStart
				while (x <= xEnd) {
					val c = bitmap.getPixel(x, y)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < lumThreshold) darkInRow++
					x += stepX
				}
				if (darkInRow >= checkedCols * 0.65f) return true
			}
			return false
		}
	}

	private fun areBlocksClose(r1: Rect, r2: Rect, isVertical: Boolean, imgW: Int, imgH: Int): Boolean {
		if (isVertical) {
			val verticalOverlap = minOf(r1.bottom, r2.bottom) - maxOf(r1.top, r2.top)
			val minH = minOf(r1.height(), r2.height()).coerceAtLeast(1)
			if (verticalOverlap < minH * 0.25f) return false
		} else {
			val horizontalOverlap = minOf(r1.right, r2.right) - maxOf(r1.left, r2.left)
			val minW = minOf(r1.width(), r2.width()).coerceAtLeast(1)
			if (horizontalOverlap < minW * 0.25f) return false
		}

		// Use the smaller (single-column / single-line) dimension rather than avg so a growing
		// merged bubble never snowballs into grabbing separate adjacent speech bubbles.
		val minW = minOf(r1.width(), r2.width()).coerceAtLeast(1)
		val minH = minOf(r1.height(), r2.height()).coerceAtLeast(1)
		
		return if (isVertical) {
			val maxCapX = (imgW * 0.045f).toInt().coerceAtLeast(36)
			val thresholdX = (minW * 0.85f).toInt().coerceIn(10, maxCapX)
			val thresholdY = (minH * 0.08f).toInt().coerceIn(2, 12)
			val expanded = Rect(r1)
			expanded.inset(-thresholdX, -thresholdY)
			Rect.intersects(expanded, r2)
		} else {
			val maxCapY = (imgH * 0.035f).toInt().coerceAtLeast(32)
			val thresholdX = (minW * 0.08f).toInt().coerceIn(2, 12)
			val thresholdY = (minH * 0.85f).toInt().coerceIn(10, maxCapY)
			val expanded = Rect(r1)
			expanded.inset(-thresholdX, -thresholdY)
			Rect.intersects(expanded, r2)
		}
	}
	
	/**
	 * Tightly wraps the OCR text bounding box with minimal padding strictly to cover original
	 * strokes without bleeding across speech bubble borders, faces, or neighboring panels.
	 */
	private fun tightTextBounds(textRect: Rect, imgW: Int, imgH: Int): Rect {
		val padX = (textRect.width() * 0.06f).toInt().coerceIn(3, 8)
		val padY = (textRect.height() * 0.05f).toInt().coerceIn(3, 8)
		return Rect(
			(textRect.left - padX).coerceAtLeast(0),
			(textRect.top - padY).coerceAtLeast(0),
			(textRect.right + padX).coerceAtMost(imgW),
			(textRect.bottom + padY).coerceAtMost(imgH),
		)
	}

	/**
	 * Dynamically finds the inscribed interior of an enclosed speech bubble using MIN-of-3 parallel
	 * rays in each cardinal direction.
	 * - Enclosed white/black bubbles: expands generously up to the real inner border (minus margin)
	 *   so narrow vertical Japanese text translates into comfortably sized, balanced English.
	 * - Open white backgrounds or broken bubble outlines: stays tightly clamped to textRect so
	 *   overlays never flood onto faces or artwork.
	 */
	private fun measureSafeBubbleInterior(textRect: Rect, bitmap: Bitmap, bgColor: Int): Rect {
		val w = bitmap.width
		val h = bitmap.height
		if (w <= 0 || h <= 0) return Rect(textRect)
		val bgLum = 0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) + 0.114 * Color.blue(bgColor)
		// Only expand inside uniform solid light/dark speech bubbles; never over textured screentones
		if (bgLum in 65.0..200.0) return Rect(textRect)

		val l = textRect.left.coerceIn(0, w - 1)
		val t = textRect.top.coerceIn(0, h - 1)
		val r = textRect.right.coerceIn(l + 1, w)
		val b = textRect.bottom.coerceIn(t + 1, h)
		val tw = (r - l).coerceAtLeast(1)
		val th = (b - t).coerceAtLeast(1)
		val tolerance = 48.0
		val edgeMargin = 6

		fun pixelLum(x: Int, y: Int): Double {
			val c = bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
			return 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
		}

		fun castHorizontal(dir: Int, maxDist: Int): Pair<Int, Boolean> {
			val ys = intArrayOf(
				(t + (th * 0.25f).toInt()).coerceIn(0, h - 1),
				((t + b) / 2).coerceIn(0, h - 1),
				(t + (th * 0.75f).toInt()).coerceIn(0, h - 1),
			)
			val startX = if (dir > 0) r else l
			var best = maxDist
			var wallHits = 0
			for (y in ys) {
				var dist = maxDist
				for (step in 1..maxDist) {
					val x = startX + dir * step
					if (x < 0 || x >= w) {
						dist = (step - 4).coerceAtLeast(0)
						wallHits++
						break
					}
					if (kotlin.math.abs(pixelLum(x, y) - bgLum) > tolerance) {
						if (step <= 3) continue
						dist = (step - edgeMargin).coerceAtLeast(0)
						wallHits++
						break
					}
				}
				best = minOf(best, dist)
			}
			return best to (wallHits == ys.size)
		}

		fun castVertical(dir: Int, maxDist: Int): Pair<Int, Boolean> {
			val xs = intArrayOf(
				(l + (tw * 0.25f).toInt()).coerceIn(0, w - 1),
				((l + r) / 2).coerceIn(0, w - 1),
				(l + (tw * 0.75f).toInt()).coerceIn(0, w - 1),
			)
			val startY = if (dir > 0) b else t
			var best = maxDist
			var wallHits = 0
			for (x in xs) {
				var dist = maxDist
				for (step in 1..maxDist) {
					val y = startY + dir * step
					if (y < 0 || y >= h) {
						dist = (step - 4).coerceAtLeast(0)
						wallHits++
						break
					}
					if (kotlin.math.abs(pixelLum(x, y) - bgLum) > tolerance) {
						if (step <= 3) continue
						dist = (step - edgeMargin).coerceAtLeast(0)
						wallHits++
						break
					}
				}
				best = minOf(best, dist)
			}
			return best to (wallHits == xs.size)
		}

		val maxX = minOf((w * 0.22f).toInt(), maxOf((tw * 2.2f).toInt(), 110))
		val maxY = minOf((h * 0.10f).toInt(), maxOf((th * 0.45f).toInt(), 45))

		val (rawLeft, hitLeft) = castHorizontal(-1, maxX)
		val (rawRight, hitRight) = castHorizontal(1, maxX)
		val (rawTop, hitTop) = castVertical(-1, maxY)
		val (rawBottom, hitBottom) = castVertical(1, maxY)

		val dl = if (hitLeft && hitRight) rawLeft else minOf(rawLeft, (tw * 0.20f).toInt())
		val dr = if (hitLeft && hitRight) rawRight else minOf(rawRight, (tw * 0.20f).toInt())
		val dt = if (hitTop && hitBottom) rawTop else minOf(rawTop, (th * 0.12f).toInt())
		val db = if (hitTop && hitBottom) rawBottom else minOf(rawBottom, (th * 0.12f).toInt())

		return Rect(
			(l - dl).coerceAtLeast(0),
			(t - dt).coerceAtLeast(0),
			(r + dr).coerceAtMost(w),
			(b + db).coerceAtMost(h),
		)
	}

	private fun detectBubbleBounds(textRect: Rect, bitmap: Bitmap): Rect {
		return tightTextBounds(textRect, bitmap.width, bitmap.height)
	}

	private fun enhanceForOcr(src: Bitmap): Bitmap {
		val width = src.width
		val height = src.height
		val config = src.config ?: Bitmap.Config.ARGB_8888
		val bmOut = Bitmap.createBitmap(width, height, config)
		
		val canvas = android.graphics.Canvas(bmOut)
		val paint = android.graphics.Paint()
		// Balanced contrast matrix: sharpens gray/faint hand-lettered manga text without crushing thin kana strokes
		val colorMatrix = android.graphics.ColorMatrix(floatArrayOf(
			1.55f, 0f, 0f, 0f, -35f,
			0f, 1.55f, 0f, 0f, -35f,
			0f, 0f, 1.55f, 0f, -35f,
			0f, 0f, 0f, 1f, 0f
		))
		paint.colorFilter = android.graphics.ColorMatrixColorFilter(colorMatrix)
		canvas.drawBitmap(src, 0f, 0f, paint)
		if (src.width > 1) src.recycle()
		return bmOut
	}

	private fun detectBackgroundColor(rect: Rect, bitmap: Bitmap): Int {
		// Sample 12 perimeter points inside the tight text rect and take median luminance
		// so a single dark hair/screentone pixel never turns a white speech bubble muddy gray.
		val lums = mutableListOf<Double>()
		val colors = mutableListOf<Int>()
		val w = bitmap.width
		val h = bitmap.height
		val left = rect.left.coerceIn(0, (w - 1).coerceAtLeast(0))
		val right = rect.right.coerceIn(left, (w - 1).coerceAtLeast(0))
		val top = rect.top.coerceIn(0, (h - 1).coerceAtLeast(0))
		val bottom = rect.bottom.coerceIn(top, (h - 1).coerceAtLeast(0))
		val cx = (left + right) / 2
		val cy = (top + bottom) / 2
		val qx1 = left + (right - left) / 4
		val qx3 = right - (right - left) / 4
		val qy1 = top + (bottom - top) / 4
		val qy3 = bottom - (bottom - top) / 4

		val pts = listOf(
			left to top, right to top, left to bottom, right to bottom,
			cx to top, cx to bottom, left to cy, right to cy,
			qx1 to top, qx3 to top, qx1 to bottom, qx3 to bottom,
		)
		for ((px, py) in pts) {
			if (px !in 0 until w || py !in 0 until h) continue
			val c = bitmap.getPixel(px, py)
			val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
			lums.add(lum)
			colors.add(c)
		}
		if (lums.isEmpty()) return Color.WHITE

		val sortedLums = lums.sorted()
		val medianLum = sortedLums[sortedLums.size / 2]
		// Standard manga speech bubbles are white — snap light bubbles cleanly to pure white
		// so overlays never look like dirty gray boxes over artwork.
		if (medianLum >= 165.0) return Color.WHITE
		if (medianLum <= 70.0) return Color.rgb(20, 20, 24)

		val lightCount = lums.count { it >= 150.0 }
		if (lightCount >= lums.size * 0.4) return Color.WHITE

		var r = 0; var g = 0; var b = 0
		for (c in colors) {
			r += Color.red(c)
			g += Color.green(c)
			b += Color.blue(c)
		}
		return Color.rgb(r / colors.size, g / colors.size, b / colors.size)
	}

	private fun isPixelLight(bitmap: Bitmap, x: Int, y: Int, threshold: Double = 210.0): Boolean {
		try {
			val pixel = bitmap.getPixel(x, y)
			val red = Color.red(pixel)
			val green = Color.green(pixel)
			val blue = Color.blue(pixel)
			val luminance = 0.299 * red + 0.587 * green + 0.114 * blue
			return luminance >= threshold
		} catch (e: Exception) {
			return false
		}
	}

	private data class IntermediateBlock(
		val text: StringBuilder,
		val boundingBox: Rect
	)
}

data class TranslatedBlock(
	val text: String,
	val boundingBox: RectF,
	val fitBounds: RectF = boundingBox,
	val backgroundColor: Int = Color.WHITE
)