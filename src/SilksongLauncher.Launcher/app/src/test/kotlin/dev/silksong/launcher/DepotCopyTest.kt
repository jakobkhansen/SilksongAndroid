package dev.silksong.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DepotCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var source: File
    private lateinit var dest: File

    private val files = mapOf(
        "globalgamemanagers" to "ggm",
        "Managed/Assembly-CSharp.dll" to "code",
        "StreamingAssets/aa/StandaloneLinux64/scenes/a.bundle" to "bundle a",
        "StreamingAssets/aa/catalog.bin" to "catalog",
    )

    @Before fun setUp() {
        source = temp.newFolder("picked", "Hollow Knight Silksong_Data")
        dest = File(temp.root, "app/depot/Hollow Knight Silksong_Data")
        for ((path, text) in files) File(source, path).apply { parentFile!!.mkdirs(); writeText(text) }
    }

    /** The real copy, with the order of the files it was asked for recorded. */
    private fun recording(into: MutableList<String>, failAt: Int = Int.MAX_VALUE): (File, File) -> Unit {
        var n = 0
        return { from, to ->
            if (++n == failAt) throw IOException("interrupted")
            into += from.name
            DepotCopy.copyFile(from, to)
        }
    }

    private fun assertCopied() {
        for ((path, text) in files) {
            assertEquals(path, text, File(dest, path).readText())
            assertEquals(path, text, File(source, path).readText())
        }
        assertTrue(dest.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test fun copiesEverythingGlobalgamemanagersLastAndLeavesTheSourceAlone() {
        val order = mutableListOf<String>()
        DepotCopy.copyTree(source, dest, copy = recording(order))
        assertCopied()
        assertEquals(files.size, order.size)
        assertEquals("globalgamemanagers", order.last())
    }

    @Test fun anInterruptedCopyResumesWithoutCopyingFinishedFilesAgain() {
        val first = mutableListOf<String>()
        assertThrows(IOException::class.java) {
            DepotCopy.copyTree(source, dest, copy = recording(first, failAt = 3))
        }
        assertEquals(2, first.size)
        assertFalse(File(dest, "globalgamemanagers").exists())
        // A copy that was cut off part of the way through a file.
        File(dest, "StreamingAssets/aa/catalog.bin").apply { parentFile!!.mkdirs(); writeText("cat") }

        val second = mutableListOf<String>()
        DepotCopy.copyTree(source, dest, copy = recording(second))

        assertCopied()
        // Only the truncated file is copied a second time.
        assertTrue((second - "catalog.bin").none { it in first })
        assertTrue("catalog.bin" in second)
    }

    @Test fun aCopyWhoseLastFileArrivedIsFinished() {
        DepotCopy.copyTree(source, dest)
        val again = mutableListOf<String>()
        DepotCopy.copyTree(source, dest, copy = recording(again))
        assertTrue(again.isEmpty())
        assertCopied()
    }

    @Test fun aSourceThatLostTheGameMidCopyIsAnError() {
        File(source, "globalgamemanagers").delete()
        assertThrows(IOException::class.java) { DepotCopy.copyTree(source, dest) }
    }
}
