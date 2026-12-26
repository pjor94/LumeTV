package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.VodMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal object VideoCatalogIndex {
    const val VERSION="6"
    fun recordAdded(db:SQLiteDatabase,prior:Boolean,now:Long) {
        db.execSQL("CREATE TABLE IF NOT EXISTS video_added(id TEXT PRIMARY KEY,added INTEGER NOT NULL) WITHOUT ROWID")
        db.execSQL("INSERT OR IGNORE INTO video_added SELECT id,? FROM records",arrayOf(now))
        if(prior) {
            val known=db.rawQuery("SELECT 1 FROM prior.sqlite_master WHERE name='video_added'",null).use {it.moveToFirst()}
            if(known)db.execSQL("UPDATE video_added SET added=COALESCE((SELECT added FROM prior.video_added p WHERE p.id=video_added.id),added)")
            else db.execSQL("UPDATE video_added SET added=0 WHERE id IN (SELECT id FROM prior.records)")
        }
    }
    private const val CHUNK = 2048

    fun ensure(store:PersonalPlaylistStore, stored:PlaylistStored, checkActive:()->Unit,
               progress:(String,Int,Int)->Unit):VideoIndexInfo =
        build(store,stored,store.file(stored.source.id),checkActive,progress)

    /**
     * Only the final transaction publishes video-index. The durable cursor and its rows
     * commit together, so an interrupted migration replays at most one chunk.
     * A replacement is built in its own draft while readers still use the old file.
     */
    fun build(store:PersonalPlaylistStore,stored:PlaylistStored,file:File,checkActive:()->Unit,
              progress:(String,Int,Int)->Unit,previous:File?=null,betweenChunks:()->Unit={},
              onStart:(SQLiteDatabase)->Unit={}):VideoIndexInfo =
        SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            val allScope=if(stored.settings.contentOverride==null)0 else 1
            fun metadata(key:String)=db.rawQuery("SELECT value FROM metadata WHERE key=?",arrayOf(key)).use {
                if(it.moveToFirst())it.getString(0) else null
            }
            if(metadata("video-index")==VERSION && metadata("video-all-scope")==allScope.toString())
                return@use VideoIndexInfo(allScope,metadata("video-versions")=="1")

            val filter=if(allScope==0)" AND r.content='VOD'" else ""
            val total=if(allScope==1)stored.source.count else
                db.rawQuery("SELECT COUNT(*) FROM records r WHERE r.active=1$filter",null).use {it.moveToFirst();it.getInt(0)}
            val state=metadata("video-progress")?.split('|')
            val resume=state?.size==5 && state[0]==VERSION && state[1]==allScope.toString() &&
                state[2]==total.toString() && state[3].toIntOrNull() in 0..total && state[4].toLongOrNull()!=null
            var processed=if(resume)state[3].toInt() else 0
            var last=if(resume)state[4].toLong() else 0L
            var notified=0L
            fun notify(force:Boolean=false) {
                val now=System.nanoTime()
                if(force || now-notified>250_000_000){notified=now;progress(stored.source.name,processed,total)}
            }
            fun budget() {
                val bytes=db.rawQuery("PRAGMA page_count",null).use {it.moveToFirst();it.getLong(0)}*db.pageSize
                val others=store.directory.listFiles().orEmpty().filter {
                    it.name.endsWith(".sqlite") && !it.name.startsWith(".") && it!=store.file(stored.source.id)
                }.sumOf(File::length)
                if(bytes>PersonalPlaylistStore.MAX_DATABASE || bytes+others>PersonalPlaylistStore.MAX_DISK)
                    throw IOException("Spazio insufficiente per preparare i video. La lista salvata resta disponibile.")
            }
            checkActive()
            onStart(db)
            VideoPerformance.count(if(resume)"index_resume" else "index_start")
            db.setMaximumSize(PersonalPlaylistStore.MAX_DATABASE)
            db.execSQL("PRAGMA temp_store=FILE")
            if(previous!=null)db.execSQL("ATTACH DATABASE ? AS prior",arrayOf(previous.path))
            notify(true)
            var first=!resume
            do {
                db.beginTransactionNonExclusive()
                try {
                    if(first) {
                        db.execSQL("DELETE FROM metadata WHERE key IN ('video-index','video-progress')")
                        createTables(db)
                        if(previous!=null)processed=reuseMetadata(db,filter)
                        first=false
                    }
                    val end=minOf(processed+CHUNK,total)
                    val missing=if(previous!=null)" AND NOT EXISTS(SELECT 1 FROM video_metadata v WHERE v.position=r.position)" else ""
                    db.compileStatement("INSERT OR IGNORE INTO video_genre_items VALUES(?,?)").use {genre->
                    db.compileStatement("INSERT INTO video_metadata VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use {insert->
                        while(processed<end) {
                            checkActive()
                            val start=processed
                            // Seek by rowid, avoiding a sort of the remaining list at each window.
                            val sql="""SELECT r.rowid,r.id,r.payload,r.position,r.content,a.added,r.groups_json
                                FROM records r NOT INDEXED JOIN video_added a ON a.id=r.id
                                WHERE r.active=1 AND r.rowid>?$filter$missing ORDER BY r.rowid LIMIT ?"""
                            db.rawQuery(sql,arrayOf(last.toString(),minOf(end-processed,256).toString())).use {c->while(c.moveToNext()) {
                                checkActive();last=c.getLong(0);val value=VodMetadata.from(store.decodeEntry(JSONObject(c.getString(2)),stored.descriptor))
                                insert.clearBindings()
                                insert.bindString(1,c.getString(1));insert.bindString(2,value.title);insert.bindString(3,value.kind.name)
                                insert.bindString(4,value.seriesKey);insert.bindString(5,value.seriesTitle)
                                listOf(value.season,value.episode,value.year).forEachIndexed {i,v->if(v==null)insert.bindNull(i+6) else insert.bindLong(i+6,v.toLong())}
                                insert.bindLong(9,value.duration);insert.bindString(10,value.description);insert.bindString(11,JSONArray(value.genres).toString())
                                insert.bindString(12,value.poster);insert.bindString(13,value.backdrop)
                                insert.bindLong(14,c.getLong(3));insert.bindString(15,c.getString(4));insert.bindLong(16,c.getLong(5))
                                insert.bindString(17,VideoSearch.index(value.title,value.seriesTitle,value.genres,value.people))
                                insert.bindString(18,c.getString(6))
                                value.seriesYear?.let {insert.bindLong(19,it.toLong())}
                                if(value.seriesKey.isEmpty())value.year?.let {insert.bindLong(20,it.toLong())}
                                insert.bindString(21,value.quality)
                                insert.bindString(22,value.language)
                                value.rating?.let {insert.bindDouble(23,it)}
                                value.popularity?.let {insert.bindDouble(24,it)}
                                insert.bindString(25,VideoSearch.fold(value.people))
                                value.tmdbId?.let {insert.bindLong(26,it.toLong())}
                                if(value.versionKey.isNotEmpty())insert.bindString(27,value.versionKey)
                                for(name in value.genres) {
                                    genre.bindString(1,name);genre.bindLong(2,c.getLong(3));genre.executeInsert()
                                }
                                insert.executeInsert();processed++;notify()
                            }}
                            if(processed==start)throw IOException("Impossibile preparare i video. La lista salvata resta disponibile.")
                        }
                    }}
                    db.execSQL("INSERT OR REPLACE INTO metadata VALUES('video-progress',?)",
                        arrayOf("$VERSION|$allScope|$total|$processed|$last"))
                    budget()
                    checkActive()
                    db.setTransactionSuccessful()
                }finally {db.endTransaction()}
                betweenChunks()
                checkActive()
            }while(processed<total)
            if(previous!=null)db.execSQL("DETACH DATABASE prior")
            notify(true)
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("CREATE INDEX video_item_content ON video_metadata(content,position)")
                db.execSQL("CREATE INDEX video_item_kind ON video_metadata(content,kind,position)")
                db.execSQL("CREATE INDEX video_item_series ON video_metadata(series_key,season,episode,position)")
                db.execSQL("CREATE INDEX video_item_version ON video_metadata(version_key) WHERE version_key IS NOT NULL")
                // A debut belongs to the whole series. Incomplete groups and episode order
                // must not change its year or promote an episode's date to the show's debut.
                db.execSQL("""CREATE TEMP TABLE debut AS SELECT series_key,MIN(series_year) AS year
                    FROM video_metadata WHERE series_key<>'' AND series_year IS NOT NULL GROUP BY series_key
                    HAVING MIN(series_year)=MAX(series_year)""")
                db.execSQL("CREATE UNIQUE INDEX temp.debut_key ON debut(series_key)")
                db.execSQL("""UPDATE video_metadata SET catalog_year=(SELECT year FROM debut d WHERE d.series_key=video_metadata.series_key)
                    WHERE series_key IN (SELECT series_key FROM debut)""")
                db.execSQL("DROP TABLE temp.debut")
                val hasVersions=db.rawQuery("SELECT 1 FROM video_metadata WHERE version_key IS NOT NULL LIMIT 1",null).use {it.moveToFirst()}
                db.execSQL("INSERT OR REPLACE INTO metadata VALUES('video-versions',?)",arrayOf(if(hasVersions)"1" else "0"))
                db.execSQL("INSERT INTO video_groups VALUES(0,'')")
                db.execSQL("INSERT OR IGNORE INTO video_groups(name) SELECT DISTINCT group_name FROM record_groups ORDER BY group_name")
                db.execSQL("CREATE INDEX video_group_name ON video_groups(name COLLATE NOCASE,name)")
                val scope=allScope
                for(grouped in listOf(false,true)) {
                        checkActive()
                        val from=if(grouped)"record_groups g JOIN video_items m ON m.position=g.position JOIN video_groups vg ON vg.name=g.group_name" else "video_items m"
                        val group=if(grouped)"vg.id" else "0"
                        val groupedColumns=if(grouped)"vg.id,m.display_key" else "m.display_key"
                        db.execSQL("INSERT INTO video_titles SELECT $scope,x.group_id,x.display_key,m.id,m.kind,m.position,x.episodes,m.sort_title,x.latest,m.catalog_year,m.version_key FROM (SELECT $group AS group_id,m.display_key,MIN(m.position) AS first_position,COUNT(*) AS episodes,MAX(m.added) AS latest FROM $from GROUP BY $groupedColumns) x JOIN video_items m ON m.position=x.first_position AND m.display_key=x.display_key")
                    }
                for((name,columns) in listOf("year" to "catalog_year,position,kind","key" to "display_key","kind" to "kind,position,id","title" to "sort_title COLLATE NOCASE,id,kind","added" to "added DESC,id,kind")) {
                    // Only a series lookup uses display_key. Avoid indexing every film twice.
                    val condition=if(name=="key")" WHERE kind='EPISODE'" else ""
                    checkActive()
                    db.execSQL("CREATE INDEX video_title_$name ON video_titles(scope,group_id,$columns)$condition")
                }
                db.execSQL("CREATE TABLE video_group_counts(scope INTEGER NOT NULL,group_id INTEGER NOT NULL,kind TEXT NOT NULL,n INTEGER NOT NULL,PRIMARY KEY(scope,group_id,kind)) WITHOUT ROWID")
                db.execSQL("INSERT INTO video_group_counts SELECT scope,group_id,kind,COUNT(*) FROM video_titles INDEXED BY video_title_kind WHERE group_id<>0 GROUP BY scope,group_id,kind")
                checkActive()
                budget()
                db.execSQL("DELETE FROM metadata WHERE key='video-progress'")
                db.execSQL("INSERT OR REPLACE INTO metadata VALUES('video-all-scope',?)",arrayOf(allScope.toString()))
                db.execSQL("INSERT OR REPLACE INTO metadata VALUES('video-index',?)",arrayOf(VERSION))
                db.setTransactionSuccessful()
            }finally {db.endTransaction()}
            VideoPerformance.count("index_complete")
            VideoIndexInfo(allScope,metadata("video-versions")=="1")
        }

    /** The caller has already checked that document defaults and bases are unchanged. */
    private fun reuseMetadata(db:SQLiteDatabase,filter:String):Int {
        if(!db.rawQuery("SELECT 1 FROM prior.metadata WHERE key='video-index' AND value=?",arrayOf(VERSION)).use {it.moveToFirst()})return 0
        db.execSQL("""INSERT INTO video_metadata
            SELECT r.id,m.title,m.kind,m.series_key,m.series_title,m.season,m.episode,m.year,m.duration,
              m.description,m.genres,m.poster,m.backdrop,r.position,r.content,a.added,m.search_key,r.groups_json,
              m.series_year,CASE WHEN m.series_key='' THEN m.year END,m.quality,m.language,m.rating,m.popularity,m.people,m.tmdb_id,m.version_key
            FROM records r JOIN prior.records p ON p.id=r.id AND p.active=1 AND p.payload=r.payload
            JOIN prior.video_metadata m ON m.id=p.id JOIN video_added a ON a.id=r.id
            WHERE r.active=1$filter""")
        db.execSQL("""INSERT INTO video_genre_items
            SELECT g.genre,m.position FROM prior.video_genre_items g JOIN prior.video_metadata p ON p.position=g.position
            JOIN video_metadata m ON m.id=p.id""")
        return db.rawQuery("SELECT COUNT(*) FROM video_metadata",null).use {it.moveToFirst();it.getInt(0)}
    }

    private fun createTables(db:SQLiteDatabase) {
        for(table in listOf("video_items","video_metadata","video_titles","video_groups","video_genre_items","video_group_counts")) {
            val type=db.rawQuery("SELECT type FROM sqlite_master WHERE name=?",arrayOf(table)).use {if(it.moveToFirst())it.getString(0) else "table"}
            db.execSQL("DROP ${if(type=="view")"VIEW" else "TABLE"} IF EXISTS main.$table")
        }
        // One physical metadata row per entry. The lean view avoids copying titles, IDs and series twice.
        db.execSQL("CREATE TABLE video_metadata(id TEXT NOT NULL UNIQUE,title TEXT NOT NULL,kind TEXT NOT NULL,series_key TEXT NOT NULL,series_title TEXT NOT NULL,season INTEGER,episode INTEGER,year INTEGER,duration INTEGER NOT NULL,description TEXT NOT NULL,genres TEXT NOT NULL,poster TEXT NOT NULL,backdrop TEXT NOT NULL,position INTEGER PRIMARY KEY,content TEXT NOT NULL,added INTEGER NOT NULL,search_key TEXT NOT NULL,groups_json TEXT NOT NULL,series_year INTEGER,catalog_year INTEGER,quality TEXT NOT NULL,language TEXT NOT NULL,rating REAL,popularity REAL,people TEXT NOT NULL,tmdb_id INTEGER,version_key TEXT)")
        db.execSQL("""CREATE VIEW video_items AS SELECT id,title,kind,series_key,series_title,season,episode,year,duration,position,content,added,
            CASE WHEN version_key IS NOT NULL THEN 'v:'||version_key WHEN series_key='' THEN 'i:'||id ELSE 's:'||series_key END AS display_key,
            catalog_year,quality,language,rating,popularity,people,tmdb_id,version_key,
            CASE WHEN series_key='' THEN title ELSE series_title END AS sort_title,search_key,groups_json FROM video_metadata""")
        db.execSQL("CREATE TABLE video_genre_items(genre TEXT COLLATE NOCASE NOT NULL,position INTEGER NOT NULL,PRIMARY KEY(genre,position)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE video_groups(id INTEGER PRIMARY KEY,name TEXT NOT NULL UNIQUE)")
        db.execSQL("CREATE TABLE video_titles(scope INTEGER NOT NULL,group_id INTEGER NOT NULL,display_key TEXT NOT NULL,id TEXT NOT NULL,kind TEXT NOT NULL,position INTEGER NOT NULL,episodes INTEGER NOT NULL,sort_title TEXT NOT NULL,added INTEGER NOT NULL,catalog_year INTEGER,version_key TEXT,PRIMARY KEY(scope,group_id,position)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE IF NOT EXISTS video_added(id TEXT PRIMARY KEY,added INTEGER NOT NULL) WITHOUT ROWID")
        if(!db.rawQuery("SELECT 1 FROM video_added LIMIT 1",null).use {it.moveToFirst()})
            db.execSQL("INSERT INTO video_added SELECT id,0 FROM records")
    }
}
