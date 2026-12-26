package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.io.File

/** A query owns its connection. Its temporary tables cannot cross profile or source changes. */
internal fun SQLiteDatabase.prepareVideoSelection(
    filter: VideoFilter, watch: File, favorites: Set<String>, savedSeries: Set<String>,
    signal: CancellationSignal, schemas: List<String> = listOf("main")
) {
    val q = filter.q
    if (q.usesHistory) execSQL("ATTACH DATABASE ? AS history", arrayOf(watch.path))
    if (q.usesFavorites) prepareVideoFavorites(favorites, savedSeries, true, signal)
    for (source in filter.sources) {
        source.allowedGroups?.let { preparePermittedGroups(source.id, it, signal) }
    }
    if (q.ordersSaves) {
        execSQL("CREATE TEMP TABLE save_order(key TEXT PRIMARY KEY,score INTEGER NOT NULL) WITHOUT ROWID")
        compileStatement("INSERT INTO save_order VALUES(?,?)").use { insert ->
            for ((key,score) in filter.sources.first().saveRanks) {
                signal.throwIfCanceled()
                insert.bindString(1,key)
                insert.bindLong(2,score)
                insert.executeInsert()
            }
        }
    }
    if (filter.checkHidden) {
        execSQL("CREATE TEMP TABLE hidden_titles(source TEXT,key TEXT,PRIMARY KEY(source,key)) WITHOUT ROWID")
        compileStatement("INSERT INTO hidden_titles VALUES(?,?)").use { insert ->
            for (source in filter.sources) for (key in source.hidden) {
                signal.throwIfCanceled()
                insert.bindString(1, source.id)
                insert.bindString(2, key)
                insert.executeInsert()
            }
        }
    }
    if (q.shelf == VideoShelf.NEXT) {
        execSQL("CREATE TEMP TABLE next_video(source TEXT,id TEXT,updated INTEGER,PRIMARY KEY(source,id)) WITHOUT ROWID")
        filter.sources.forEachIndexed { index, source ->
            prepareNextEpisodes(schemas[index], source, signal)
        }
    }
    if (!filter.online) return
    execSQL("""CREATE TEMP TABLE catalog_facts(source TEXT,local_key TEXT,year INTEGER,duration INTEGER,
        rating REAL,popularity REAL,people TEXT,person_ids TEXT,collection_id INTEGER,tmdb_id INTEGER,
        genres TEXT,search_key TEXT,PRIMARY KEY(source,local_key)) WITHOUT ROWID""")
    compileStatement("INSERT INTO catalog_facts VALUES(?,?,?,?,?,?,?,?,?,?,?,?)").use { insert ->
        for (source in filter.sources) for (value in source.facts.values) {
            signal.throwIfCanceled()
            insert.clearBindings()
            insert.bindString(1, source.id)
            insert.bindString(2, value.key)
            value.year?.let { insert.bindLong(3, it.toLong()) }
            insert.bindLong(4, value.duration)
            value.rating?.let { insert.bindDouble(5, it) }
            value.popularity?.let { insert.bindDouble(6, it) }
            val people = VideoSearch.fold(value.people.joinToString(" "))
            insert.bindString(7, people)
            insert.bindString(8, value.peopleIds.joinToString("|", "|", "|"))
            value.collectionId?.let { insert.bindLong(9, it.toLong()) }
            value.tmdbId?.let { insert.bindLong(10, it.toLong()) }
            val genres = value.genres.joinToString("|","|","|") { VideoSearch.fold(it) }
            insert.bindString(11, genres)
            insert.bindString(12, " $people " + genres.replace('|', ' '))
            insert.executeInsert()
        }
    }
}

internal fun SQLiteDatabase.preparePermittedGroups(source: String, groups: Set<String>, signal: CancellationSignal) {
    execSQL("CREATE TEMP TABLE IF NOT EXISTS permitted(source TEXT,name TEXT,PRIMARY KEY(source,name)) WITHOUT ROWID")
    compileStatement("INSERT INTO permitted VALUES(?,?)").use { insert ->
        insert.bindString(1, source)
        for (name in groups) {
            signal.throwIfCanceled()
            insert.bindString(2, name)
            insert.executeInsert()
        }
    }
}

internal fun permittedPositions(schema: String, source: String, alias: String) =
    "$alias.position IN (SELECT position FROM $schema.record_groups WHERE group_name IN (SELECT name FROM permitted WHERE source='$source'))"
