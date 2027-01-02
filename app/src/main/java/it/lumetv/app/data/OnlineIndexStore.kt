// SPDX-License-Identifier: GPL-3.0-or-later
package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import it.lumetv.core.VodLookupQuery
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleMatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File

private val artworkDomains = listOf("image.tmdb.org", "pluto.tv", "plutotv.net", "rakuten.tv", "wuaki.tv",
    "la7.it", "la7play.it", "raiplay.it", "rai.it", "mediaset.it", "mediaset.net", "theplatform.eu")

internal fun allowedOnlineArtwork(url: HttpUrl) = url.isHttps && url.port == 443 &&
    url.username.isEmpty() && url.password.isEmpty() &&
    (url.host == "cdn-images.watch4.com" || url.host in NexoVod.ARTWORK_HOSTS ||
        artworkDomains.any { url.host == it || url.host.endsWith(".$it") })

internal data class OnlineIndexStamp(val updated: Long, val count: Int)

/**
 * Disposable index of public catalogue fields. The caller supplies the currently accessible
 * services on every read. A service's library and editorial collections refresh independently.
 */
internal class OnlineIndexStore(context: Context, private val now: () -> Long = System::currentTimeMillis) :
    SQLiteOpenHelper(context.applicationContext, File(context.noBackupFilesDir, FILE_NAME).path, null, 1) {

    companion object {
        const val FILE_NAME = "online-catalog.sqlite"
        private const val PAGE_SIZE = 24
        private const val MAX_ROWS = 512 * PAGE_SIZE
        private const val SEPARATOR = "\u001f"
        private val spaces = Regex("\\s+")
        private val privateText = Regex("""(?i)(://|[?&][\w.-]+=|\bbearer\s+|\b(?:token|secret|password|authorization|api[_-]?key)\s*[:=])""")
        private val mediaPath = Regex("""(?i)\.(?:m3u8?|mpd|mp4|ts|webm|mkv|aac|mp3|vtt|srt)$""")

        private fun image(path: String): String {
            if (path.isBlank() || path.length > 2048) return ""
            if (path.startsWith('/') && TmdbClient.imageUrl(path) != null) return path
            val url = path.toHttpUrlOrNull() ?: return ""
            if (!allowedOnlineArtwork(url) || mediaPath.containsMatchIn(url.encodedPath)) return ""
            return url.newBuilder().query(null).fragment(null).build().toString()
        }

        // Preserve punctuation and accents when matching editions. Only search uses fuzzy folding.
        private fun identity(type: VodMediaType, title: String, year: Int?) = year?.takeIf { it in 1800..2100 }?.let {
            "${type.name}/$it/" + title.trim().lowercase().replace(spaces, " ")
        }

        private fun placeholders(count: Int) = List(count) { "?" }.joinToString(",")
    }

    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) { db.setMaximumSize(64L * 1024 * 1024) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE snapshots(
            source TEXT NOT NULL, shelf TEXT NOT NULL, updated INTEGER NOT NULL, count INTEGER NOT NULL,
            PRIMARY KEY(source,shelf)) WITHOUT ROWID""")
        db.execSQL("""CREATE TABLE titles(
            source TEXT NOT NULL, shelf TEXT NOT NULL, position INTEGER NOT NULL,
            native_id TEXT NOT NULL, kind TEXT NOT NULL, title TEXT NOT NULL, year INTEGER,
            description TEXT NOT NULL, poster TEXT NOT NULL, backdrop TEXT NOT NULL,
            search_key TEXT NOT NULL, genres TEXT NOT NULL, genre_keys TEXT NOT NULL,
            expires INTEGER NOT NULL, identity TEXT, fingerprint TEXT,
            PRIMARY KEY(source,shelf,position)) WITHOUT ROWID""")
        db.execSQL("CREATE INDEX editions ON titles(identity,source) WHERE shelf='' AND identity IS NOT NULL")
        db.execSQL("CREATE INDEX metadata ON titles(fingerprint,source) WHERE shelf='' AND fingerprint IS NOT NULL")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS snapshots")
        db.execSQL("DROP TABLE IF EXISTS titles")
        onCreate(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onUpgrade(db, oldVersion, newVersion)

    // Catalogue reads must be able to fall back to the provider when the cache is unavailable.
    private inline fun <T> cached(fallback: T, block: () -> T): T = try { block() } catch (_: SQLiteException) { fallback }

    fun stamp(source: OnlineSource, collection: VodCollection? = null): OnlineIndexStamp? = cached(null) {
        readableDatabase.rawQuery("SELECT updated,count FROM snapshots WHERE source=? AND shelf=?",
            arrayOf(source.name, collection?.name.orEmpty())).use { c ->
            if (c.moveToFirst()) OnlineIndexStamp(c.getLong(0), c.getInt(1)) else null
        }
    }

    private fun NativeTitle.fingerprint(): String? {
        val safe = OnlineMetadataLookup.safeTitle(title) ?: return null
        return VodLookupQuery(safe, type, year?.takeIf { it in 1888..2100 }).fingerprint
    }

    /** Only a fully enumerated snapshot can retire previously published editions. */
    fun publish(source: OnlineSource, collection: VodCollection?, rows: List<NativeTitle>, complete: Boolean,
                stillValid: () -> Boolean = { true }): Boolean =
        complete && write(source, collection, rows, replace = true, stillValid)

    /** A partial scan may reveal new editions. It cannot change existing rows or certify freshness. */
    fun supplement(source: OnlineSource, collection: VodCollection?, rows: List<NativeTitle>,
                   stillValid: () -> Boolean = { true }): Boolean =
        write(source, collection, rows, replace = false, stillValid)

    private fun write(source: OnlineSource, collection: VodCollection?, rows: List<NativeTitle>, replace: Boolean,
                      stillValid: () -> Boolean): Boolean {
        if (rows.size > MAX_ROWS || !stillValid()) return false
        val unique = linkedMapOf<Pair<VodMediaType, String>, NativeTitle>()
        for (row in rows) {
            if (!validVodId(row.id) || row.title.isBlank() || privateText.containsMatchIn(row.title)) continue
            val key = row.type to row.id
            val previous = unique[key]
            unique[key] = if (previous == null) row else previous.copy(genres = (previous.genres + row.genres).distinct())
        }
        if (unique.isEmpty() && (!replace || collection == null || rows.isNotEmpty())) return false

        val shelf = collection?.name.orEmpty()
        val scope = arrayOf(source.name, shelf)
        // Compute expensive metadata keys before taking SQLite's single writer lock.
        val fingerprints = if (collection == null) unique.values.mapIndexed { pos, it ->
            if (pos % 128 == 0 && !stillValid()) return false
            it.fingerprint()
        } else emptyList()
        return cached(false) {
            val db = writableDatabase
            db.beginTransactionNonExclusive()
            try {
                val old = if (replace) null else stamp(source, collection)
                val known = hashSetOf<Pair<VodMediaType, String>>()
                if (replace) {
                    db.delete("titles", "source=? AND shelf=?", scope)
                } else {
                    db.rawQuery("SELECT kind,native_id FROM titles WHERE source=? AND shelf=?", scope).use { c ->
                        while (c.moveToNext()) known.add(VodMediaType.valueOf(c.getString(0)) to c.getString(1))
                    }
                }
                var next = known.size
                db.compileStatement("INSERT INTO titles VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { insert ->
                    for ((pos, entry) in unique.entries.withIndex()) {
                        if (pos % 128 == 0 && !stillValid()) return false
                        if (next >= MAX_ROWS) break
                        if (entry.key in known) continue
                        val item = entry.value
                        val title = item.title.trim().take(300)
                        val genres = item.genres.asSequence().map { it.trim().take(100) }
                            .filter { it.isNotBlank() && it.none(Char::isISOControl) && !privateText.containsMatchIn(it) }
                            .distinctBy { it.lowercase() }.take(32).toList()
                        insert.clearBindings()
                        insert.bindString(1, source.name)
                        insert.bindString(2, shelf)
                        insert.bindLong(3, next.toLong())
                        insert.bindString(4, item.id)
                        insert.bindString(5, item.type.name)
                        insert.bindString(6, title)
                        item.year?.let { insert.bindLong(7, it.toLong()) }
                        insert.bindString(8, item.description.take(2000).takeUnless(privateText::containsMatchIn).orEmpty())
                        insert.bindString(9, image(item.poster))
                        insert.bindString(10, image(item.backdrop))
                        insert.bindString(11, VodTitleMatcher.fold(title))
                        insert.bindString(12, genres.joinToString(SEPARATOR))
                        insert.bindString(13, genres.joinToString(SEPARATOR, SEPARATOR, SEPARATOR) { it.lowercase() })
                        insert.bindLong(14, item.expiresAt ?: Long.MAX_VALUE)
                        if (collection == null) {
                            identity(item.type, title, item.year)?.let { insert.bindString(15, it) }
                            fingerprints[pos]?.let { insert.bindString(16, it) }
                        }
                        insert.executeInsert()
                        next++
                    }
                }
                if (!replace && next == known.size) return false
                db.execSQL("INSERT OR REPLACE INTO snapshots VALUES(?,?,?,?)",
                    arrayOf<Any>(source.name, shelf, if (replace) now() else old?.updated ?: 0L, next))
                if (!stillValid()) return false
                db.setTransactionSuccessful()
                true
            } finally { db.endTransaction() }
        }
    }

    fun page(source: OnlineSource, type: VodMediaType?, text: String, page: Int,
             collection: VodCollection? = null, genre: String? = null): NativePage? = cached(null) {
        require(page > 0)
        if (stamp(source, collection) == null) return null
        val args = mutableListOf(source.name, collection?.name.orEmpty(), now().toString())
        val query = buildString {
            append("SELECT native_id,kind,title,year,description,poster,backdrop,genres,expires FROM titles ")
            append("WHERE source=? AND shelf=? AND expires>?")
            if (type != null) {
                append(" AND kind=?")
                args.add(type.name)
            }
            if (!genre.isNullOrBlank()) {
                append(" AND instr(genre_keys,?)>0")
                args.add(SEPARATOR + genre.trim().lowercase() + SEPARATOR)
            }
            for (word in VodTitleMatcher.fold(text.take(200)).split(' ').distinct().filter(String::isNotEmpty)) {
                append(" AND instr(search_key,?)>0")
                args.add(word)
            }
            append(" ORDER BY position LIMIT ${PAGE_SIZE + 1} OFFSET ${(page - 1L) * PAGE_SIZE}")
        }
        readableDatabase.rawQuery(query, args.toTypedArray()).use { c ->
            val rows = buildList {
                while (size < PAGE_SIZE && c.moveToNext()) add(NativeTitle(
                    c.getString(0), VodMediaType.valueOf(c.getString(1)), c.getString(2),
                    if (c.isNull(3)) null else c.getInt(3), c.getString(4), c.getString(5), c.getString(6),
                    genres = c.getString(7).split(SEPARATOR).filter(String::isNotEmpty),
                    expiresAt = c.getLong(8).takeUnless { it == Long.MAX_VALUE }
                ))
            }
            NativePage(rows, more = c.count > PAGE_SIZE)
        }
    }

    fun genres(sources: Set<OnlineSource>): List<String> = cached(emptyList()) {
        if (sources.isEmpty()) return emptyList()
        val labels = linkedMapOf<String, String>()
        readableDatabase.rawQuery("""SELECT DISTINCT genres FROM titles WHERE shelf='' AND genres<>''
            AND expires>? AND source IN (${placeholders(sources.size)})""",
            (listOf(now().toString()) + sources.map { it.name }).toTypedArray()).use { c ->
            while (c.moveToNext()) for (label in c.getString(0).split(SEPARATOR)) {
                labels.getOrPut(label.lowercase()) { label }
            }
        }
        labels.values.sortedBy { VodTitleMatcher.fold(it) }
    }

    fun alternatives(sources: Set<OnlineSource>, type: VodMediaType, title: String, year: Int): Map<OnlineSource, String> {
        val key = identity(type, title, year) ?: return emptyMap()
        return matching(sources, listOf(key))[key].orEmpty()
    }

    fun alternatives(sources: Set<OnlineSource>, rows: List<NativeTitle>): Map<NativeTitle, Map<OnlineSource, String>> {
        val keys = rows.mapNotNull { item -> identity(item.type, item.title, item.year)?.let { item to it } }
        val matches = matching(sources, keys.map { it.second }.distinct())
        return keys.associate { (row, key) -> row to matches[key].orEmpty() }
    }

    private fun matching(sources: Set<OnlineSource>, keys: List<String>): Map<String, Map<OnlineSource, String>> = cached(emptyMap()) {
        if (sources.isEmpty() || keys.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, MutableMap<OnlineSource, String>>()
        val args = listOf(now().toString()) + sources.map { it.name }
        for (batch in keys.chunked(256)) {
            readableDatabase.rawQuery("""SELECT identity,source,min(native_id) FROM titles
                WHERE shelf='' AND expires>? AND source IN (${placeholders(sources.size)})
                AND identity IN (${placeholders(batch.size)}) GROUP BY identity,source HAVING count(*)=1""",
                (args + batch).toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    val offers = result.getOrPut(c.getString(0)) { linkedMapOf() }
                    offers[OnlineSource.valueOf(c.getString(1))] = c.getString(2)
                }
            }
        }
        result
    }

    /** Discovery reads only the editions with a known metadata match, without pulling plot text. */
    fun references(sources: Set<OnlineSource>, fingerprints: Set<String>? = null): List<OnlineTitle> = cached(emptyList()) {
        if (sources.isEmpty() || fingerprints?.isEmpty() == true) return emptyList()
        val args = listOf(now().toString()) + sources.map { it.name }
        buildList {
            for (batch in fingerprints?.chunked(512) ?: listOf(emptyList())) {
                val match = if (batch.isEmpty()) "" else " AND fingerprint IN (${placeholders(batch.size)})"
                readableDatabase.rawQuery("""SELECT source,native_id,kind,title,year,poster FROM titles
                    WHERE shelf='' AND expires>? AND source IN (${placeholders(sources.size)})$match
                    ORDER BY source,position""", (args + batch).toTypedArray()).use { c ->
                    while (c.moveToNext()) {
                        val source = OnlineSource.valueOf(c.getString(0))
                        add(OnlineTitle(0, VodMediaType.valueOf(c.getString(2)), c.getString(3),
                            if (c.isNull(4)) null else c.getInt(4), "", c.getString(5), "",
                            setOf(source), mapOf(source to c.getString(1))))
                    }
                }
            }
        }
    }

    fun clear(source: OnlineSource? = null) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val where = if (source == null) null else "source=?"
            val args = source?.let { arrayOf(it.name) }
            db.delete("titles", where, args)
            db.delete("snapshots", where, args)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun compact(): Boolean = cached(false) {
        val db = writableDatabase
        db.execSQL("VACUUM")
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() && it.getInt(0) == 0 }
    }
}
