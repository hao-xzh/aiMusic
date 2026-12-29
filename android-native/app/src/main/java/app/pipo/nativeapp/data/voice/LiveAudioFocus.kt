package app.pipo.nativeapp.data.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The call owns system focus; Pipo's music shares it at reduced volume. */
internal object LiveAudioFocus {
    private val mutableActive = MutableStateFlow(false)
    val active = mutableActive.asStateFlow()
    private var owner: Any? = null

    @Synchronized fun acquire(token: Any): Boolean {
        if (owner != null && owner !== token) return false
        owner = token
        mutableActive.value = true
        return true
    }

    @Synchronized fun release(token: Any) {
        if (owner !== token) return
        owner = null
        mutableActive.value = false
    }
}
