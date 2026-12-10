package dev.silksong.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GogFetcherTest {

    private fun installer(os: String, language: String) =
        GogApi.Installer("installer_${os}_$language", os, language, "1.0.30000", 1L, listOf(GogApi.InstallerFile("f", 1L, "https://api.gog.com/x")))

    @Test fun picksTheEnglishLinuxInstaller() {
        val picked = GogFetcher.pick(
            listOf(installer("windows", "en"), installer("linux", "de"), installer("linux", "en"), installer("mac", "en")),
        )
        assertEquals("installer_linux_en", picked?.id)
    }

    @Test fun fallsBackToAnyLinuxInstallerAndNeverAnotherPlatform() {
        assertEquals("installer_linux_de", GogFetcher.pick(listOf(installer("windows", "en"), installer("linux", "de")))?.id)
        assertNull(GogFetcher.pick(listOf(installer("windows", "en"), installer("mac", "en"))))
    }

    @Test fun namesTheFileFromContentDispositionElseTheUrl() {
        assertEquals(
            "hollow_knight_silksong_1_0_30000_89670.sh",
            GogFetcher.fileName("attachment; filename=\"hollow_knight_silksong_1_0_30000_89670.sh\"", "/secure/x"),
        )
        assertEquals("game_1.sh", GogFetcher.fileName(null, "/content/abc/game%5F1.sh"))
        assertNull(GogFetcher.fileName(null, "/content/abc/download"))
    }

    @Test fun readsTheFileSizeFromContentRangeNotTheApi() {
        // The API rounds the installer to 2,512,388,096; the server says what it is.
        assertEquals(2513044953L, GogFetcher.contentRangeTotal("bytes 1048576-2513044952/2513044953"))
        assertEquals(2513044953L, GogFetcher.contentRangeTotal("bytes */2513044953"))
        assertNull(GogFetcher.contentRangeTotal("bytes 0-99/*"))
        assertNull(GogFetcher.contentRangeTotal(null))
    }

    @Test fun readsGogsChecksumFile() {
        val xml = """<file name="hollow_knight_silksong_1_0_30000_89670.sh" available="1" notavailablemsg="" """ +
            """md5="0123456789abcdef0123456789abcdef" chunks="2" timestamp="2026-01-01 00:00:00" total_size="2513044953">""" +
            """<chunk id="0" from="0" to="10485759" method="md5">aa</chunk></file>"""
        val checksum = GogFetcher.parseChecksum(xml)
        assertEquals("0123456789abcdef0123456789abcdef", checksum?.md5)
        assertEquals(2513044953L, checksum?.totalSize)
        assertNull(GogFetcher.parseChecksum("<html>not found</html>"))
    }
}
