package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.PlaylistContentKind
import org.json.JSONObject

/**
 * A feed configured on a playlist applies to all of its live entries. Without it only
 * explicit entry URLs can supply listings. New imports record those rowids as they parse.
 * Older stores are scanned once on a worker, without taking the catalogue mutex.
 */
internal class LiveGuideIndex(private val store: PersonalPlaylistStore, private val stored: PlaylistStored) {
    private val file = store.file(stored.source.id)
    private val descriptor = stored.descriptor
    private val defaults = descriptor.documents.mapValues { (doc, attributes) -> guideUrls(attributes, descriptor.bases[doc]) }
    private val settings = stored.settings.guide
    private val entryOnly = settings.urls.isEmpty() && defaults.values.all { it.isEmpty() }
    private val live = when (stored.settings.contentOverride) {
        PlaylistContentKind.LIVE -> "active=1"
        null -> "active=1 AND content='LIVE'"
        else -> "0"
    }
    private fun read() = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    private fun indexed(db: SQLiteDatabase) = db.rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='entry_guides'", null
    ).use { it.moveToFirst() }

    fun prepare(check: () -> Unit) {
        if (!entryOnly || live == "0" || read().use(::indexed)) return
        // Do the expensive part before starting a short schema transaction. Limit the
        // migration to 8 bytes per active row even for legacy lists with per-channel URLs.
        val rows = LongArray(stored.source.count)
        var size = 0
        read().use { db ->
            db.rawQuery("""SELECT rowid,payload FROM records WHERE active=1
                AND (typeof(payload)='blob' OR payload LIKE '%"url-tvg"%' OR payload LIKE '%"x-tvg-url"%')""", null).use { c ->
                while (c.moveToNext()) {
                    check()
                    if (c.getType(1) == android.database.Cursor.FIELD_TYPE_BLOB) {
                        val json = PlaylistPayload.read(c, 1)
                        if (!json.contains("\"url-tvg\"") && !json.contains("\"x-tvg-url\"")) continue
                    }
                    rows[size++] = c.getLong(0)
                }
            }
        }
        check()
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.setMaximumSize(PersonalPlaylistStore.MAX_DATABASE)
            db.beginTransaction()
            try {
                if (!indexed(db)) {
                    db.execSQL("CREATE TABLE entry_guides(rid INTEGER PRIMARY KEY)")
                    db.compileStatement("INSERT INTO entry_guides VALUES(?)").use { insert ->
                        for (i in 0 until size) { check(); insert.bindLong(1,rows[i]); insert.executeInsert() }
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    private val sourceSql get() = if (entryOnly)
        "entry_guides CROSS JOIN records r ON r.rowid=entry_guides.rid" else "records r"
    private val key get() = if (entryOnly) "entry_guides.rid" else "r.rowid"

    fun urls(check: () -> Unit): List<String> {
        if (live=="0") return emptyList()
        val configured = settings.urls
        if (configured.isNotEmpty() || defaults.size == 1 && !entryOnly) {
            read().use { db ->
                if (!db.rawQuery("SELECT 1 FROM records WHERE $live LIMIT 1",null).use { it.moveToFirst() }) return emptyList()
                if (configured.isNotEmpty()) return configured.distinct()
                if (indexed(db) && !db.rawQuery("SELECT 1 FROM entry_guides LIMIT 1",null).use { it.moveToFirst() })
                    return defaults.values.first().distinct().take(16)
            }
        }
        val feeds = linkedSetOf<String>()
        visit(check) { candidate ->
            feeds.addAll(candidate.feeds)
            feeds.size < 16
        }
        return feeds.take(16)
    }

    /** Keyset batches keep the database cursor and heap bounded, including feed discovery. */
    fun visit(check: () -> Unit, consume: (GuideCandidate) -> Boolean) {
        if (live=="0") return
        read().use { db ->
            var last = 0L
            while (true) {
                check()
                var size = 0
                db.rawQuery("SELECT $key,r.id,r.payload FROM $sourceSql WHERE $key>? AND $live ORDER BY $key LIMIT 256",
                    arrayOf(last.toString())).use { c ->
                    while (c.moveToNext()) {
                        last=c.getLong(0); size++
                        val channel = c.getString(1)
                        val e=store.decodeEntry(JSONObject(PlaylistPayload.read(c,2)),descriptor)
                        val metadata=e.metadata
                        val feeds=when {
                            settings.urls.isNotEmpty() -> settings.urls
                            "url-tvg" in metadata.attributes || "x-tvg-url" in metadata.attributes -> guideUrls(metadata.attributes,metadata.baseUrl)
                            else -> defaults[metadata.document].orEmpty()
                        }
                        if (feeds.isEmpty()) continue
                        val shift = ((settings.shiftHours ?: metadata.epgShiftHours ?: 0.0)*3_600_000L).toLong()
                        if (!consume(GuideCandidate(channel,PersonalGuideKeys.channel(stored.source.id,channel),
                                e.tvgId,metadata.tvgName,e.name,metadata.document,shift,feeds))) return
                    }
                }
                if (size < 256) return
            }
        }
    }
}
