package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class VmRecoveryTest {
    private val offline = EchoMuseUiState(isPaired = true, pairedOwnerKey = "a")

    @Test fun onlySuspensionOfTheCurrentPairingShowsTheWebNotice() {
        assertNull(offline.observeVm("a", "vm", false).suspendedVmId)
        assertNull(offline.observeVm("b", "vm", true).suspendedVmId)
        assertNull(offline.copy(isPaired = false).observeVm("a", "vm", true).suspendedVmId)
        assertNull(offline.copy(linkConnected = true).observeVm("a", "vm", true).suspendedVmId)
    }

    @Test fun keepNoticeUntilRegistrationUnlessTheTargetChanges() {
        val asleep = offline.observeVm("a", "vm", true)
        assertEquals("vm", asleep.suspendedVmId)
        assertEquals(asleep, asleep.observeVm("a", "vm", true))
        assertEquals(asleep, asleep.observeVm("a", "vm", false))
        assertNull(asleep.observeVm("a", "other", false).suspendedVmId)
        assertEquals("other", asleep.observeVm("a", "other", true).suspendedVmId)
    }
}
