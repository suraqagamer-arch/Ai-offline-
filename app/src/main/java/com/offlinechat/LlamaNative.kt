package com.offlinechat

import kotlin.math.max

object LlamaNative {
    init {
        System.loadLibrary("llama_jni")
    }

    external fun nativeLoadModel(path: String, contextLength: Int, threads: Int): Boolean
    external fun nativeGenerate(
        prompt: String,
        maxTokens: Int,
        topK: Int,
        topP: Float,
        temperature: Float,
        repeatPenalty: Float,
        onToken: (String) -> Unit
    ): Boolean
    external fun nativeUnloadModel()
    external fun nativeFreeResources()
}

data class AppSettings(
    val contextLength: Int = 1024,
    val threads: Int = 2,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.1f,
    val studyMode: Boolean = true
) {
    companion object {
        fun from(preferences: android.content.SharedPreferences) = AppSettings(
            contextLength = preferences.getInt("contextLength", 1024).coerceIn(256, 4096),
            threads = preferences.getInt("threads", 2).coerceIn(1, 8),
            temperature = preferences.getFloat("temperature", 0.7f).coerceIn(0.1f, 2f),
            topK = preferences.getInt("topK", 40).coerceIn(1, 100),
            topP = preferences.getFloat("topP", 0.9f).coerceIn(0.1f, 1f),
            repeatPenalty = preferences.getFloat("repeatPenalty", 1.1f).coerceIn(1f, 2f),
            studyMode = preferences.getBoolean("studyMode", true)
        )
    }

    fun store(preferences: android.content.SharedPreferences) {
        preferences.edit()
            .putInt("contextLength", contextLength.coerceIn(256, 4096))
            .putInt("threads", threads.coerceIn(1, 8))
            .putFloat("temperature", temperature.coerceIn(0.1f, 2f))
            .putInt("topK", topK.coerceIn(1, 100))
            .putFloat("topP", topP.coerceIn(0.1f, 1f))
            .putFloat("repeatPenalty", max(1f, repeatPenalty).coerceAtMost(2f))
            .putBoolean("studyMode", studyMode)
            .apply()
    }
}
