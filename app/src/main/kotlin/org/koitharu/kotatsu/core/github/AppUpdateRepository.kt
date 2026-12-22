package org.koitharu.kotatsu.core.github

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.BuildConfig
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.network.BaseHttpClient
import org.koitharu.kotatsu.core.os.AppValidator
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.util.ext.asArrayList
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.json.mapJSONNotNull
import org.koitharu.kotatsu.parsers.util.parseJsonArray
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.suspendlazy.getOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val CONTENT_TYPE_APK = "application/vnd.android.package-archive"
private const val BUILD_TYPE_RELEASE = "release"

@Singleton
class AppUpdateRepository @Inject constructor(
	private val appValidator: AppValidator,
	private val settings: AppSettings,
	@BaseHttpClient private val okHttp: OkHttpClient,
	@ApplicationContext private val context: Context,
) {

	private val availableUpdate = MutableStateFlow<AppVersion?>(null)
	private val releasesUrl = buildString {
		append("https://api.github.com/repos/")
		append(context.getString(R.string.github_updates_repo))
		append("/releases?page=1&per_page=10")
	}

	val isUpdateAvailable: Boolean
		get() = availableUpdate.value != null

	fun observeAvailableUpdate() = availableUpdate.asStateFlow()

	suspend fun getAvailableVersions(): List<AppVersion> {
		android.util.Log.d("UPDATE_DEBUG", "=== Getting available versions from: $releasesUrl ===")
		val request = Request.Builder()
			.get()
			.url(releasesUrl)
		val jsonArray = okHttp.newCall(request.build()).await().parseJsonArray()
		android.util.Log.d("UPDATE_DEBUG", "GitHub API returned ${jsonArray.length()} releases")

		return jsonArray.mapJSONNotNull { json ->
			val releaseName = json.getString("name")
			val releaseTag = json.getString("tag_name")
			android.util.Log.d("UPDATE_DEBUG", "Processing release: '$releaseName' (tag: '$releaseTag')")

			val assets = json.optJSONArray("assets")
			android.util.Log.d("UPDATE_DEBUG", "  Assets found: ${assets?.length() ?: 0}")

			if (assets != null) {
				for (i in 0 until assets.length()) {
					val assetObj = assets.getJSONObject(i)
					val assetName = assetObj.optString("name", "unknown")
					val contentType = assetObj.optString("content_type", "unknown")
					android.util.Log.d("UPDATE_DEBUG", "    Asset $i: '$assetName' (content_type: '$contentType')")
				}
			}

			val asset = assets?.find { jo ->
				val contentType = jo.optString("content_type")
				val matches = contentType == CONTENT_TYPE_APK
				android.util.Log.d("UPDATE_DEBUG", "  Checking asset content_type: '$contentType' == '$CONTENT_TYPE_APK' -> $matches")
				matches
			}

			if (asset == null) {
				android.util.Log.d("UPDATE_DEBUG", "  No valid APK asset found for release '$releaseName'")
				return@mapJSONNotNull null
			}

			val versionName = releaseTag.removePrefix("v")
			android.util.Log.d("UPDATE_DEBUG", "  Creating AppVersion: name='$versionName' (from tag='$releaseTag'), versionId=${VersionId(versionName)}")

			AppVersion(
				id = json.getLong("id"),
				url = json.getString("html_url"),
				name = versionName,
				apkSize = asset.getLong("size"),
				apkUrl = asset.getString("browser_download_url"),
				description = json.getString("body"),
			)
		}
	}

	suspend fun fetchUpdate(): AppVersion? = withContext(Dispatchers.Default) {
		android.util.Log.d("UPDATE_DEBUG", "=== Starting fetchUpdate ===")

		if (!isUpdateSupported()) {
			android.util.Log.d("UPDATE_DEBUG", "Update not supported, returning null")
			return@withContext null
		}
		android.util.Log.d("UPDATE_DEBUG", "Update is supported, proceeding...")

		runCatchingCancellable {
			val installedName = try {
				context.packageManager.getPackageInfo(context.packageName, 0).versionName
			} catch (_: Exception) {
				null
			} ?: BuildConfig.VERSION_NAME
			val currentBase = VersionId(BuildConfig.VERSION_NAME)
			val isNightly = BuildConfig.BUILD_TYPE.equals("nightly", ignoreCase = true) ||
				installedName.startsWith('n', ignoreCase = true)
			val currentNightlyDate = if (installedName.startsWith('n', ignoreCase = true)) {
				installedName.filter(Char::isDigit).toIntOrNull()
			} else null
			android.util.Log.d(
				"UPDATE_DEBUG",
				"Installed='$installedName', BuildConfig='${BuildConfig.VERSION_NAME}', isNightly=$isNightly, nightlyDate=$currentNightlyDate",
			)

			val available = getAvailableVersions().asArrayList()
			available.sortBy { it.versionId }

			if (!isNightly && currentBase.isStable && !settings.isUnstableUpdatesAllowed) {
				available.retainAll { it.versionId.isStable }
			}

			val maxVersion = available.maxByOrNull { it.versionId } ?: return@runCatchingCancellable null

			if (isNightly) {
				// On preview builds, only prompt when a release has a strictly higher major.minor.build
				// than BuildConfig.VERSION_NAME (prevents self-prompting when installed version is e.g.
				// N20261221 while release tag is v3.0.116-r5138 for the exact same 3.0.116 build).
				val sameOrOlderBase = (maxVersion.versionId.major < currentBase.major) ||
					(maxVersion.versionId.major == currentBase.major && maxVersion.versionId.minor < currentBase.minor) ||
					(maxVersion.versionId.major == currentBase.major &&
						maxVersion.versionId.minor == currentBase.minor &&
						maxVersion.versionId.build <= currentBase.build)
				if (sameOrOlderBase) return@runCatchingCancellable null
				return@runCatchingCancellable maxVersion
			}

			maxVersion.takeIf { it.versionId > currentBase }
		}.onFailure {
			android.util.Log.e("UPDATE_DEBUG", "Error during update check", it)
			it.printStackTraceDebug()
		}.onSuccess {
			android.util.Log.d("UPDATE_DEBUG", "Setting availableUpdate to: ${it?.name}")
			availableUpdate.value = it
		}.getOrNull()
	}

	@Suppress("KotlinConstantConditions")
    fun isUpdateSupported(): Boolean {
		return true
	}

	private inline fun JSONArray.find(predicate: (JSONObject) -> Boolean): JSONObject? {
		val size = length()
		for (i in 0 until size) {
			val jo = getJSONObject(i)
			if (predicate(jo)) {
				return jo
			}
		}
		return null
	}
}
