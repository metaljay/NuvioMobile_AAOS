package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackLifecyclePolicyTest {
    @Test
    fun pausesWhenActivityLeavesUnlessPlaybackIsInPictureInPicture() {
        assertTrue(shouldPausePlaybackWhenActivityStops(isInPictureInPicture = false, isFinishing = false))
        assertFalse(shouldPausePlaybackWhenActivityStops(isInPictureInPicture = true, isFinishing = false))
        assertTrue(shouldPausePlaybackWhenActivityStops(isInPictureInPicture = true, isFinishing = true))
    }

    // AAOS C8: no picture-in-picture on the car, so leaving the app always pauses the video.
    @Test
    fun neverUsesPictureInPictureOnTheCar() {
        assertTrue(isPictureInPictureAllowedOnDevice(hasPictureInPictureFeature = true, isAutomotive = false))
        assertFalse(isPictureInPictureAllowedOnDevice(hasPictureInPictureFeature = true, isAutomotive = true))
        assertFalse(isPictureInPictureAllowedOnDevice(hasPictureInPictureFeature = false, isAutomotive = false))
    }

    // AAOS C8/C9: the car's play button never starts video sound while Nuvio is off screen.
    @Test
    fun carPlayButtonOffScreenShowsThePromptInsteadOfPlaying() {
        assertEquals(CarPlayDecision.OPEN_APP_PROMPT, decideCarPlay(isAutomotive = true, appOnScreen = false))
        assertEquals(CarPlayDecision.PLAY, decideCarPlay(isAutomotive = true, appOnScreen = true))
    }

    @Test
    fun playButtonIsUnchangedOffTheCar() {
        assertEquals(CarPlayDecision.PLAY, decideCarPlay(isAutomotive = false, appOnScreen = false))
        assertEquals(CarPlayDecision.PLAY, decideCarPlay(isAutomotive = false, appOnScreen = true))
    }

    @Test
    fun cardSubtitleFallsBackToTheAppName() {
        assertEquals("S1 E2", cardSubtitle("  S1 E2 ", "Nuvio"))
        assertEquals("Nuvio", cardSubtitle(null, "Nuvio"))
        assertEquals("Nuvio", cardSubtitle("   ", "Nuvio"))
    }
}
