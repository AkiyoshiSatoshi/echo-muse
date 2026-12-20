package jp.nuits.echomuse.service

import java.util.UUID

enum class RecoveryPhase { SUSPENDED, EXPLAINING, OFFER, SENDING, SENT, AUDIO_FAILED, SEND_FAILED }

data class VmRecovery(
    val vmId: String,
    val phase: RecoveryPhase = RecoveryPhase.SUSPENDED,
    val chatId: String = UUID.randomUUID().toString(),
)

internal fun EchoMuseUiState.observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
    if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
    val current = recovery?.takeIf { it.vmId == vmId }
    if (!suspended || current?.phase == RecoveryPhase.SUSPENDED) return copy(recovery = current)
    return copy(recovery = VmRecovery(vmId), errorSeverity = ErrorSeverity.NONE, errorMessage = "")
}

internal fun EchoMuseUiState.recoveryOnRegistration(owner: String, vmId: String): VmRecovery? {
    val current = recovery?.takeIf { it.vmId == vmId && pairedOwnerKey == owner } ?: return null
    return if (current.phase == RecoveryPhase.SUSPENDED) current.copy(phase = RecoveryPhase.EXPLAINING) else current
}
