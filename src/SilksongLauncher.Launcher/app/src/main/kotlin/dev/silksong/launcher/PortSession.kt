package dev.silksong.launcher

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal sealed interface PortState

internal data class PortProgress(
    val number: Int = 0,
    val count: Int = 0,
    val title: String = "Starting",
    val sub: String = "",
    val fraction: Float = -1f,
    val note: String = "",
) : PortState {
    val indeterminate get() = !fraction.isFinite() || fraction < 0f
    val units get() = (fraction.coerceIn(0f, 1f) * 1000).toInt()

    // A decimal place shows movement early in a multi-gigabyte download.
    val percent: String get() = when {
        indeterminate -> ""
        units < 100 -> String.format("%.1f%%", units / 10f)
        else -> "${units / 10}%"
    }
    val detail get() = listOf(percent, sub.takeUnless { it == title }.orEmpty(), note)
        .filter { it.isNotBlank() }.joinToString("   ")
}

internal data class PortResult(
    val message: String,
    val success: Boolean = false,
    val steamExpired: Boolean = false,
    val gogExpired: Boolean = false,
) : PortState

// A single run in :launcher. Only the service writes progress. Both the
// notification and any replacement setup screen can subscribe at any time.
internal class PortSession(val download: TokenStore.Credentials?, val gog: Boolean) {
    private val updates = MutableStateFlow<PortState>(PortProgress())
    var installerChosen = false

    suspend fun observe(onProgress: suspend (PortProgress) -> Unit): PortResult {
        return updates.first { state ->
            if (state is PortProgress) onProgress(state)
            state is PortResult
        } as PortResult
    }

    fun report(state: PortState) {
        updates.value = state
    }
}
