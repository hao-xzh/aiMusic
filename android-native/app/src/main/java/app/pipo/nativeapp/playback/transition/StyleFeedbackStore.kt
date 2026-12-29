package app.pipo.nativeapp.playback.transition

import android.content.Context

/**
 * 过渡风格的用户反馈：接歌后很快被手动切走 = 这种接法不受欢迎，降权；
 * 下一首被完整听完 = 轻微加权。偏置直接加到规划器评分上，范围有界，不会让某种风格被永久封死。
 */
class StyleFeedbackStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cache: Map<String, Float> = prefs.all.mapNotNull { (key, value) ->
        (value as? Float)?.let { key to it }
    }.toMap()

    fun biases(): Map<String, Float> = cache

    fun penalize(styleId: String) = adjust(styleId, SKIP_PENALTY)

    fun reward(styleId: String) = adjust(styleId, COMPLETE_REWARD)

    @Synchronized
    private fun adjust(styleId: String, delta: Float) {
        val value = ((cache[styleId] ?: 0f) + delta).coerceIn(MIN_BIAS, MAX_BIAS)
        cache = cache + (styleId to value)
        prefs.edit().putFloat(styleId, value).apply()
    }

    private companion object {
        private const val PREFS_NAME = "smart_transition_feedback"
        private const val SKIP_PENALTY = -0.1f
        private const val COMPLETE_REWARD = 0.02f
        private const val MIN_BIAS = -0.6f
        private const val MAX_BIAS = 0.3f
    }
}
