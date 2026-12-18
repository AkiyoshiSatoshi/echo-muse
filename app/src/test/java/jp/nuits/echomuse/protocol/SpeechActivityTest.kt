package jp.nuits.echomuse.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechActivityTest {
    @Test fun quietSpeechCountsAfter80msInBothCallModes() {
        for (ms in listOf(20L, 40L)) {
            val activity = SpeechActivity(ms)
            repeat(50) { assertFalse(activity.update(60)) }
            repeat((80 / ms).toInt() - 1) { assertFalse(activity.update(154)) }
            assertTrue(activity.update(120))
        }
    }

    @Test fun isolatedPeaksAndPlaybackDoNotBridgeSpeech() {
        val activity = SpeechActivity(40)
        assertFalse(activity.update(600))
        assertFalse(activity.update(48))
        assertFalse(activity.update(200))
        activity.reset()
        assertFalse(activity.update(220))
        assertTrue(activity.update(210))
    }
}
