package it.lumetv.app.data

import android.content.Context
import it.lumetv.app.home.HomeChannels
import java.io.File

/** These limits apply to this installation, not to the playlist or the active viewer. */
internal enum class VideoStorageProfile(val label: String, val limitMiB: Int) {
    AUTO("Automatico", 0), SAVER("Risparmio", 16), BALANCED("Bilanciato", 32), QUALITY("Qualità", 64);

    val bytes get() = limitMiB * 1024L * 1024L

    companion object {
        private fun preferences(context: Context) =
            context.applicationContext.getSharedPreferences("video-storage", Context.MODE_PRIVATE)

        fun selected(context: Context): VideoStorageProfile {
            val label = preferences(context).getString("mode", null)
            return entries.firstOrNull { it.name == label } ?: AUTO
        }

        fun set(context: Context, value: VideoStorageProfile) {
            check(preferences(context).edit().putString("mode", value.name).commit())
        }

        fun automatic(tv: Boolean, free: Long, total: Long): VideoStorageProfile {
            val gib = 1024L * 1024 * 1024
            return if (tv && (free < gib || total in 1..8 * gib)) SAVER else BALANCED
        }

        /** Call outside the UI thread, once per operation, never per imported row. */
        fun effective(context: Context): VideoStorageProfile {
            val mode = selected(context)
            if (mode != AUTO) return mode
            val files = context.filesDir
            return automatic(HomeChannels.television(context), files.usableSpace, files.totalSpace)
        }
    }
}

internal data class VideoStorageUsage(
    val lists: List<Pair<String, Long>>,
    val artwork: Long,
    val metadata: Long,
    val guides: Long,
    val temporary: Long,
    val other: Long,
    val available: Long
) {
    val total get() = lists.sumOf { it.second } + artwork + metadata + guides + temporary + other

    companion object {
        /** File sizes only. No SQL, stream URLs, playback history or playlist payloads are read. */
        fun measure(context: Context, sources: List<PersonalPlaylistSource>): VideoStorageUsage {
            val root = context.filesDir
            val cache = context.cacheDir
            val profiles = VideoProfiles.get(context)
            val locks = LiveLocks(context)
            fun File.bytes(): Long = if (isDirectory) walkTopDown().maxDepth(4)
                .filter { it.isFile }.sumOf { it.length() } else length()
            val catalog = File(root, "personal-playlists")
            val listFiles = catalog.listFiles().orEmpty()
            val drafts = listFiles.filter { it.name.startsWith(".draft-") }.sumOf { it.length() }
            val listSizes = listFiles.filter {
                it.extension == "sqlite" && PersonalPlaylistStore.validId(it.nameWithoutExtension)
            }.associate { it.nameWithoutExtension to it.length() }
            val byId = sources.associateBy { it.id }
            val lists = (byId.keys + listSizes.keys).mapIndexed { index, id ->
                val label = byId[id]?.name?.takeUnless {
                    profiles.active.value.kids || locks.hasLocks(id) || it.contains("://") || it.isBlank()
                } ?: "Lista ${index + 1}"
                val local = File(cache, "live-sorting")
                val indexes = File(local, "$id.sqlite").length() + File(local, "$id-labels.sqlite").length() +
                    File(cache, "live-catalog/$id.sqlite").length()
                label to ((listSizes[id] ?: 0L) + indexes)
            }
            val artwork = File(root, "video-artwork").bytes()
            val metadata = context.getDatabasePath("video-metadata.sqlite").length() +
                listOf("", "-wal", "-shm").sumOf { File(context.noBackupFilesDir, OnlineIndexStore.FILE_NAME + it).length() }
            val guides = File(root, "personal-guides").bytes() + File(root, "guide.json").length() +
                PublicGuideFeed.entries.sumOf { File(root, it.filename).length() }
            val temporary = drafts + cache.listFiles().orEmpty().filter {
                it.name !in setOf("live-sorting", "live-catalog")
            }.sumOf { it.bytes() }
            val other = File(root, "channel-artwork").bytes() + root.listFiles().orEmpty().filter {
                it.name.startsWith("personal-watch") && it.extension == "sqlite"
            }.sumOf { it.length() }
            return VideoStorageUsage(lists, artwork, metadata, guides, temporary, other, root.usableSpace)
        }
    }
}
