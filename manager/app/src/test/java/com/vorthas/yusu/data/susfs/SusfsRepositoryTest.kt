package com.vorthas.yusu.data.susfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SusfsRepositoryTest {
    @Test
    fun legacyEngineMarkerMatchesOnlySingleDigitReleases() {
        assertTrue(SusfsRepository.isLegacyEngineMarker("native-1"))
        assertTrue(SusfsRepository.isLegacyEngineMarker("34307:native-9:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker("35000:native-10:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker("35000:native-11:android15-6.6"))
        assertFalse(SusfsRepository.isLegacyEngineMarker(""))
    }

    @Test
    fun mergeActiveLinesPreservesCommentsAndClearsEmptyFiles() {
        assertEquals("", SusfsRepository.mergeActiveLines("", ""))
        assertEquals("", SusfsRepository.mergeActiveLines("\n  \n", "  "))
        assertEquals(
            "# header\n\n/system/etc/hosts\n",
            SusfsRepository.mergeActiveLines("# header\n\n/old\n", "/system/etc/hosts"),
        )
        assertEquals(
            "# header\n",
            SusfsRepository.mergeActiveLines("# header\n/old\n", ""),
        )
    }

    @Test
    fun susfsCliIsDirectlyExecutableOnAndroid() {
        val cli = File("src/main/assets/susfs/core/susfs.sh")
        val bytes = cli.readBytes()
        assertTrue(
            "CLI must use Android's shell path in its shebang",
            bytes.copyOf(17).contentEquals("#!/system/bin/sh\n".toByteArray()),
        )
        assertFalse("CLI must not contain CR bytes", bytes.contains('\r'.code.toByte()))
    }
}
