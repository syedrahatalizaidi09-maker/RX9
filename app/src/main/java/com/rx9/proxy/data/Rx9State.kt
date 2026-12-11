package com.rx9.proxy.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { IDLE, FINDING, CONNECTING, CONNECTED, ERROR }

data class UiState(
    val phase: Phase = Phase.IDLE,
    val message: String = "",
    val countryCode: String = "",
    val secure: Boolean = false,
    val serverLabel: String = "",
    val typeLabel: String = "",
    val pingMs: Long = -1,
    val serversFound: Int = 0,
    val connectedAt: Long = 0L,
    val bytes: Long = 0L,
)

/** Shared live state between the VPN service and the UI (same process). */
object Rx9State {
    val state = MutableStateFlow(UiState())

    fun update(block: (UiState) -> UiState) = state.update(block)

    val isBusy: Boolean
        get() = state.value.phase.let { it == Phase.FINDING || it == Phase.CONNECTING || it == Phase.CONNECTED }
}
