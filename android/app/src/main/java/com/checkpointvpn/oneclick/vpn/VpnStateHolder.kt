package com.checkpointvpn.oneclick.vpn

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnStatus {
    IDLE,
    CONNECTING,
    CONNECTED,
}

data class VpnUiState(
    val status: VpnStatus = VpnStatus.IDLE,
    val server: String? = null,
    val ipAddress: String? = null,
    val lastError: String? = null,
)

object VpnStateHolder {
    private val _state = MutableStateFlow(VpnUiState())
    val state: StateFlow<VpnUiState> = _state.asStateFlow()

    fun update(context: Context, transform: (VpnUiState) -> VpnUiState) {
        _state.value = transform(_state.value)
        runCatching {
            TileService.requestListeningState(
                context.applicationContext,
                ComponentName(context.applicationContext, CheckpointTileService::class.java)
            )
        }
    }

    fun clearError(context: Context) = update(context) { it.copy(lastError = null) }
}
