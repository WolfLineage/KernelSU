package com.vorthas.yusu.data.susfs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SusfsRepositoryTest {
    @Test
    fun legacyEngineMarkerMatchesOnlySingleDigitReleases() {
        assertTrue(SusfsRepository.isLegacyEngineMarker("native-1"))
        assertTrue(SusfsRepository.isLegacyEngineMarker("34307:native-9:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker("35000:native-10:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker("35000:native-11:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker(""))
    }
}
