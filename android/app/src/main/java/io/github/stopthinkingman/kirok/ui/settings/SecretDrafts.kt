package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel

/**
 * Keys, tokens and addresses that are typed but not saved yet. They live in memory only: this survives folding and
 * turning the device, and is gone when settings are closed or the process ends. Never put them in rememberSaveable,
 * which writes to the saved state (Bundle) of the activity.
 */
class SecretDrafts : ViewModel() {
    private class Draft(val saved: String, val state: MutableState<String>)

    private val drafts = mutableMapOf<String, Draft>()

    /** The draft of [key], started over from [saved] when the stored value has changed since. */
    fun of(key: String, saved: String): MutableState<String> =
        (drafts[key]?.takeIf { it.saved == saved } ?: Draft(saved, mutableStateOf(saved)).also { drafts[key] = it }).state

    override fun onCleared() = drafts.clear()
}

/** Provided by the settings screen; elsewhere (first start, home checklist) a draft lasts as long as its composition. */
val LocalSecretDrafts = staticCompositionLocalOf<SecretDrafts?> { null }

@Composable
fun rememberSecretDraft(key: String, saved: String): MutableState<String> {
    val drafts = LocalSecretDrafts.current
    return remember(drafts, key, saved) { drafts?.of(key, saved) ?: mutableStateOf(saved) }
}
