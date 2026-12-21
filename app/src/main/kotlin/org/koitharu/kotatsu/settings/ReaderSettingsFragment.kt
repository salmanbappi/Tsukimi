package org.koitharu.kotatsu.settings

import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import dagger.hilt.android.AndroidEntryPoint
import com.google.android.material.snackbar.Snackbar
import javax.inject.Inject
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.model.TranslationEngine
import org.koitharu.kotatsu.core.model.ZoomMode
import org.koitharu.kotatsu.core.nav.router
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.prefs.ReaderAnimation
import org.koitharu.kotatsu.core.prefs.ReaderBackground
import org.koitharu.kotatsu.core.prefs.ReaderControl
import org.koitharu.kotatsu.core.prefs.ReaderMode
import org.koitharu.kotatsu.core.ui.BasePreferenceFragment
import org.koitharu.kotatsu.core.util.ext.setDefaultValueCompat
import org.koitharu.kotatsu.parsers.util.mapToSet
import org.koitharu.kotatsu.parsers.util.names
import org.koitharu.kotatsu.reader.ui.ai.AiFeatureManager
import org.koitharu.kotatsu.settings.utils.MultiSummaryProvider
import org.koitharu.kotatsu.settings.utils.PercentSummaryProvider
import org.koitharu.kotatsu.settings.utils.SliderPreference

@AndroidEntryPoint
class ReaderSettingsFragment :
	BasePreferenceFragment(R.string.reader_settings),
	SharedPreferences.OnSharedPreferenceChangeListener {

	@Inject
	lateinit var aiFeatureManager: AiFeatureManager

	override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
		addPreferencesFromResource(R.xml.pref_reader)
		findPreference<ListPreference>(AppSettings.KEY_READER_MODE)?.run {
			entryValues = ReaderMode.entries.names()
			setDefaultValueCompat(ReaderMode.STANDARD.name)
		}
		findPreference<ListPreference>(AppSettings.KEY_READER_ORIENTATION)?.run {
			entryValues = arrayOf(
				ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED.toString(),
				ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR.toString(),
				ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT.toString(),
				ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE.toString(),
			)
			setDefaultValueCompat(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED.toString())
		}
		findPreference<MultiSelectListPreference>(AppSettings.KEY_READER_CONTROLS)?.run {
			entryValues = ReaderControl.entries.names()
			setDefaultValueCompat(ReaderControl.DEFAULT.mapToSet { it.name })
			summaryProvider = MultiSummaryProvider(R.string.none)
		}
		findPreference<ListPreference>(AppSettings.KEY_READER_BACKGROUND)?.run {
			entryValues = ReaderBackground.entries.names()
			setDefaultValueCompat(ReaderBackground.DEFAULT.name)
		}
		findPreference<ListPreference>(AppSettings.KEY_READER_ANIMATION)?.run {
			entryValues = ReaderAnimation.entries.names()
			setDefaultValueCompat(ReaderAnimation.DEFAULT.name)
		}
		findPreference<ListPreference>(AppSettings.KEY_ZOOM_MODE)?.run {
			entryValues = ZoomMode.entries.names()
			setDefaultValueCompat(ZoomMode.FIT_CENTER.name)
		}
		findPreference<MultiSelectListPreference>(AppSettings.KEY_READER_CROP)?.run {
			summaryProvider = MultiSummaryProvider(R.string.disabled)
		}
		findPreference<SliderPreference>(AppSettings.KEY_WEBTOON_ZOOM_OUT)?.summaryProvider = PercentSummaryProvider()
		findPreference<SliderPreference>(AppSettings.KEY_AI_CONTEXT_PAGES)?.summaryProvider = Preference.SummaryProvider<SliderPreference> { pref ->
			getString(R.string.ai_context_pages_summary, pref.value.toInt().coerceIn(3, 10))
		}
		findPreference<ListPreference>(AppSettings.KEY_AI_MODEL_SELECTOR)?.setOnPreferenceChangeListener { pref, newValue ->
			val modelId = (newValue as? String)?.trim()?.takeIf { it.isNotEmpty() }
			settings.setSelectedModelForEngine(settings.aiTranslationEngine, modelId)
			pref.summary = modelId ?: getString(R.string.ai_model_auto)
			aiFeatureManager.clearCache()
			true
		}
		updateReaderModeDependency()
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
		super.onViewCreated(view, savedInstanceState)
		settings.subscribe(this)
		updateAiSettingsVisibility()
	}

	override fun onDestroyView() {
		settings.unsubscribe(this)
		super.onDestroyView()
	}

	override fun onPreferenceTreeClick(preference: Preference): Boolean {
		return when (preference.key) {
			AppSettings.KEY_READER_TAP_ACTIONS -> {
				router.openReaderTapGridSettings()
				true
			}

			AppSettings.KEY_ERASE_TUTORIAL -> {
				settings.reopenTip(AppSettings.TIP_ERASE_TUTORIAL)
				Snackbar.make(listView, R.string.erase_tutorial_again_done, Snackbar.LENGTH_SHORT).show()
				true
			}

			KEY_AI_DOWNLOAD_LOCAL_MODEL -> {
				downloadLocalTranslationModel()
				true
			}

			KEY_AI_REFRESH_MODELS -> {
				refreshAvailableModels(forceNotify = true)
				true
			}

			else -> super.onPreferenceTreeClick(preference)
		}
	}

	override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
		when (key) {
			AppSettings.KEY_READER_MODE -> updateReaderModeDependency()
			AppSettings.KEY_AI_TRANSLATION,
			AppSettings.KEY_AI_TRANSLATION_ENGINE,
			AppSettings.KEY_AI_TRANSLATION_GROQ_KEY,
			AppSettings.KEY_AI_TRANSLATION_OPENAI_KEY,
			AppSettings.KEY_AI_TRANSLATION_GEMINI_KEY,
			AppSettings.KEY_AI_TRANSLATION_ANTHROPIC_KEY,
			AppSettings.KEY_AI_TRANSLATION_OPENROUTER_KEY,
			AppSettings.KEY_AI_TRANSLATION_CUSTOM_KEY,
			AppSettings.KEY_AI_TRANSLATION_CUSTOM_URL,
			AppSettings.KEY_AI_SOURCE_LANG,
			AppSettings.KEY_AI_TARGET_LANG -> {
				updateAiSettingsVisibility()
				if (settings.isAiTranslationEnabled && settings.aiTranslationEngine == TranslationEngine.ML_KIT) {
					refreshLocalModelStatus()
				}
				if (settings.isAiTranslationEnabled && settings.aiTranslationEngine.isLlm && key != AppSettings.KEY_AI_SOURCE_LANG && key != AppSettings.KEY_AI_TARGET_LANG) {
					refreshAvailableModels(forceNotify = false)
				}
			}
		}
	}

	private fun updateReaderModeDependency() {
		findPreference<Preference>(AppSettings.KEY_READER_MODE_DETECT)?.run {
			isEnabled = true
		}
	}

	private fun updateAiSettingsVisibility() {
		val enabled = settings.isAiTranslationEnabled
		val engine = settings.aiTranslationEngine
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_GROQ_KEY)?.isVisible =
			enabled && engine == TranslationEngine.GROQ
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_DEEPL_KEY)?.isVisible =
			enabled && engine == TranslationEngine.DEEPL
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_OPENAI_KEY)?.isVisible =
			enabled && engine == TranslationEngine.OPENAI
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_GEMINI_KEY)?.isVisible =
			enabled && engine == TranslationEngine.GEMINI
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_ANTHROPIC_KEY)?.isVisible =
			enabled && engine == TranslationEngine.ANTHROPIC
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_OPENROUTER_KEY)?.isVisible =
			enabled && engine == TranslationEngine.OPENROUTER
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_CUSTOM_URL)?.isVisible =
			enabled && engine == TranslationEngine.CUSTOM
		findPreference<Preference>(AppSettings.KEY_AI_TRANSLATION_CUSTOM_KEY)?.isVisible =
			enabled && engine == TranslationEngine.CUSTOM
		findPreference<ListPreference>(AppSettings.KEY_AI_MODEL_SELECTOR)?.run {
			isVisible = enabled && engine.isLlm
			val selected = settings.getSelectedModelForEngine(engine)
			summary = selected ?: getString(R.string.ai_model_auto)
		}
		findPreference<Preference>(KEY_AI_REFRESH_MODELS)?.isVisible =
			enabled && engine.isLlm
		findPreference<Preference>(AppSettings.KEY_AI_VISION_MODE)?.isVisible =
			enabled && engine.isLlm
		findPreference<Preference>(AppSettings.KEY_AI_CONTEXT_PAGES)?.isVisible =
			enabled && engine.isLlm
		findPreference<Preference>(KEY_AI_DOWNLOAD_LOCAL_MODEL)?.isVisible =
			enabled && engine == TranslationEngine.ML_KIT
		if (enabled && engine == TranslationEngine.ML_KIT) {
			refreshLocalModelStatus()
		} else if (enabled && engine.isLlm) {
			refreshAvailableModels(forceNotify = false)
		}
	}

	private fun refreshAvailableModels(forceNotify: Boolean) {
		if (view == null) return
		val engine = settings.aiTranslationEngine
		if (!engine.isLlm) return
		val modelPref = findPreference<ListPreference>(AppSettings.KEY_AI_MODEL_SELECTOR) ?: return
		val refreshPref = findPreference<Preference>(KEY_AI_REFRESH_MODELS)
		if (settings.getApiKeyForEngine(engine).isNullOrBlank() && engine != TranslationEngine.CUSTOM) {
			modelPref.entries = arrayOf(getString(R.string.ai_model_auto))
			modelPref.entryValues = arrayOf("")
			modelPref.summary = getString(R.string.ai_model_auto)
			return
		}
		if (forceNotify) {
			refreshPref?.isEnabled = false
			refreshPref?.setSummary(R.string.ai_model_loading)
		}
		viewLifecycleOwner.lifecycleScope.launch {
			val models = aiFeatureManager.fetchAvailableModels(engine)
			refreshPref?.isEnabled = true
			if (models.isNotEmpty()) {
				val entries = (listOf(getString(R.string.ai_model_auto)) + models).toTypedArray()
				val values = (listOf("") + models).toTypedArray()
				modelPref.entries = entries
				modelPref.entryValues = values
				val current = settings.getSelectedModelForEngine(engine)
				val effectiveValue = if (current != null && models.contains(current)) current else ""
				modelPref.value = effectiveValue
				modelPref.summary = if (effectiveValue.isNotEmpty()) effectiveValue else getString(R.string.ai_model_auto)
				refreshPref?.summary = getString(R.string.ai_model_refresh_done, models.size)
				if (forceNotify) {
					view?.let {
						Snackbar.make(it, getString(R.string.ai_model_refresh_done, models.size), Snackbar.LENGTH_SHORT).show()
					}
				}
			} else {
				refreshPref?.setSummary(R.string.ai_model_refresh_failed)
				if (forceNotify) {
					view?.let { Snackbar.make(it, R.string.ai_model_refresh_failed, Snackbar.LENGTH_LONG).show() }
				}
			}
		}
	}

	private fun refreshLocalModelStatus() {
		if (view == null) return
		val pref = findPreference<Preference>(KEY_AI_DOWNLOAD_LOCAL_MODEL) ?: return
		viewLifecycleOwner.lifecycleScope.launch {
			val ready = aiFeatureManager.isLocalModelDownloaded()
			pref.setSummary(if (ready) R.string.ai_model_downloaded else R.string.ai_download_model_summary)
		}
	}

	private fun downloadLocalTranslationModel() {
		val pref = findPreference<Preference>(KEY_AI_DOWNLOAD_LOCAL_MODEL) ?: return
		pref.isEnabled = false
		pref.setSummary(R.string.ai_model_downloading)
		viewLifecycleOwner.lifecycleScope.launch {
			val result = aiFeatureManager.downloadLocalModel()
			pref.isEnabled = true
			if (result.isSuccess) {
				pref.setSummary(R.string.ai_model_downloaded)
				view?.let { Snackbar.make(it, R.string.ai_model_downloaded, Snackbar.LENGTH_SHORT).show() }
			} else {
				pref.setSummary(R.string.ai_model_download_failed)
				view?.let { Snackbar.make(it, R.string.ai_model_download_failed, Snackbar.LENGTH_LONG).show() }
			}
		}
	}

	private companion object {
		const val KEY_AI_DOWNLOAD_LOCAL_MODEL = "ai_download_local_model"
		const val KEY_AI_REFRESH_MODELS = "ai_refresh_models"
	}
}
