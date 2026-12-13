package dev.silksong.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class TextureModeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun choicesAndDefault() {
        assertEquals(listOf("quality", "optimized", "dds"), TextureMode.entries.map { it.argument })
    }

    @Test fun untouchedDepotCanStillBeConverted() {
        val data = temp.newFolder()
        TextureMode.DDS.begin(data)
        assertNull(TextureMode.recorded(data))
        TextureMode.QUALITY.begin(data)
        assertEquals(TextureMode.QUALITY, TextureMode.recorded(data))
    }

    @Test fun partialConversionResumesOnlyInTheSameMode() {
        val data = temp.newFolder()
        TextureMode.OPTIMIZED.begin(data)
        TextureMode.OPTIMIZED.begin(data)
        assertThrows(IOException::class.java) { TextureMode.DDS.begin(data) }
        assertThrows(IOException::class.java) { TextureMode.QUALITY.begin(data) }
        assertEquals(TextureMode.OPTIMIZED, TextureMode.recorded(data))
        assertNull(TextureMode.recorded(temp.newFolder()))
    }
}
