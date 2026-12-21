package org.koitharu.kotatsu.reader.ui.ai

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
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
import org.koitharu.kotatsu.core.model.TranslationEngine
import org.koitharu.kotatsu.core.network.BaseHttpClient
import org.koitharu.kotatsu.core.prefs.AppSettings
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
}

@Singleton
class AiFeatureManager @Inject constructor(
	@ApplicationContext private val context: Context,
	private val settings: AppSettings,
	@BaseHttpClient private val client: OkHttpClient
) : SharedPreferences.OnSharedPreferenceChangeListener {

	private val json = Json { ignoreUnknownKeys = true }
	private val recognizers = mutableMapOf<String, TextRecognizer>()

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

	private fun toMlKitLanguage(code: String): String {
		return when (code.lowercase()) {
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
			AppSettings.KEY_AI_SEAMLESS_TRANSLATION,
			AppSettings.KEY_AI_SOURCE_LANG,
			AppSettings.KEY_AI_TARGET_LANG -> clearCache()
		}
	}

	fun isCached(pageKey: String): Boolean = translationCache.get(pageKey) != null
	
	fun getFromCache(pageKey: String): List<TranslatedBlock>? = translationCache.get(pageKey)

	fun clearCache() {
		translationCache.evictAll()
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

			val sourceLang = settings.aiSourceLang
			val mlKitSource = toMlKitLanguage(sourceLang)
			val mlKitTarget = toMlKitLanguage(targetLanguage)
			val inputImage = InputImage.fromBitmap(ocrBitmap, 0)
			val visionText = getRecognizer(sourceLang).process(inputImage).await()
			
			val engine = settings.aiTranslationEngine
			
			val mlKitTranslator = if (engine == TranslationEngine.ML_KIT) {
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

			val result = mutableListOf<TranslatedBlock>()
			
			try {
				val textBlocks = visionText.textBlocks
				val isRtlManga = sourceLang == "ja" || sourceLang == "zh"
				val mergedBlocks = mergeNearbyBlocks(textBlocks, cleanOcrSource).let { blocks ->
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

				val translatedTexts = if (engine == TranslationEngine.GROQ && mergedBlocks.size > 1) {
					translateBatchWithGroq(mergedBlocks.map { it.text.toString().replace(Regex("[\\n\\s]+"), "") }, targetLanguage)
				} else null

				val translationJobs = mergedBlocks.mapIndexed { index, it ->
					async {
						val cleanText = it.text.toString().replace(Regex("[\\n\\s]+"), "")
						if (cleanText.length < 2) return@async null

						// Skip sound effects (short Japanese-only strings)
						val isLikelySFX = cleanText.length <= 4 && 
							cleanText.all { c -> c in '\u30A0'..'\u30FF' || c in '\u3040'..'\u309F' || c == 'っ' || c == 'ッ' || c == 'ー' }
						if (isLikelySFX) return@async null

						val translatedText = translatedTexts?.getOrNull(index) ?: try {
							when (engine) {
								TranslationEngine.ML_KIT -> mlKitTranslator?.translate(cleanText)?.await()
								TranslationEngine.DEEPL -> translateWithDeepL(cleanText, targetLanguage)
								TranslationEngine.GROQ -> translateWithGroq(cleanText, targetLanguage)
							}
						} catch (e: Exception) {
							null
						}

						if (translatedText.isNullOrBlank()) return@async null

						val bubbleRect = tightTextBounds(it.boundingBox, ocrBitmap.width, ocrBitmap.height)
						
						// Map back to captured bitmap coordinates
						val rectInBitmap = RectF(
							bubbleRect.left / ocrScale,
							bubbleRect.top / ocrScale,
							bubbleRect.right / ocrScale,
							bubbleRect.bottom / ocrScale
						)

						// Map back to view coordinates using captureScale
						val rectInView = RectF(
							rectInBitmap.left / captureScale,
							rectInBitmap.top / captureScale,
							rectInBitmap.right / captureScale,
							rectInBitmap.bottom / captureScale
						)

						// ABSOLUTE IMAGE ANCHORING:
						// Convert view coordinates to actual source image coordinates
						val sourceRect = RectF(
							(rectInView.left - vTranslateX) / viewScale,
							(rectInView.top - vTranslateY) / viewScale,
							(rectInView.right - vTranslateX) / viewScale,
							(rectInView.bottom - vTranslateY) / viewScale
						)
						
						// Safety guard: skip giant broken OCR blocks (>65% width or >45% height)
						// Real speech bubbles are rarely this large compared to the page.
						// Compare in the same view coordinate space so zoom level (viewScale) does not skew results.
						val viewW = bitmap.width / captureScale
						val viewH = bitmap.height / captureScale
						if (rectInView.width() > viewW * 0.50f || 
							rectInView.height() > viewH * 0.35f) return@async null

						val bubbleRectInOriginal = Rect(
							(bubbleRect.left / ocrScale).toInt(),
							(bubbleRect.top / ocrScale).toInt(),
							(bubbleRect.right / ocrScale).toInt(),
							(bubbleRect.bottom / ocrScale).toInt()
						)
						val backgroundColor = detectBackgroundColor(bubbleRectInOriginal, bitmap)

						TranslatedBlock(
							text = translatedText,
							boundingBox = sourceRect,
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
						// Combine the text before caching
						val newText = if (existing.text.contains(block.text) || block.text.contains(existing.text)) {
							// Simple deduplication if one text is a subset of another (common with OCR fragments)
							if (existing.text.length >= block.text.length) existing.text else block.text
						} else {
							existing.text + " " + block.text
						}
						resolved[i] = existing.copy(text = newText, boundingBox = newBounds)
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

	private suspend fun translateBatchWithGroq(texts: List<String>, targetLanguage: String): List<String>? = withContext(Dispatchers.IO) {
		val apiKey = settings.groqApiKey ?: return@withContext null
		val langName = getLanguageName(targetLanguage)
		
		val input = buildJsonObject {
			putJsonArray("texts") {
				texts.forEach { add(it) }
			}
		}

		val body = buildJsonObject {
			put("model", "llama-3.1-8b-instant")
			put("response_format", buildJsonObject { put("type", "json_object") })
			putJsonArray("messages") {
				add(buildJsonObject {
					put("role", "system")
					put("content", """
						You are an expert manga translator and OCR corrector. 
						The following Japanese texts were extracted using a basic OCR tool that often mixes furigana into the kanji (e.g., reading 漢字 as 漢か字んじ) and fragments sentences.
						
						Step 1: Mentally strip out the misplaced furigana and fix the Japanese grammar.
						Step 2: Translate the corrected text into natural $langName.
						Step 3: Keep the tone casual and appropriate for manga.
						
						Return a JSON object with a 'translations' array containing ONLY the final translated strings in the same order as the input.
					""".trimIndent())
				})
				add(buildJsonObject {
					put("role", "user")
					put("content", input.toString())
				})
			}
		}
		
		val request = Request.Builder()
			.url("https://api.groq.com/openai/v1/chat/completions")
			.addHeader("Authorization", "Bearer $apiKey")
			.post(body.toString().toRequestBody("application/json".toMediaType()))
			.build()
			
			try {
				client.newCall(request).execute().use { response ->
					if (!response.isSuccessful) return@withContext null
					val jsonResult = json.parseToJsonElement(response.body?.string() ?: "")
					val content = jsonResult.jsonObject["choices"]?.jsonArray?.get(0)?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content ?: return@withContext null
					val batchResult = json.parseToJsonElement(content).jsonObject["translations"]?.jsonArray
					batchResult?.map { it.jsonPrimitive.content }
				}
			} catch (e: Exception) {
				null
			}
	}

	private suspend fun translateWithDeepL(text: String, targetLanguage: String): String? = withContext(Dispatchers.IO) {
		val apiKey = settings.deeplApiKey ?: return@withContext null
		val isFree = apiKey.endsWith(":fx")
		val url = if (isFree) "https://api-free.deepl.com/v2/translate" else "https://api.deepl.com/v2/translate"
		
		val body = buildJsonObject {
			putJsonArray("text") { add(text) }
			put("target_lang", targetLanguage.uppercase())
		}
		
		val request = Request.Builder()
			.url(url)
			.addHeader("Authorization", "DeepL-Auth-Key $apiKey")
			.post(body.toString().toRequestBody("application/json".toMediaType()))
			.build()
			
			try {
				client.newCall(request).execute().use { response ->
					if (!response.isSuccessful) return@withContext null
					val jsonResult = json.parseToJsonElement(response.body?.string() ?: "")
					jsonResult.jsonObject["translations"]?.jsonArray?.get(0)?.jsonObject?.get("text")?.jsonPrimitive?.content
				}
			} catch (e: Exception) {
				null
			}
	}

	private suspend fun translateWithGroq(text: String, targetLanguage: String): String? = withContext(Dispatchers.IO) {
		val apiKey = settings.groqApiKey ?: return@withContext null
		val langName = getLanguageName(targetLanguage)
		
		val body = buildJsonObject {
			put("model", "llama-3.1-8b-instant")
			putJsonArray("messages") {
				add(buildJsonObject {
					put("role", "system")
					put("content", """
						You are an expert manga translator and OCR corrector. 
						The following Japanese text was extracted using a basic OCR tool that often mixes furigana into the kanji (e.g., reading 漢字 as 漢か字んじ).
						
						Step 1: Mentally strip out the misplaced furigana and fix the Japanese grammar.
						Step 2: Translate the corrected text into natural $langName.
						Step 3: Keep the tone casual and appropriate for manga.
						
						Only return the translated text.
					""".trimIndent())
				})
				add(buildJsonObject {
					put("role", "user")
					put("content", text)
				})
			}
		}
		
		val request = Request.Builder()
			.url("https://api.groq.com/openai/v1/chat/completions")
			.addHeader("Authorization", "Bearer $apiKey")
			.post(body.toString().toRequestBody("application/json".toMediaType()))
			.build()
			
			try {
				client.newCall(request).execute().use { response ->
					if (!response.isSuccessful) return@withContext null
					val jsonResult = json.parseToJsonElement(response.body?.string() ?: "")
					jsonResult.jsonObject["choices"]?.jsonArray?.get(0)?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content?.trim()
				}
			} catch (e: Exception) {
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
	): List<IntermediateBlock> {
		if (blocks.isEmpty()) return emptyList()

		// Determine dominant orientation (Vertical vs Horizontal)
		var verticalCount = 0
		var horizontalCount = 0
		for (block in blocks) {
			val rect = block.boundingBox ?: continue
			if (rect.height() > rect.width() * 1.2f) verticalCount++
			else if (rect.width() > rect.height() * 1.2f) horizontalCount++
		}
		val isLikelyVertical = verticalCount > horizontalCount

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
			val text = block.text

			var isMerged = false
			for (i in merged.indices.reversed()) {
				val m = merged[i]
				if (areBlocksClose(m.boundingBox, rect, isLikelyVertical) &&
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
	 * Samples pixels along the gap between two candidate text blocks.
	 * If a dark speech-bubble outline or panel border sits between them, NEVER merge them.
	 */
	private fun hasDarkDividerBetween(r1: Rect, r2: Rect, bitmap: Bitmap, isVertical: Boolean): Boolean {
		val w = bitmap.width
		val h = bitmap.height
		if (w <= 0 || h <= 0) return false
		var darkHits = 0
		if (isVertical) {
			val gapLeft = minOf(r1.right, r2.right)
			val gapRight = maxOf(r1.left, r2.left)
			if (gapRight <= gapLeft) return false
			val yStart = maxOf(r1.top, r2.top).coerceIn(0, h - 1)
			val yEnd = minOf(r1.bottom, r2.bottom).coerceIn(yStart, h - 1)
			val sampleYs = intArrayOf(yStart + (yEnd - yStart) / 3, (yStart + yEnd) / 2, yEnd - (yEnd - yStart) / 3)
			for (y in sampleYs) {
				val py = y.coerceIn(0, h - 1)
				for (x in gapLeft.coerceIn(0, w - 1)..gapRight.coerceIn(0, w - 1)) {
					val c = bitmap.getPixel(x, py)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < 120.0) {
						darkHits++
						break
					}
				}
			}
			return darkHits >= 2
		} else {
			val gapTop = minOf(r1.bottom, r2.bottom)
			val gapBottom = maxOf(r1.top, r2.top)
			if (gapBottom <= gapTop) return false
			val xStart = maxOf(r1.left, r2.left).coerceIn(0, w - 1)
			val xEnd = minOf(r1.right, r2.right).coerceIn(xStart, w - 1)
			val sampleXs = intArrayOf(xStart + (xEnd - xStart) / 3, (xStart + xEnd) / 2, xEnd - (xEnd - xStart) / 3)
			for (x in sampleXs) {
				val px = x.coerceIn(0, w - 1)
				for (y in gapTop.coerceIn(0, h - 1)..gapBottom.coerceIn(0, h - 1)) {
					val c = bitmap.getPixel(px, y)
					val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
					if (lum < 120.0) {
						darkHits++
						break
					}
				}
			}
			return darkHits >= 2
		}
	}

	private fun areBlocksClose(r1: Rect, r2: Rect, isVertical: Boolean): Boolean {
		if (isVertical) {
			val verticalOverlap = minOf(r1.bottom, r2.bottom) - maxOf(r1.top, r2.top)
			val minH = minOf(r1.height(), r2.height()).coerceAtLeast(1)
			if (verticalOverlap < minH * 0.25f) return false
		} else {
			val horizontalOverlap = minOf(r1.right, r2.right) - maxOf(r1.left, r2.left)
			val minW = minOf(r1.width(), r2.width()).coerceAtLeast(1)
			if (horizontalOverlap < minW * 0.25f) return false
		}

		val avgH = (r1.height() + r2.height()) / 2f
		val avgW = (r1.width() + r2.width()) / 2f
		
		return if (isVertical) {
			// Use column width (avgW) instead of tall column height (avgH) so adjacent bubbles never fuse
			val thresholdX = (avgW * 0.70f).toInt().coerceIn(8, 28)
			val thresholdY = (avgH * 0.08f).toInt().coerceIn(2, 10)
			val expanded = Rect(r1)
			expanded.inset(-thresholdX, -thresholdY)
			Rect.intersects(expanded, r2)
		} else {
			val thresholdX = (avgW * 0.08f).toInt().coerceIn(2, 10)
			val thresholdY = (avgH * 0.70f).toInt().coerceIn(8, 28)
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
		// Refined contrast matrix: moderate scale, smaller offset
		val colorMatrix = android.graphics.ColorMatrix(floatArrayOf(
			1.8f, 0f, 0f, 0f, -60f,
			0f, 1.8f, 0f, 0f, -60f,
			0f, 0f, 1.8f, 0f, -60f,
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
	val backgroundColor: Int = Color.WHITE
)