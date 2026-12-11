package app.cadence.playback

import androidx.media3.common.Player
import app.cadence.state.settings.UserSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackModePersistenceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test fun repeatModeSanitizesUnknownValuesToOff() {
        assertEquals(Player.REPEAT_MODE_OFF, sanitizeRepeatMode(Player.REPEAT_MODE_OFF))
        assertEquals(Player.REPEAT_MODE_ONE, sanitizeRepeatMode(Player.REPEAT_MODE_ONE))
        assertEquals(Player.REPEAT_MODE_ALL, sanitizeRepeatMode(Player.REPEAT_MODE_ALL))
        assertEquals(Player.REPEAT_MODE_OFF, sanitizeRepeatMode(-1))
        assertEquals(Player.REPEAT_MODE_OFF, sanitizeRepeatMode(99))
    }

    @Test fun startQueuePreservesShuffleUnlessExplicitlyOverriddenOrStation() {
        // Explicit shuffle button turns shuffle on.
        assertTrue(
            resolveShuffleForQueue(
                explicitShuffle = true,
                currentShuffle = false,
                savedShuffle = false,
                isStation = false,
                wasStation = false,
            ),
        )
        // Tapping a track keeps shuffle on when it was already enabled.
        assertTrue(
            resolveShuffleForQueue(
                explicitShuffle = null,
                currentShuffle = true,
                savedShuffle = true,
                isStation = false,
                wasStation = false,
            ),
        )
        // Starting a station disables shuffle for the station itself.
        assertFalse(
            resolveShuffleForQueue(
                explicitShuffle = null,
                currentShuffle = true,
                savedShuffle = true,
                isStation = true,
                wasStation = false,
            ),
        )
        // Leaving a station back to a normal queue restores the user's saved shuffle preference.
        assertTrue(
            resolveShuffleForQueue(
                explicitShuffle = null,
                currentShuffle = false,
                savedShuffle = true,
                isStation = false,
                wasStation = true,
            ),
        )
    }

    @Test fun settingsJsonLoadsOlderFilesAndRoundTripsPlaybackModes() {
        val legacy = json.decodeFromString<UserSettings>("""{"autoplay":true}""")
        assertFalse(legacy.shuffleMode)
        assertEquals(Player.REPEAT_MODE_OFF, legacy.repeatMode)

        val saved = UserSettings(shuffleMode = true, repeatMode = Player.REPEAT_MODE_ALL)
        val decoded = json.decodeFromString<UserSettings>(json.encodeToString(UserSettings.serializer(), saved))
        assertTrue(decoded.shuffleMode)
        assertEquals(Player.REPEAT_MODE_ALL, decoded.repeatMode)
    }

    @Test fun carFriendlyPerformanceDefaultsAreEnabled() {
        val defaults = UserSettings()
        assertTrue(defaults.reduceMotion)
        assertFalse(defaults.motionCovers)
        assertFalse(defaults.lyricsBlur)
        assertFalse(defaults.karaoke)
        assertEquals(10, defaults.streamPreloadNextSec)
        assertEquals(0, defaults.streamPreloadPreviousSec)
        assertEquals(0, defaults.streamAheadMb)
        assertEquals(0, defaults.streamBehindMb)
    }
}
