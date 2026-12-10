package dev.silksong.launcher

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

class GogInstallerTest {
    @get:Rule val temp = TemporaryFolder()

    private val game = mapOf(
        "Hollow Knight Silksong" to "elf",
        "UnityPlayer.so" to "player",
        "Hollow Knight Silksong_Data/globalgamemanagers" to "ggm",
        "Hollow Knight Silksong_Data/Managed/Assembly-CSharp.dll" to "code",
        "Hollow Knight Silksong_Data/StreamingAssets/aa/catalog.bin" to "catalog",
    )

    /**
     * A .sh the way a script with a ZIP appended to it looks: a stub, then the
     * archive, whose offsets count from the archive rather than the file.
     */
    private fun installer(productId: String = GogInstaller.PRODUCT_ID, name: String = "Hollow Knight: Silksong"): File {
        val file = temp.newFile("game.sh")
        FileOutputStream(file).use { out ->
            out.write("#!/bin/sh\n# makeself stub\n".toByteArray() + ByteArray(4096) { 'x'.code.toByte() })
            ZipArchiveOutputStream(out).use { zip ->
                fun put(path: String, text: String) {
                    zip.putArchiveEntry(ZipArchiveEntry(path))
                    zip.write(text.toByteArray())
                    zip.closeArchiveEntry()
                }
                put("scripts/mojosetup_init.lua", "lua")
                put("data/noarch/gameinfo", "$name\n1.0.30000\n89670\nen-US\n$productId\n")
                put("data/noarch/start.sh", "#!/bin/sh")
                for ((path, text) in game) put(GogInstaller.GAME_PREFIX + path, text)
            }
        }
        return file
    }

    private fun <T> open(file: File, block: (GogInstaller.Installer) -> T): T =
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { GogInstaller.Installer.open(it).use(block) }

    @Test fun unpacksOnlyTheGameFromBehindTheScript() {
        val sh = installer()
        val dest = temp.newFolder("depot")
        open(sh) { installer ->
            assertNull(installer.problem())
            assertEquals("1.0.30000", installer.info?.version)
            installer.unpackInto(dest)
        }
        for ((path, text) in game) assertEquals(path, text, File(dest, path).readText())
        assertFalse(File(dest, "scripts").exists())
        assertFalse(File(dest, "start.sh").exists())
        assertTrue(dest.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test fun anInterruptedUnpackRedoesOnlyWhatIsMissingOrShort() {
        val sh = installer()
        val dest = temp.newFolder("depot")
        // Unpacked before the interruption, and one cut off part of the way.
        val done = File(dest, "UnityPlayer.so").apply { writeText("player") }
        done.setLastModified(1_000_000L)
        File(dest, "Hollow Knight Silksong_Data/StreamingAssets/aa").mkdirs()
        File(dest, "Hollow Knight Silksong_Data/StreamingAssets/aa/catalog.bin").writeText("cat")

        open(sh) { installer ->
            assertEquals(game.values.sumOf { it.length } - "player".length.toLong(), installer.bytesToUnpack(dest))
            installer.unpackInto(dest)
            assertEquals(0L, installer.bytesToUnpack(dest))
        }
        for ((path, text) in game) assertEquals(path, text, File(dest, path).readText())
        assertEquals(1_000_000L, done.lastModified())
    }

    @Test fun anotherGamesInstallerIsRefused() {
        val sh = installer(productId = "1207664663", name = "Hollow Knight")
        open(sh) { installer ->
            assertEquals("that is the GOG installer for Hollow Knight, not for Silksong", installer.problem())
        }
    }
}
