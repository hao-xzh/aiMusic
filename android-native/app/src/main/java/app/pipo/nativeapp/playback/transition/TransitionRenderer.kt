package app.pipo.nativeapp.playback.transition

import app.pipo.nativeapp.data.RenderedTransition
import org.json.JSONObject

/** 异步渲染过渡桥接片段；结果在主线程回调，null = 渲染失败。 */
fun interface TransitionRenderer {
    fun render(pairKey: Long, args: JSONObject, onResult: (RenderedTransition?) -> Unit)
}
