package jp.nuits.echomuse.service

import jp.nuits.echomuse.protocol.RecoveryReply
import org.junit.Assert.*
import org.junit.Test

class VmRecoveryTest {
    private val offline = EchoMuseUiState(isPaired = true, pairedOwnerKey = "a")

    @Test fun normalReconnectAndOtherOwnersDoNotTriggerSpeech() {
        assertNull(offline.observeVm("a", "vm", false).recoveryOnRegistration("a", "vm"))
        assertNull(offline.observeVm("b", "vm", true).recovery)
        val asleep = offline.observeVm("a", "vm", true)
        assertNull(asleep.recoveryOnRegistration("b", "vm"))
        assertNull(asleep.recoveryOnRegistration("a", "other"))
        assertNull(asleep.observeVm("a", "other", false).recovery)
    }

    @Test fun repeatedPollsAndNameUpdatesShareOneRecovery() {
        val asleep = offline.observeVm("a", "vm", true)
        assertEquals(RecoveryPhase.SUSPENDED, asleep.recovery?.phase)
        assertEquals(asleep, asleep.observeVm("a", "vm", true))
        val connecting = asleep.observeVm("a", "vm", false)
        assertEquals(asleep, connecting)
        val explaining = connecting.recoveryOnRegistration("a", "vm")!!
        assertEquals(RecoveryPhase.EXPLAINING, explaining.phase)
        val connected = connecting.copy(linkConnected = true, recovery = explaining)
        assertSame(explaining, connected.recoveryOnRegistration("a", "vm"))
        val offered = explaining.copy(phase = RecoveryPhase.OFFER)
        assertSame(offered, connected.copy(recovery = offered).recoveryOnRegistration("a", "vm"))
    }

    @Test fun onlyExplicitApprovalOfConnectedOfferStartsOneRequest() {
        val runtime = EchoMuseRuntime
        val previous = runtime.state.value
        try {
            val offer = VmRecovery("vm", RecoveryPhase.OFFER)
            for (phase in RecoveryPhase.values()) {
                val initial = offline.copy(linkConnected = true, recovery = offer.copy(phase = phase))
                runtime.attachStoreForTest(null, initial)
                runtime.requestPeriodicCheck()
                runtime.requestPeriodicCheck()
                val expected = if (phase == RecoveryPhase.OFFER) RecoveryPhase.SENDING else phase
                assertEquals(offer.copy(phase = expected), runtime.state.value.recovery)
            }
            runtime.attachStoreForTest(null, offline.copy(recovery = offer))
            runtime.requestPeriodicCheck()
            assertEquals(offer, runtime.state.value.recovery)
            runtime.attachStoreForTest(null, offline.copy(linkConnected = true, recovery = offer))
            runtime.dismissRecovery()
            runtime.requestPeriodicCheck()
            assertNull(runtime.state.value.recovery)
        } finally {
            runtime.attachStoreForTest(null, previous)
        }
    }

    @Test fun onlyCompletedReplyInIsolatedChatIsSpoken() {
        val reader = RecoveryReply("side", setOf("question"))
        fun event(payload: String) = """{"type":"event","event":"message.assistant","payload":{$payload}}""".plus("\n").toByteArray()
        assertNull(reader.feed(event(""""id":"foreign","session_id":"other"""")))
        assertNull(reader.feed(event(""""id":"wrong","reply_to_message_id":"other"""")))
        assertNull(reader.feed(event(""""id":"partial","display_text_ready":false""")))
        assertNull(reader.feed(event(""""id":"question","role":"user"""")))
        val bytes = event(""""session_id":"side","id":"answer","text":"復旧","parent_message_id":"question"""")
        for (b in bytes.dropLast(1)) assertNull(reader.feed(byteArrayOf(b)))
        assertEquals("answer", reader.feed(byteArrayOf(bytes.last())))
    }
}
