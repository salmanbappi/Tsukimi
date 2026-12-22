package org.koitharu.kotatsu.core.model

enum class TranslationEngine(val isLlm: Boolean, val defaultBaseUrl: String = "") {
	ML_KIT(isLlm = false),
	DEEPL(isLlm = false),
	GROQ(isLlm = true, defaultBaseUrl = "https://api.groq.com/openai/v1"),
	OPENAI(isLlm = true, defaultBaseUrl = "https://api.openai.com/v1"),
	GEMINI(isLlm = true, defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta"),
	ANTHROPIC(isLlm = true, defaultBaseUrl = "https://api.anthropic.com/v1"),
	OPENROUTER(isLlm = true, defaultBaseUrl = "https://openrouter.ai/api/v1"),
	CUSTOM(isLlm = true, defaultBaseUrl = "");

	companion object {
		val DEFAULT = ML_KIT
	}
}
