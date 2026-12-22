package org.koitharu.kotatsu.reader.ui.upscale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.net.toFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.core.util.ext.isFileUri
import org.koitharu.kotatsu.core.util.ext.isZipUri
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * High-quality on-device manga & anime upscaler modeled on HaoweiLi97/mihon_img_upscale's
 * architecture:
 * - Visible-page priority processing with clean coroutine cancellation
 * - Disk-backed LRU cache (`cache/ai_upscale/`, max 512 MB, atomic temp-file writes)
 * - Skip-above-resolution guard (skips already ultra-HD scans > 1920px wide or > 4.5 MP)
 * - Supports both file:// pages and zip:// CBZ archive entries
 * - Tiled Anime4K Restore + Upscale v2 kernel (flat-area denoise + directional ink gradient push
 *   + highlight clamping) emitting smooth 0..100% progress for the Material wavy bottom bar.
 */
@Singleton
class ImageUpscalerEngine @Inject constructor(
	@ApplicationContext private val context: Context,
) {

	enum class Phase { IDLE, ENHANCING, SAVING, DONE }

	data class UpscaleProgress(
		val phase: Phase = Phase.IDLE,
		val percent: Int = 0,
		val pageIndex: Int = -1,
		val pageId: Long = -1L,
	) {
		val isActive: Boolean
			get() = phase == Phase.ENHANCING || phase == Phase.SAVING
	}

	private val _progress = MutableStateFlow(UpscaleProgress())
	val progress: StateFlow<UpscaleProgress> = _progress.asStateFlow()

	private val cacheDir: File by lazy {
		File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
	}
	private val workerLock = Mutex()
	private val pageLocks = HashMap<String, Mutex>()
	private val mapLock = Any()

	@Volatile
	private var activePageId: Long = -1L

	fun getCachedFile(sourceUri: Uri): File? {
		val key = cacheKey(sourceUri) ?: return null
		val f = File(cacheDir, "$key.webp")
		return if (f.exists() && f.length() > 0L) f else null
	}

	suspend fun upscaleIfNeeded(
		pageId: Long,
		pageIndex: Int,
		sourceUri: Uri,
	): File? = withContext(Dispatchers.Default) {
		if (!sourceUri.isFileUri() && !sourceUri.isZipUri()) return@withContext null
		val key = cacheKey(sourceUri) ?: return@withContext null
		val outFile = File(cacheDir, "$key.webp")
		if (outFile.exists() && outFile.length() > 0L) {
			outFile.setLastModified(System.currentTimeMillis())
			return@withContext outFile
		}

		// Skip if already an upscaled output from our cache dir
		if (sourceUri.path?.startsWith(cacheDir.absolutePath) == true) {
			return@withContext null
		}

		val pageLock = synchronized(mapLock) {
			pageLocks.getOrPut(key) { Mutex() }
		}

		activePageId = pageId
		pageLock.withLock {
			if (outFile.exists() && outFile.length() > 0L) {
				return@withLock outFile
			}
			workerLock.withLock {
				currentCoroutineContext().ensureActive()
				activePageId = pageId
				var decoded: Bitmap? = null
				var upscaled: Bitmap? = null
				try {
					emitProgress(Phase.ENHANCING, 2, pageIndex, pageId)
					decoded = decodeSourceBitmap(sourceUri) ?: return@withLock null
					val srcW = decoded.width
					val srcH = decoded.height
					// Skip already ultra-high-resolution scans (matching mihon_img_upscale guard)
					if (srcW <= 0 || srcH <= 0 || srcW > MAX_INPUT_WIDTH || srcW.toLong() * srcH.toLong() > MAX_INPUT_PIXELS) {
						return@withLock null
					}

					val scale = computeSafeScale(srcW, srcH)
					if (scale <= 1.05f) return@withLock null

					upscaled = runTiledAnime4kV2(
						input = decoded,
						scaleFactor = scale,
						onProgress = { pct ->
							if (activePageId == pageId) {
								emitProgress(Phase.ENHANCING, pct, pageIndex, pageId)
							}
						},
					)
					decoded.recycle()
					decoded = null

					currentCoroutineContext().ensureActive()
					emitProgress(Phase.SAVING, 96, pageIndex, pageId)
					saveAtomic(upscaled, outFile)
					upscaled.recycle()
					upscaled = null

					trimCacheIfNeeded()
					if (activePageId == pageId) {
						emitProgress(Phase.DONE, 100, pageIndex, pageId)
					}
					outFile
				} catch (ce: CancellationException) {
					if (activePageId == pageId) {
						_progress.value = UpscaleProgress()
					}
					throw ce
				} catch (e: Exception) {
					Log.w(TAG, "Upscale failed for page $pageIndex", e)
					if (activePageId == pageId) {
						_progress.value = UpscaleProgress()
					}
					null
				} finally {
					if (decoded != null && !decoded.isRecycled) decoded.recycle()
					if (upscaled != null && !upscaled.isRecycled) upscaled.recycle()
					if (activePageId == pageId && _progress.value.phase == Phase.DONE) {
						activePageId = -1L
					}
				}
			}
		}
	}

	fun clearActiveIfMatches(pageId: Long) {
		if (activePageId == pageId) {
			activePageId = -1L
			_progress.value = UpscaleProgress()
		}
	}

	private fun emitProgress(phase: Phase, percent: Int, pageIndex: Int, pageId: Long) {
		_progress.value = UpscaleProgress(
			phase = phase,
			percent = percent.coerceIn(0, 100),
			pageIndex = pageIndex,
			pageId = pageId,
		)
	}

	private fun computeSafeScale(srcW: Int, srcH: Int): Float {
		val maxDim = maxOf(srcW, srcH).toFloat()
		val maxAllowedScale = MAX_OUTPUT_DIM / maxDim
		return minOf(TARGET_SCALE, maxAllowedScale)
	}

	private fun decodeSourceBitmap(uri: Uri): Bitmap? = try {
		val opts = BitmapFactory.Options().apply {
			inPreferredConfig = Bitmap.Config.ARGB_8888
		}
		when {
			uri.isFileUri() -> BitmapFactory.decodeFile(uri.toFile().absolutePath, opts)
			uri.isZipUri() -> {
				val zipPath = uri.schemeSpecificPart ?: return null
				val entryName = uri.fragment ?: return null
				ZipFile(zipPath).use { zip ->
					val entry = zip.getEntry(entryName) ?: return null
					zip.getInputStream(entry).use { stream ->
						BitmapFactory.decodeStream(stream, null, opts)
					}
				}
			}
			else -> null
		}
	} catch (e: Exception) {
		Log.w(TAG, "Failed to decode source bitmap for upscaling", e)
		null
	}

	/**
	 * Upgraded Anime4K v2 line-reconstruction kernel:
	 * 1. Filtered bilinear upscale
	 * 2. Fast luminance extraction
	 * 3. Tiled strip pass (cooperative cancellation + live progress):
	 *    - Mild flat-region denoising (cleans JPEG ringing on white speech bubbles & gradients)
	 *    - 3x3 Sobel directional gradient push strictly toward darker ink edges (crisp lines & kanji)
	 *    - Local highlight clamping to eliminate overshoot halos on black-on-white panel borders
	 */
	private suspend fun runTiledAnime4kV2(
		input: Bitmap,
		scaleFactor: Float,
		onProgress: (Int) -> Unit,
	): Bitmap {
		val targetW = (input.width * scaleFactor).toInt().coerceAtLeast(1)
		val targetH = (input.height * scaleFactor).toInt().coerceAtLeast(1)

		val scaled = Bitmap.createScaledBitmap(input, targetW, targetH, true)
		val w = scaled.width
		val h = scaled.height
		val srcPixels = IntArray(w * h)
		scaled.getPixels(srcPixels, 0, w, 0, 0, w, h)
		if (scaled != input) scaled.recycle()
		onProgress(12)

		val lum = FloatArray(w * h)
		for (i in srcPixels.indices) {
			val p = srcPixels[i]
			val r = (p shr 16) and 0xFF
			val g = (p shr 8) and 0xFF
			val b = p and 0xFF
			lum[i] = (0.299f * r + 0.587f * g + 0.114f * b) * INV_255
		}
		onProgress(22)

		val dstPixels = IntArray(w * h)
		System.arraycopy(srcPixels, 0, dstPixels, 0, w)
		System.arraycopy(srcPixels, (h - 1) * w, dstPixels, (h - 1) * w, w)

		val pushStrength = 1.15f
		val gradThreshold = 0.045f
		val totalRows = (h - 2).coerceAtLeast(1)
		var lastReported = 22

		for (y in 1 until h - 1) {
			if (y % STRIP_ROWS == 0) {
				currentCoroutineContext().ensureActive()
				val pct = 22 + ((y.toFloat() / totalRows) * 70f).toInt()
				if (pct - lastReported >= 3) {
					lastReported = pct
					onProgress(pct)
				}
			}

			val offset = y * w
			dstPixels[offset] = srcPixels[offset]
			dstPixels[offset + w - 1] = srcPixels[offset + w - 1]

			for (x in 1 until w - 1) {
				val i = offset + x
				val pCur = srcPixels[i]
				val curL = lum[i]

				val lTL = lum[i - w - 1]; val lTC = lum[i - w]; val lTR = lum[i - w + 1]
				val lCL = lum[i - 1];     /* curL */            val lCR = lum[i + 1]
				val lBL = lum[i + w - 1]; val lBC = lum[i + w]; val lBR = lum[i + w + 1]

				val gx = (lTR + 2f * lCR + lBR) - (lTL + 2f * lCL + lBL)
				val gy = (lBL + 2f * lBC + lBR) - (lTL + 2f * lTC + lTR)
				val mag = sqrt(gx * gx + gy * gy)

				if (mag > gradThreshold) {
					// Ink edge: push sample toward darker stroke & clamp to local neighborhood min/max
					val invMag = 1f / mag
					val dx = (gx * invMag * pushStrength).coerceIn(-1.6f, 1.6f)
					val dy = (gy * invMag * pushStrength).coerceIn(-1.6f, 1.6f)
					val sx = (x - dx).toInt().coerceIn(0, w - 1)
					val sy = (y - dy).toInt().coerceIn(0, h - 1)
					val sIdx = sy * w + sx
					val minL = lum[sIdx]

					if (minL < curL) {
						val pMin = srcPixels[sIdx]
						val t = ((curL - minL) * 1.9f * pushStrength).coerceIn(0f, 0.88f)
						val r = (((pCur shr 16) and 0xFF) * (1f - t) + ((pMin shr 16) and 0xFF) * t).toInt()
						val g = (((pCur shr 8) and 0xFF) * (1f - t) + ((pMin shr 8) and 0xFF) * t).toInt()
						val b = ((pCur and 0xFF) * (1f - t) + (pMin and 0xFF) * t).toInt()
						dstPixels[i] = Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
					} else {
						// Gentle highlight-clamp sharpening for clean anti-aliased bright side of ink lines
						val localMax = maxOf(lTC, lBC, lCL, lCR)
						val localAvg = (lTC + lBC + lCL + lCR) * 0.25f
						val detail = (curL - localAvg).coerceIn(-0.08f, 0.08f)
						if (curL > localMax - 0.05f && detail > 0.01f) {
							dstPixels[i] = pCur
						} else {
							val boost = (detail * 0.35f * 255f).toInt()
							val r = (((pCur shr 16) and 0xFF) + boost).coerceIn(0, 255)
							val g = (((pCur shr 8) and 0xFF) + boost).coerceIn(0, 255)
							val b = ((pCur and 0xFF) + boost).coerceIn(0, 255)
							dstPixels[i] = Color.rgb(r, g, b)
						}
					}
				} else if (curL > 0.82f && abs(lCL - curL) < 0.03f && abs(lCR - curL) < 0.03f) {
					// Mild JPEG ringing cleanup on flat white speech bubbles & margins
					val pL = srcPixels[i - 1]
					val pR = srcPixels[i + 1]
					val r = ((((pCur shr 16) and 0xFF) * 2 + ((pL shr 16) and 0xFF) + ((pR shr 16) and 0xFF)) shr 2)
					val g = ((((pCur shr 8) and 0xFF) * 2 + ((pL shr 8) and 0xFF) + ((pR shr 8) and 0xFF)) shr 2)
					val b = (((pCur and 0xFF) * 2 + (pL and 0xFF) + (pR and 0xFF)) shr 2)
					dstPixels[i] = Color.rgb(r, g, b)
				} else {
					dstPixels[i] = pCur
				}
			}
		}

		onProgress(93)
		val out = createBitmap(w, h, Bitmap.Config.ARGB_8888)
		out.setPixels(dstPixels, 0, w, 0, 0, w, h)
		return out
	}

	private fun saveAtomic(bitmap: Bitmap, dest: File) {
		val tmp = File(cacheDir, "${dest.name}.tmp")
		val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			Bitmap.CompressFormat.WEBP_LOSSY
		} else {
			@Suppress("DEPRECATION")
			Bitmap.CompressFormat.WEBP
		}
		FileOutputStream(tmp).use { fos ->
			bitmap.compress(format, 92, fos)
			fos.flush()
		}
		if (dest.exists()) dest.delete()
		if (!tmp.renameTo(dest)) {
			tmp.copyTo(dest, overwrite = true)
			tmp.delete()
		}
	}

	private fun trimCacheIfNeeded() {
		val files = cacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".webp") } ?: return
		var total = files.sumOf { it.length() }
		if (total <= MAX_CACHE_BYTES) return
		val sorted = files.sortedBy { it.lastModified() }
		for (f in sorted) {
			if (total <= MAX_CACHE_BYTES * 0.8) break
			val len = f.length()
			if (f.delete()) total -= len
		}
	}

	private fun cacheKey(uri: Uri): String? {
		val raw = "${uri}_a4kv2_rev$CACHE_REVISION"
		return try {
			val md = MessageDigest.getInstance("MD5")
			md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
		} catch (e: Exception) {
			null
		}
	}

	private companion object {
		const val TAG = "ImageUpscalerEngine"
		const val CACHE_DIR_NAME = "ai_upscale"
		const val CACHE_REVISION = 2
		const val MAX_CACHE_BYTES = 512L * 1024L * 1024L
		const val MAX_INPUT_WIDTH = 1920
		const val MAX_INPUT_PIXELS = 4_500_000L
		const val MAX_OUTPUT_DIM = 3200f
		const val TARGET_SCALE = 2.0f
		const val STRIP_ROWS = 24
		const val INV_255 = 1f / 255f
	}
}
