package inc.`fun`.joyride.skydive

import org.junit.Assert.assertEquals
import org.junit.Test

class FastCommandTextTest {
    @Test fun stripsWakeWordPolitenessAndVoicePunctuation() {
        assertEquals(
            "open Chrome",
            normalizeVoiceCommand("Hey Nano, could you please open Chrome for me?")
        )
        assertEquals("type now", normalizeVoiceCommand("type now"))
    }

    @Test fun splitsOrderedCommandsWithoutSplittingTypedPhrases() {
        assertEquals(
            listOf("open Chrome", "scroll down"),
            splitVoiceCommandSequence("Nano, open Chrome and then scroll down please.")
        )
        assertEquals(
            listOf("type peanut butter and jelly"),
            splitVoiceCommandSequence("type peanut butter and jelly")
        )
    }
}
