package dev.silksong.launcher

import java.io.File
import java.io.IOException

enum class TextureMode(val label: String, val argument: String, val description: String) {
    QUALITY("ASTC quality", "quality", "Use 4×4 blocks for all converted textures."),
    OPTIMIZED("ASTC optimized", "optimized", "Save space with 6×6 blocks for known scenery and 4×4 elsewhere."),
    DDS("DDS (no optimization)", "dds", "Keep the original textures for a faster port.");

    // Retargeting replaces the app's copy in place. Record the choice beside
    // the content before the first replacement, so interrupted builds and
    // resets that keep the depot cannot mix modes or double-compress it.
    fun begin(data: File) {
        val previous = recorded(data)
        if (previous != null && previous != this)
            throw IOException("These game files already use ${previous.label}. Supply fresh files to change textures.")
        if (this != DDS && previous == null)
            BuildInstallation.writeAtomic(marker(data), argument)
    }

    companion object {
        private fun marker(data: File) = File(data, ".silksong-textures")

        fun recorded(data: File): TextureMode? {
            val file = marker(data)
            if (!file.isFile) return null
            val value = file.readText().trim()
            return entries.firstOrNull { it.argument == value }
                ?: throw IOException("Unknown texture mode in $file. Supply fresh game files.")
        }
    }
}
