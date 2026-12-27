package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.PersonalM3uParser
import it.lumetv.core.PlaylistEntry
import it.lumetv.core.PlaylistFormatException
import it.lumetv.core.PlaylistIdentity
import it.lumetv.core.PlaylistMetadata
import it.lumetv.core.PlaylistDescriptor
import it.lumetv.core.PlaylistContentKind
import it.lumetv.core.PlaylistDiagnostic
import it.lumetv.core.PlaylistDiagnosticCode
import it.lumetv.core.PlaylistDocument
import it.lumetv.core.PlaylistContentClassifier
import it.lumetv.core.PlaylistClassificationReason
import it.lumetv.core.PlaylistVodMarker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Reader
import java.security.MessageDigest
import java.util.UUID

internal data class PlaylistStored(val source: PersonalPlaylistSource, val address: String,
    val etag: String? = null, val modified: String? = null, val attempted: Long = 0,
    val retryAt: Long = 0, val failures: Int = 0, val serverRetryAt: Long = 0,
    val settings: PlaylistSettings = PlaylistSettings(), val descriptor: PlaylistDescriptor = PlaylistDescriptor(),
    val report: PlaylistPreview? = null,val classificationVersion:Int=PlaylistContentClassifier.VERSION,
    val classificationNeedsRefresh:Boolean=false,val classificationConflicts:Int=0,val importVersion:Int=PersonalM3uParser.VERSION)

internal data class PlaylistStageResult(val file: File, val preview: PlaylistPreview, val descriptor: PlaylistDescriptor)

/** One closed SQLite snapshot per source; an import only replaces the live snapshot after validation. */
internal class PersonalPlaylistStore(val directory: File, private val saver: () -> Boolean = { false }) {
    companion object {
        // A newly constructed repository can coexist with an in-flight import. Only
        // discard scratch files known to predate this process, never a current draft.
        internal val startedAt = System.currentTimeMillis() - if(android.os.Build.VERSION.SDK_INT >= 24)
            (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()).coerceAtLeast(0L) else 0L
        const val MAX_DATABASE = 1024L * 1024 * 1024
        const val MAX_DISK = 2L * 1024 * 1024 * 1024
        const val MAX_ARCHIVED = 5_000
        private const val CLASSIFICATION_DEFERRED = "Riconoscimento VOD non aggiornato. La copia salvata resta disponibile. Libera spazio e riapri l’app, oppure verifica di nuovo la lista."
        fun validId(id: String) = Regex("user_[a-f0-9]{32}").matches(id)
    }
    fun file(id: String): File { require(validId(id)); return File(directory, "$id.sqlite") }
    fun cleanup(registered: Set<String>) {
        directory.listFiles()?.forEach { file ->
            val id = file.name.substringBefore('.')
            if (validId(id) && id !in registered) file.delete()
            if (!file.name.startsWith(".draft-") || file.lastModified() >= startedAt) return@forEach
            // Video migration checkpoints can survive a process restart. A .part
            // is never a checkpoint. Preserve recovery journals of resumable drafts.
            val base = file.name.substringBefore(".sqlite") + ".sqlite"
            val checkpoint = File(directory,base)
            if (file.name.startsWith(".draft-video-") && !file.name.startsWith("$base.part") &&
                checkpoint.isFile && System.currentTimeMillis()-checkpoint.lastModified()<=86_400_000) return@forEach
            if (file.name.endsWith(".sqlite") || file.name.endsWith(".part")) sidecars(file)
            file.delete()
        }
    }

    fun stage(reader: Reader, base: String?, kind: MediaKind, allowHttp: Boolean,
              checkActive: () -> Unit, progress: (Int) -> Unit, settings: PlaylistSettings = PlaylistSettings(),
              include: ((String) -> PlaylistDocument)? = null): PlaylistStageResult {
        directory.mkdirs()
        checkSpace(16L * 1024 * 1024)
        val target = File(directory, ".draft-${UUID.randomUUID()}.sqlite")
        try {
            val sample = mutableListOf<String>()
            var drm = 0
            val economy = saver()
            val report = create(target).use { db ->
                markCompact(db,economy,settings.contentOverride==PlaylistContentKind.VOD)
                db.execSQL("PRAGMA temp_store=FILE")
                attachWork(db,target)
                db.beginTransaction()
                try {
                    db.execSQL("CREATE TABLE work.import_fingerprints(value TEXT PRIMARY KEY)")
                    db.compileStatement("INSERT OR IGNORE INTO work.import_fingerprints(value) VALUES(?)").use { fingerprint ->
                    db.compileStatement("INSERT OR IGNORE INTO record_groups(group_name,position) VALUES(?,?)").use { group ->
                    db.compileStatement("INSERT INTO records(id,payload,name,number,logo,kind,groups_json,position,active,seen,identity1,identity2,identity3,content) VALUES(?,?,?,?,?,?,?,?,1,0,?,?,?,?)").use { insert ->
                        val result = PersonalM3uParser.scan(reader, base, kind, { PersonalPlaylistNetwork.allowed(it, allowHttp) }, checkActive, {
                            progress(it); if (it % 256 == 0) checkSpace(8L * 1024 * 1024)
                        }, settings.reading, budget = it.lumetv.core.PlaylistScanBudget { value ->
                            fingerprint.bindString(1,value);fingerprint.executeInsert()!=-1L
                        }, include = include) { entry ->
                            try {
                                val drmSpec = PersonalPlaybackConfig.validate(entry, allowHttp, settings)
                                bindEntry(insert, entry, PlaylistIdentity.newId(), 0, economy=economy,
                                    forceVod=settings.contentOverride==PlaylistContentKind.VOD)
                                indexEntryGuide(db,entry,insert.executeInsert())
                                entry.groups.forEach { name -> group.bindString(1,name);group.bindLong(2,entry.position.toLong());group.executeInsert() }
                                if (sample.size < 5) sample += entry.name
                                if (drmSpec != null) drm++
                                null
                            } catch (error: PlaylistFormatException) { error.message ?: "La configurazione del canale non è supportata." }
                        }
                        LiveCatalogIndex.populate(db,checkActive,settings.contentOverride)
                        db.setTransactionSuccessful(); result
                    } } }
                } finally { db.endTransaction() }
            }
            return PlaylistStageResult(target, PlaylistPreview(report.imported, sample, report.excluded, report.duplicates,
                report.warnings, report.httpEntries, drm, report.diagnostics, report.diagnosticCounts), report.descriptor)
        } catch (error: Exception) { target.delete(); File(target.path + "-journal").delete(); throw error }
        finally {deleteWork(target)}
    }

    /** Compare the persisted, parsed records, including order and effective classification.
     * Raw downloads can contain nested documents, so URL or file length alone is insufficient. */
    fun sameRecords(draft:File, previous:File, checkActive:()->Unit = {}):Boolean=readDb(draft).use { db ->
        db.execSQL("ATTACH DATABASE ? AS prior",arrayOf(previous.path))
        // Equal payloads never cross JNI. On a codec or profile change compare only
        // differing representations, in bounded windows. Retain even ambiguous IDs
        // when an unchanged provider returns HTTP 200 after the application upgrade.
        val sql="""SELECT n.rowid,n.payload,p.payload,p.id IS NULL OR p.content<>n.content
                       OR p.groups_json<>n.groups_json
            FROM records n NOT INDEXED LEFT JOIN prior.records p
            ON p.active=1 AND p.position=n.position
            WHERE n.rowid>? AND n.active=1 AND (p.id IS NULL OR p.payload<>n.payload
                OR p.content<>n.content OR p.groups_json<>n.groups_json)
            ORDER BY n.rowid LIMIT 256"""
        var last=0L
        do {
            checkActive()
            var different=0
            db.rawQuery(sql,arrayOf(last.toString())).use { rows ->
                while (rows.moveToNext()) {
                    if (rows.getInt(3)!=0 || PlaylistPayload.read(rows,1)!=PlaylistPayload.read(rows,2)) return false
                    last=rows.getLong(0)
                    different++
                }
            }
        } while (different==256)
        true
    }

    fun videoContent(draft:File,stored:PlaylistStored):Boolean {
        stored.settings.contentOverride?.let {return it==PlaylistContentKind.VOD}
        return readDb(draft).use {db->
            db.rawQuery("SELECT 1 FROM records WHERE active=1 AND content='VOD' LIMIT 1",null).use {it.moveToFirst()}
        }
    }

    fun prepareCommit(draft: File, stored: PlaylistStored, previous: File?, now: Long, lastConfirmed: Long = 0L,
                      checkActive: () -> Unit = {}) {
        require(draft != previous)
        val largeVod = stored.source.count >= 8192 && videoContent(draft,stored)
        if (largeVod && previous != null) {
            // The input has already been parsed into a private draft. Budget for
            // matching scratch space and the derived Video catalog before rewriting.
            checkSpace(12L*1024*1024 + stored.source.count*440L)
        }
        checkSpace(8L * 1024 * 1024)
        try {writeDb(draft).use { db ->
            if (previous != null) db.execSQL("ATTACH DATABASE ? AS prior", arrayOf(previous.absolutePath))
            attachWork(db,draft)
            try {
                db.beginTransactionNonExclusive()
                try {
                    if (previous != null) {
                        db.execSQL("CREATE TABLE work.matches(row_id INTEGER PRIMARY KEY,id TEXT NOT NULL UNIQUE)")
                        db.execSQL("CREATE TABLE work.fresh_keys(k TEXT PRIMARY KEY,rid INTEGER NOT NULL,n INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE work.old_keys(k TEXT PRIMARY KEY,id TEXT NOT NULL,n INTEGER NOT NULL)")
                        val freshCount=db.rawQuery("SELECT COUNT(*) FROM records",null).use {it.moveToFirst();it.getLong(0)}
                        for (key in 1..3) {
                            db.execSQL("DELETE FROM work.fresh_keys");db.execSQL("DELETE FROM work.old_keys")
                            // Ordered index scans stream each group into an on-disk table instead of
                            // materializing two complete GROUP BY subqueries in SQLite's native heap.
                            db.execSQL("""INSERT INTO work.fresh_keys SELECT identity$key,MIN(rowid),COUNT(*)
                                FROM records INDEXED BY match$key WHERE identity$key IS NOT NULL
                                AND rowid NOT IN (SELECT row_id FROM work.matches) GROUP BY identity$key""")
                            db.execSQL("""INSERT INTO work.old_keys SELECT identity$key,MIN(id),COUNT(*)
                                FROM prior.records INDEXED BY match$key WHERE identity$key IS NOT NULL
                                AND id NOT IN (SELECT id FROM work.matches) GROUP BY identity$key""")
                            db.execSQL("""INSERT INTO work.matches(row_id,id) SELECT fresh.rid,old.id
                                FROM work.fresh_keys fresh JOIN work.old_keys old ON fresh.k=old.k
                                WHERE fresh.n=1 AND old.n=1""")
                            val matched=db.rawQuery("SELECT COUNT(*) FROM work.matches",null).use {it.moveToFirst();it.getLong(0)}
                            if(matched==freshCount)break
                        }
                    }
                    val identity = if(previous==null) "" else
                        ",id=COALESCE((SELECT id FROM work.matches WHERE matches.row_id=records.rowid),id)"
                    if(largeVod) {
                        // Only the private, disposable draft is touched. Keep rollback
                        // journals bounded even if every ID and timestamp has changed.
                        // A stopped process can never publish one of these partial batches.
                        var lower=0L
                        val max=db.rawQuery("SELECT MAX(rowid) FROM records",null).use { it.moveToFirst();it.getLong(0) }
                        while(lower<max) {
                            checkActive()
                            checkSpace(8L*1024*1024)
                            val upper=lower+8192
                            db.execSQL("UPDATE records SET seen=?$identity WHERE rowid>? AND rowid<=?",arrayOf(now,lower,upper))
                            lower=upper
                            db.setTransactionSuccessful()
                            db.endTransaction()
                            db.beginTransactionNonExclusive()
                        }
                    } else {
                        if(previous!=null)db.execSQL("UPDATE records SET id=(SELECT id FROM work.matches WHERE matches.row_id=records.rowid) WHERE rowid IN (SELECT row_id FROM work.matches)")
                        db.execSQL("UPDATE records SET seen=?",arrayOf(now))
                    }
                    if (previous != null) {
                        // Identical refreshes update only the source's check time. Count that
                        // confirmation for active entries, never extend an existing archive.
                        db.execSQL("CREATE TABLE work.archived_ids(id TEXT PRIMARY KEY,last_seen INTEGER NOT NULL)")
                        db.execSQL("""INSERT INTO work.archived_ids SELECT id,last_seen FROM (
                            SELECT id,rowid AS sequence,CASE WHEN active=1 THEN MAX(seen,?) ELSE seen END AS last_seen
                            FROM prior.records WHERE id NOT IN (SELECT id FROM records))
                            WHERE last_seen>=? ORDER BY last_seen DESC,sequence DESC LIMIT $MAX_ARCHIVED""",
                            arrayOf(lastConfirmed,now-30L*86_400_000))
                        db.execSQL("""INSERT OR IGNORE INTO records
                            SELECT id,payload,name,number,logo,kind,groups_json,position,0,last_seen,identity1,identity2,identity3,content
                            FROM work.archived_ids CROSS JOIN prior.records USING(id)""")
                    }
                    // Store only new live entries, keyed by the new SQLite rowid. Carry their
                    // original addition time across reorders using the reconciled public IDs.
                    if(previous!=null && stored.settings.contentOverride!=PlaylistContentKind.VOD) {
                        db.execSQL("CREATE TABLE live_added(rid INTEGER PRIMARY KEY,stamp INTEGER NOT NULL,pos INTEGER NOT NULL)")
                        val live=if(stored.settings.contentOverride==PlaylistContentKind.LIVE)"" else " AND r.content='LIVE'"
                        db.execSQL("""INSERT INTO live_added SELECT r.rowid,?,r.position FROM records r
                            WHERE r.active=1 AND r.kind='TV'$live AND r.rowid NOT IN (SELECT row_id FROM work.matches)""",arrayOf(now))
                        if(db.rawQuery("SELECT 1 FROM prior.sqlite_master WHERE type='table' AND name='live_added'",null).use {it.moveToFirst()})
                            db.execSQL("""INSERT OR IGNORE INTO live_added SELECT r.rowid,a.stamp,r.position
                                FROM prior.live_added a JOIN prior.records p ON p.rowid=a.rid
                                JOIN records r ON r.id=p.id WHERE r.active=1 AND r.kind='TV'$live""")
                        db.execSQL("CREATE INDEX live_added_stamp ON live_added(stamp DESC,pos)")
                    }
                    VideoCatalogIndex.recordAdded(db,previous!=null,now)
                    writeMetadata(db, stored)
                    db.setTransactionSuccessful()
                } finally { if (db.inTransaction()) db.endTransaction() }
            } finally { if (previous != null) db.execSQL("DETACH DATABASE prior") }
        }}catch (error:Exception) {
            if(largeVod) discard(draft)
            throw error
        }finally {deleteWork(draft)}
    }

    internal fun discard(draft:File) {
        require(draft.parentFile==directory && draft.name.startsWith(".draft-"))
        sidecars(draft)
        draft.delete()
        deleteWork(draft)
    }

    private fun attachWork(db:SQLiteDatabase,draft:File) {
        db.execSQL("ATTACH DATABASE ? AS work",arrayOf(draft.path+".work"))
        db.execSQL("PRAGMA work.cache_size=-2048")
    }
    private fun deleteWork(draft:File) {val file=File(draft.path+".work");sidecars(file);file.delete()}

    fun commit(draft: File, id: String) {
        val destination = file(id)
        val size = directory.listFiles().orEmpty().filter { it.name.endsWith(".sqlite") && !it.name.startsWith(".") && it != destination }.sumOf(File::length) + draft.length()
        if (draft.length() > MAX_DATABASE || size > MAX_DISK) throw IOException("Le liste personali superano il limite di spazio previsto (1 GiB per lista, 2 GiB complessivi).")
        // Both files are on the app's private filesystem and all connections are closed.
        sidecars(destination)
        if(!draft.renameTo(destination))throw IOException("Non riesco a salvare la lista. La copia precedente è stata conservata.")
        sidecars(draft)
    }

    fun read(id: String,checkActive:()->Unit={},progress:(String,Int,Int)->Unit={_,_,_->}): PlaylistStored? {
        val source = file(id)
        if (!source.exists()) migrate(id)
        if (!source.exists()) return null
        var oldFormat = false
        // Startup must allow SQLite to recover a hot rollback journal left by a killed index build.
        // Ordinary catalog reads stay read-only after this short recovery/metadata check.
        val result = SQLiteDatabase.openDatabase(source.absolutePath,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            val stored = db.rawQuery("SELECT value FROM metadata WHERE key='source'", null).use { cursor ->
                if (!cursor.moveToFirst()) throw IOException("Archivio della lista incompleto.")
                val root = JSONObject(cursor.getString(0)); oldFormat = root.getInt("version") < 4
                decodeMetadata(root)
            }
            require(stored.source.id == id && stored.source.count in 0..PersonalM3uParser.MAX_ENTRIES)
            val count = db.rawQuery("SELECT COUNT(*) FROM records WHERE active=1", null).use { it.moveToFirst(); it.getInt(0) }
            require(count == stored.source.count)
            stored
        }
        // V2 remains readable if there is temporarily no room for the metadata-only upgrade.
        val compatible=if(oldFormat)result.copy(classificationVersion=0).also {upgradeContent(it)} else result
        ensureCatalogIndex(id)
        if(compatible.classificationVersion>=PlaylistContentClassifier.VERSION)return compatible
        return try {change(compatible,true,checkActive,progress)}
        catch(_:IOException){classificationDeferred(compatible)}
        catch(_:android.database.sqlite.SQLiteException){classificationDeferred(compatible)}
    }

    // An optional local upgrade must never make an otherwise readable saved list disappear.
    private fun classificationDeferred(stored:PlaylistStored)=stored.copy(source=stored.source.copy(error=CLASSIFICATION_DEFERRED))

    fun change(stored: PlaylistStored,reclassify:Boolean=false,checkActive:()->Unit={},progress:(String,Int,Int)->Unit={_,_,_->}):PlaylistStored = writeDb(file(stored.source.id)).use { db ->
        if(reclassify)checkSpace(8L*1024*1024)
        db.beginTransaction()
        try {
            val next=if(reclassify)classify(db,stored,checkActive,progress) else stored
            if (reclassify) LiveCatalogIndex.populate(db,checkActive,next.settings.contentOverride)
            else LiveCatalogIndex.verifyOverride(db,next.settings.contentOverride)
            checkActive();writeMetadata(db,next)
            if(reclassify) {
                db.execSQL("DELETE FROM metadata WHERE key IN ('video-index','video-progress')")
                val bytes=db.rawQuery("PRAGMA page_count",null).use {it.moveToFirst();it.getLong(0)}*db.pageSize
                val others=directory.listFiles().orEmpty().filter {it.name.endsWith(".sqlite") && !it.name.startsWith(".") && it!=file(stored.source.id)}.sumOf(File::length)
                if(bytes>MAX_DATABASE || bytes+others>MAX_DISK)throw IOException("La classificazione supera il limite di spazio delle liste (1 GiB per lista, 2 GiB complessivi). La copia precedente è stata conservata.")
            }
            db.setTransactionSuccessful();next
        } finally { db.endTransaction() }
    }

    /** Keyset batches bound memory; source settings and both classification representations commit together. */
    private fun classify(db:SQLiteDatabase,stored:PlaylistStored,checkActive:()->Unit,progress:(String,Int,Int)->Unit):PlaylistStored {
        val economy=saver()
        val classifier=PlaylistContentClassifier(stored.settings.reading)
        val total=db.rawQuery("SELECT COUNT(*) FROM records",null).use {it.moveToFirst();it.getInt(0)}
        var last=0L;var processed=0;var legacy=false;var notified=0L;var conflicts=0
        fun notify(force:Boolean=false) {val time=System.nanoTime();if(force || time-notified>200_000_000){notified=time;progress(stored.source.name,processed,total)}}
        notify(true)
        db.compileStatement("UPDATE records SET payload=?,content=? WHERE rowid=?").use {update->
            while(processed<total) {
                checkActive()
                var read=0
                db.rawQuery("SELECT rowid,payload,active FROM records WHERE rowid>? ORDER BY rowid LIMIT 200",arrayOf(last.toString())).use {cursor->
                    while(cursor.moveToNext()) {
                        checkActive();last=cursor.getLong(0);val root=JSONObject(PlaylistPayload.read(cursor,1));val entry=decodeEntry(root,stored.descriptor)
                        val retained=entry.metadata.legacyVod || entry.metadata.classificationVersion==0 && entry.metadata.contentKind==PlaylistContentKind.VOD
                        val result=classifier.classify(entry.metadata.attributes,entry.metadata.defaults,entry.metadata.duration,
                            runCatching {java.net.URI(entry.url)}.getOrNull(),entry.groups,entry.metadata.vodMarker,retained)
                        val metadata=root.optJSONObject("metadata") ?: JSONObject().also {root.put("metadata",it)}
                        val structural=result.kind==PlaylistContentKind.PLAYLIST
                        val kind=if(structural)entry.metadata.contentKind.takeUnless {it==PlaylistContentKind.PLAYLIST} ?: PlaylistContentKind.LIVE else result.kind
                        metadata.put("content",kind.name).put("vodMarker",entry.metadata.vodMarker.name)
                            .put("classificationReason",result.reason.name).put("classificationVersion",PlaylistContentClassifier.VERSION).put("legacyVod",retained)
                        PlaylistPayload.bind(update,1,root.toString(),kind==PlaylistContentKind.VOD || stored.settings.contentOverride==PlaylistContentKind.VOD,economy)
                        update.bindString(2,kind.name);update.bindLong(3,last);update.executeUpdateDelete()
                        if(cursor.getInt(2)==1) {
                            if(result.reason==PlaylistClassificationReason.LEGACY_VOD || structural)legacy=true
                            if(result.conflicting)conflicts++
                        }
                        processed++;read++;notify()
                    }
                }
                if(read==0)throw IOException("Impossibile completare la classificazione. La copia precedente è stata conservata.")
            }
        }
        markCompact(db,economy,stored.settings.contentOverride==PlaylistContentKind.VOD)
        notify(true)
        return stored.copy(source=if(stored.source.error==CLASSIFICATION_DEFERRED)stored.source.copy(error="") else stored.source,
            classificationVersion=PlaylistContentClassifier.VERSION,classificationNeedsRefresh=legacy,classificationConflicts=conflicts)
    }

    fun channels(id: String,override:PlaylistContentKind?=null): List<Channel> = readDb(file(id)).use { db ->
        db.rawQuery("SELECT id,name,number,logo,kind,groups_json,position,content FROM records WHERE active=1 ORDER BY position", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val groups = groups(JSONArray(cursor.getString(5)))
                    val key = cursor.getString(0)
                    val content=override ?: PlaylistContentKind.valueOf(cursor.getString(7))
                    add(Channel(key, cursor.getString(1), if (cursor.isNull(2)) 9999 else cursor.getInt(2), if(content==PlaylistContentKind.LIVE)PersonalGuideKeys.channel(id,key) else "", groups.joinToString(" · "),
                        "", "", "personal", key, kind = MediaKind.valueOf(cursor.getString(4)), sourceId = id,
                        position = cursor.getInt(6), groups = groups, numberKnown = !cursor.isNull(2),contentKind=content))
                }
            }
        }
    }
    /** The metadata read already verified the total. Only project a bounded preview here. */
    fun firstRows(stored:PlaylistStored,limit:Int):List<Channel> =
        readDb(file(stored.source.id)).use {db->
            db.rawQuery("""SELECT id,name,number,kind,groups_json,position,content FROM records
                WHERE active=1 ORDER BY position LIMIT ?""",arrayOf(limit.toString())).use {c->
                buildList {while(c.moveToNext())add(catalogDisplay(c,stored.source.id,stored.settings.contentOverride))}
            }
        }

    /** One indexed lookup for all the recent IDs, even if they belong to other lists. */
    fun previewExtras(stored:PlaylistStored,ids:Collection<String>):List<Channel> {
        if(ids.isEmpty())return emptyList()
        return readDb(file(stored.source.id)).use { db->
            val args=ids.toTypedArray()
            db.rawQuery("""SELECT id,name,number,kind,groups_json,position,content FROM records
                WHERE id IN (${args.joinToString(","){"?"}}) AND +active=1""",args).use {cursor->
                buildList {while(cursor.moveToNext())add(catalogDisplay(cursor,stored.source.id,stored.settings.contentOverride))}
            }
        }
    }

    fun knownIds(id: String): Set<String> = readDb(file(id)).use { db ->
        db.rawQuery("SELECT id FROM records", null).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }
    fun entry(id: String, channelId: String): PlaylistEntry? = readDb(file(id)).use { db ->
        val descriptor = db.rawQuery("SELECT value FROM metadata WHERE key='source'", null).use { c ->
            if (c.moveToFirst()) JSONObject(c.getString(0)).let {readDescriptor(it.optJSONObject("documents"),it.optJSONObject("bases"))} else PlaylistDescriptor()
        }
        db.rawQuery("SELECT payload FROM records WHERE id=? AND active=1", arrayOf(channelId)).use { cursor ->
            if (cursor.moveToFirst()) decodeEntry(JSONObject(PlaylistPayload.read(cursor,0)), descriptor) else null
        }
    }
    fun liveGuideEntries(stored: PlaylistStored, ids: List<String>): Map<String, PlaylistEntry> {
        if (ids.isEmpty() || stored.settings.contentOverride == PlaylistContentKind.VOD) return emptyMap()
        return readDb(file(stored.source.id)).use { db ->
            val placeholders = ids.joinToString(",") { "?" }
            // Only id should drive this small lookup. SQLite otherwise sometimes walks
            // the entire active/content index to fetch a handful of visible channels.
            val live = if (stored.settings.contentOverride == PlaylistContentKind.LIVE) "" else " AND +content='LIVE'"
            db.rawQuery("SELECT id,payload FROM records WHERE +active=1 AND id IN ($placeholders)$live", ids.toTypedArray()).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(cursor.getString(0), decodeEntry(JSONObject(PlaylistPayload.read(cursor,1)), stored.descriptor))
                    }
                }
            }
        }
    }

    fun delete(id: String) {
        file(id).delete(); sidecars(file(id))
        AtomicFile(File(directory, "$id.json")).delete()
    }
    private fun sidecars(file:File) {listOf("-journal","-wal","-shm").forEach {File(file.path+it).delete()}}

    private fun migrate(id: String) {
        val legacy = AtomicFile(File(directory, "$id.json"))
        if (!legacy.baseFile.exists() && !File(legacy.baseFile.path + ".bak").exists()) return
        val target = File(directory, ".draft-migration-${UUID.randomUUID()}.sqlite")
        try {
            val economy = saver()
            create(target).use { db ->
                markCompact(db,economy,false)
                db.beginTransaction()
                try {
                    var count = 0
                    var insecure = false
                    val root = JSONObject()
                    var recordsRead = false
                    db.compileStatement("INSERT INTO records(id,payload,name,number,logo,kind,groups_json,position,active,seen,identity1,identity2,identity3,content) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { insert ->
                        legacy.openRead().use { input ->
                            if (legacy.baseFile.length() > 32L * 1024 * 1024) throw IOException("Archivio precedente troppo grande.")
                            JsonReader(input.reader(Charsets.UTF_8)).use { reader ->
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    val name = reader.nextName()
                                    if (name != "records") {
                                        require(root.length() < 32 && !root.has(name))
                                        root.put(name, readLegacyValue(reader))
                                    } else {
                                        require(!recordsRead); recordsRead = true
                                        var rows = 0
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            require(++rows <= 10_000)
                                            val record = readLegacyValue(reader) as? JSONObject ?: throw IOException("Archivio precedente non valido.")
                                            val entry = decodeEntry(record)
                                            require(PersonalPlaylistNetwork.allowed(java.net.URI(entry.url), true))
                                            val key = record.getString("id"); require(Regex("[a-f0-9]{24}").matches(key))
                                            val active = record.optBoolean("active")
                                            bindEntry(insert, entry, key, record.getLong("seen"), active, economy)
                                            indexEntryGuide(db,entry,insert.executeInsert())
                                            if (active) { count++; if (java.net.URI(entry.url).scheme.equals("http", true)) insecure = true }
                                        }
                                        reader.endArray()
                                    }
                                }
                                reader.endObject(); require(reader.peek() == JsonToken.END_DOCUMENT)
                            }
                        }
                    }
                    require(recordsRead && root.getInt("version") == 1 && root.getString("id") == id && count <= 5_000)
                    PlaylistCatalogIndex.populate(db)
                    LiveCatalogIndex.populate(db)
                    val source = PersonalPlaylistSource(id, root.getString("name").take(100), PlaylistLocation.valueOf(root.getString("location")),
                        root.getBoolean("enabled") && !insecure, count, root.getLong("updated"), root.getLong("checked"), root.getLong("revision"),
                        MediaKind.valueOf(root.getString("kind")), root.optString("error"), metadataComplete = false)
                    writeMetadata(db, PlaylistStored(source, root.optString("address"), optional(root,"etag"), optional(root,"modified"),
                        root.optLong("attempted"), root.optLong("retryAt"), root.optInt("failures").coerceIn(0, 10),classificationVersion=0))
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            commit(target, id)
            legacy.delete()
        } finally { target.delete(); File(target.path + "-journal").delete() }
    }

    private fun readLegacyValue(reader: JsonReader, depth: Int = 0): Any {
        require(depth <= 4)
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName(); require(length() < 32 && !has(key))
                    put(key, readLegacyValue(reader, depth + 1))
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                reader.beginArray()
                while (reader.hasNext()) { require(length() < 32); put(readLegacyValue(reader, depth + 1)) }
                reader.endArray()
            }
            JsonToken.STRING -> reader.nextString().also { require(it.length <= 64 * 1024) }
            JsonToken.NUMBER -> reader.nextLong()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
            else -> throw IOException("Archivio precedente non valido.")
        }
    }

    internal fun create(file: File): SQLiteDatabase {
        val db = writeDb(file)
        try {
            db.execSQL("CREATE TABLE records(id TEXT PRIMARY KEY,payload TEXT NOT NULL,name TEXT NOT NULL,number INTEGER,logo TEXT NOT NULL,kind TEXT NOT NULL,groups_json TEXT NOT NULL,position INTEGER NOT NULL,active INTEGER NOT NULL,seen INTEGER NOT NULL,identity1 TEXT,identity2 TEXT NOT NULL,identity3 TEXT NOT NULL,content TEXT NOT NULL DEFAULT 'LIVE')")
            db.execSQL("CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL)")
            db.execSQL("CREATE INDEX active_position ON records(active,position)")
            db.execSQL("CREATE INDEX content_position ON records(active,content,position)")
            PlaylistCatalogIndex.create(db)
            db.execSQL("CREATE TABLE entry_guides(rid INTEGER PRIMARY KEY)")
            for (i in 1..3) db.execSQL("CREATE INDEX match$i ON records(identity$i)")
            return db
        } catch (error: Exception) { db.close(); throw error }
    }

    /** Transfer only active entries; receiving devices allocate their own source and channel IDs. */
    fun writeTransfer(stored:PlaylistStored,output:java.io.OutputStream,check:()->Unit) {
        BackupIO.writeLine(output,JSONObject().put("format","lumetv-playlist").put("version",1).put("metadata",metadata(stored)))
        readDb(file(stored.source.id)).use {db->
            db.rawQuery("SELECT payload FROM records WHERE active=1 ORDER BY position,id",null).use {cursor->
                var count=0
                while(cursor.moveToNext()) {
                    if(count++%128==0)check()
                    BackupIO.writeLine(output,JSONObject(PlaylistPayload.read(cursor,0)))
                }
            }
        }
    }

    fun stageTransfer(input:java.io.InputStream,check:()->Unit):PlaylistDraft {
        directory.mkdirs();checkSpace(16L*1024*1024)
        val header=BackupIO.line(input) ?: throw IOException("La lista ricevuta è incompleta.")
        require(header.getString("format")=="lumetv-playlist" && header.getInt("version")==1)
        val stored=decodeMetadata(header.getJSONObject("metadata"))
        require(stored.source.count in 1..PersonalM3uParser.MAX_ENTRIES)
        if(stored.source.location==PlaylistLocation.URL) {
            val uri=java.net.URI(stored.address)
            require(stored.address.length<=8192 && uri.rawUserInfo==null && uri.rawFragment==null && PersonalPlaylistNetwork.allowed(uri,true))
        } else require(stored.address.isEmpty())
        val target=File(directory,".draft-${UUID.randomUUID()}.sqlite")
        try {
            val sample=mutableListOf<String>();var count=0;var drm=0;var http=0
            val economy = saver()
            val forceVod = stored.settings.contentOverride == PlaylistContentKind.VOD
            create(target).use {db->
                markCompact(db,economy,forceVod)
                db.beginTransaction()
                try {
                    db.compileStatement("INSERT INTO records(id,payload,name,number,logo,kind,groups_json,position,active,seen,identity1,identity2,identity3,content) VALUES(?,?,?,?,?,?,?,?,1,0,?,?,?,?)").use {insert->
                        while(true) {
                            check()
                            val row=BackupIO.line(input) ?: break
                            require(++count<=stored.source.count)
                            val entry=decodeEntry(row,stored.descriptor)
                            require(entry.name.isNotBlank() && entry.position in 0..PersonalM3uParser.MAX_ENTRIES && entry.metadata.contentKind!=PlaylistContentKind.PLAYLIST)
                            if(PersonalPlaybackConfig.validate(entry,true,stored.settings)!=null)drm++
                            if(entry.url.startsWith("http://",true))http++
                            bindEntry(insert,entry,PlaylistIdentity.newId(),0,economy=economy,forceVod=forceVod);indexEntryGuide(db,entry,insert.executeInsert())
                            if(sample.size<5)sample+=entry.name
                            if(count%256==0)checkSpace(8L*1024*1024)
                        }
                    }
                    require(count==stored.source.count)
                    PlaylistCatalogIndex.populate(db)
                    LiveCatalogIndex.populate(db,check,stored.settings.contentOverride)
                    db.setTransactionSuccessful()
                }finally {db.endTransaction()}
            }
            return PlaylistDraft(stored.source.location,stored.address,stored.source.defaultKind,
                PlaylistPreview(count,sample,0,0,emptyList(),http,drm),target,stored.source.allowHttp,
                settings=stored.settings,descriptor=stored.descriptor)
        }catch(error:Exception){target.delete();File(target.path+"-journal").delete();throw error}
    }

    /** Portable records, not externally supplied SQLite databases or executable SQL. */
    fun writeBackup(stored:PlaylistStored,output:java.io.OutputStream,check:()->Unit,reference:(String)->Unit) {
        BackupIO.writeLine(output,metadata(stored))
        readDb(file(stored.source.id)).use {db->
            db.rawQuery("SELECT id,payload,active,seen FROM records ORDER BY position,id",null).use {cursor->
                var count=0
                while(cursor.moveToNext()) {
                    if(count++%128==0)check()
                    val id=cursor.getString(0);reference(id)
                    BackupIO.writeLine(output,JSONObject().put("id",id).put("entry",JSONObject(PlaylistPayload.read(cursor,1)))
                        .put("active",cursor.getInt(2)==1).put("seen",cursor.getLong(3)))
                }
            }
        }
    }

    fun readBackup(input:java.io.InputStream,id:String,check:()->Unit,record:(String)->Unit):BackupPlaylist {
        require(validId(id));directory.mkdirs();checkSpace(16L*1024*1024)
        val header=BackupIO.line(input) ?: throw IOException("La lista nel backup è incompleta.")
        val old=decodeMetadata(header)
        require(old.source.id==id && old.source.name.isNotBlank() && old.source.name.length<=100)
        require(old.source.count in 0..PersonalM3uParser.MAX_ENTRIES && old.source.updated>=0)
        if(old.source.location==PlaylistLocation.URL) {
            val uri=runCatching {java.net.URI(old.address)}.getOrNull()
            require(uri!=null && uri.rawUserInfo==null && uri.rawFragment==null && old.address.length<=8192 && PersonalPlaylistNetwork.allowed(uri,true))
        } else require(old.address.isEmpty())
        val stored=old.copy(source=old.source.copy(error="",refreshing=false,nextRetry=0),
            attempted=0,retryAt=0,failures=0,serverRetryAt=0)
        val target=file(id)
        require(!target.exists())
        try {
            val economy = saver()
            val forceVod = stored.settings.contentOverride == PlaylistContentKind.VOD
            create(target).use {db->
                markCompact(db,economy,forceVod)
                db.beginTransaction()
                try {
                    var active=0;var archived=0
                    db.compileStatement("INSERT INTO records(id,payload,name,number,logo,kind,groups_json,position,active,seen,identity1,identity2,identity3,content) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use {insert->
                        while(true) {
                            check()
                            val row=BackupIO.line(input) ?: break
                            val key=row.getString("id");require(BackupIO.validChannel(key))
                            val seen=row.getLong("seen");require(seen>=0)
                            val enabled=row.getBoolean("active")
                            if(enabled)active++ else archived++
                            require(active<=PersonalM3uParser.MAX_ENTRIES && archived<=MAX_ARCHIVED)
                            val entry=decodeEntry(row.getJSONObject("entry"),stored.descriptor)
                            require(entry.name.isNotBlank() && entry.position in 0..PersonalM3uParser.MAX_ENTRIES)
                            require(entry.metadata.contentKind!=PlaylistContentKind.PLAYLIST)
                            // A revoked HTTP consent remains revoked, without losing its cached records.
                            PersonalPlaybackConfig.validate(entry,true,stored.settings)
                            record(key);bindEntry(insert,entry,key,seen,enabled,economy,forceVod);indexEntryGuide(db,entry,insert.executeInsert())
                            if((active+archived)%256==0)checkSpace(8L*1024*1024)
                        }
                    }
                    require(active==stored.source.count)
                    PlaylistCatalogIndex.populate(db)
                    LiveCatalogIndex.populate(db,check,stored.settings.contentOverride)
                    VideoCatalogIndex.recordAdded(db,false,stored.source.updated)
                    writeMetadata(db,stored);db.setTransactionSuccessful()
                }finally {db.endTransaction()}
            }
            return BackupPlaylist(target,read(id,check) ?: stored)
        }catch(error:Exception){target.delete();File(target.path+"-journal").delete();throw error}
    }
    fun backupReferences(stored:PlaylistStored,ids:Set<String>):Map<String,BackupReference> {
        if(ids.isEmpty())return emptyMap()
        return readDb(file(stored.source.id)).use {db->buildMap {
            ids.toList().chunked(400).forEach {batch->
                val placeholders=batch.joinToString(","){"?"}
                db.rawQuery("SELECT id,kind,content FROM records WHERE id IN ($placeholders)",batch.toTypedArray()).use {c->
                    while(c.moveToNext())put(c.getString(0),BackupReference(stored.source.id,MediaKind.valueOf(c.getString(1)),
                        stored.settings.contentOverride ?: PlaylistContentKind.valueOf(c.getString(2))))
                }
            }
        }}
    }
    fun backupOverlaps(candidate:File,current:String):Boolean = readDb(candidate).use {db->
        db.execSQL("ATTACH DATABASE ? AS existing",arrayOf(file(current).path))
        db.rawQuery("SELECT 1 FROM records n JOIN existing.records p ON p.id=n.id LIMIT 1",null).use {it.moveToFirst()}
    }
    fun changeBackupMetadata(path:File,stored:PlaylistStored)=writeDb(path).use {writeMetadata(it,stored)}

    internal fun writeDb(file: File): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(file, null).apply {
        disableWriteAheadLogging(); setMaximumSize(MAX_DATABASE)
        execSQL("PRAGMA temp_store=FILE")
    }
    private fun readDb(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)

    // Keep an empty index too. Its presence proves that a feed-free playlist needs no payload scan.
    private fun indexEntryGuide(db:SQLiteDatabase,entry:PlaylistEntry,row:Long) {
        if ("url-tvg" in entry.metadata.attributes || "x-tvg-url" in entry.metadata.attributes)
            db.execSQL("INSERT INTO entry_guides VALUES(?)",arrayOf(row))
    }
    private fun bindEntry(statement: android.database.sqlite.SQLiteStatement, entry: PlaylistEntry, id: String, seen: Long, active: Boolean? = null,
                          economy:Boolean=false, forceVod:Boolean=false) {
        statement.clearBindings()
        statement.bindString(1,id)
        PlaylistPayload.bind(statement,2,encodeEntry(entry).toString(),forceVod || entry.metadata.contentKind==PlaylistContentKind.VOD,economy)
        statement.bindString(3,entry.name)
        val number=entry.number
        if (number == null) statement.bindNull(4) else statement.bindLong(4,number.toLong())
        statement.bindString(5,entry.logo); statement.bindString(6,entry.kind.name); statement.bindString(7,JSONArray(entry.groups).toString())
        statement.bindLong(8,entry.position.toLong())
        val offset = if (active == null) 9 else 11
        if (active != null) { statement.bindLong(9,if (active) 1 else 0); statement.bindLong(10,seen) }
        PlaylistIdentity.keys(entry).forEachIndexed { i,value ->
            if (value == null) statement.bindNull(offset+i) else statement.bindString(offset+i,hash(value))
        }
        statement.bindString(offset+3,entry.metadata.contentKind.name)
    }
    private fun hash(value: String): String = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()), android.util.Base64.NO_WRAP)
    private fun encodeEntry(e: PlaylistEntry) = JSONObject().put("name",e.name).put("url",e.url).put("tvgId",e.tvgId).put("logo",e.logo)
        .put("number",e.number).put("groups",JSONArray(e.groups)).put("kind",e.kind.name).put("headers",JSONObject(e.headers))
        .put("localplay",e.localplay?.name).put("mime",e.mimeType).put("position",e.position).put("properties",JSONObject(e.properties))
        .put("metadata",JSONObject().put("attributes",JSONObject(e.metadata.attributes)).put("duration",e.metadata.duration)
            .put("document",e.metadata.document).put("seekable",e.metadata.seekable).put("content",e.metadata.contentKind.name)
            .put("vodMarker",e.metadata.vodMarker.name).put("classificationReason",e.metadata.classificationReason?.name)
            .put("classificationVersion",e.metadata.classificationVersion).put("legacyVod",e.metadata.legacyVod))
    internal fun decodeEntry(root: JSONObject, descriptor: PlaylistDescriptor = PlaylistDescriptor()): PlaylistEntry {
        fun map(name: String): Map<String,String> = root.optJSONObject(name)?.let { obj ->
            require(obj.length() <= 32)
            obj.keys().asSequence().associateWith { obj.getString(it) }
        }.orEmpty()
        val m = root.optJSONObject("metadata") ?: JSONObject()
        val document = m.optString("document", "root")
        return PlaylistEntry(root.getString("name").take(300),root.getString("url"),root.optString("tvgId").take(300),root.optString("logo").take(8192),
            root.optInt("number").takeIf { it in 1..999_999 },groups(root.getJSONArray("groups")),MediaKind.valueOf(root.getString("kind")),
            map("headers"),optional(root,"mime"),root.getInt("position"),map("properties"),
            PlaylistMetadata(readAttributes(m.optJSONObject("attributes")),descriptor.documents[document].orEmpty(),
                if (m.isNull("duration")) null else m.getDouble("duration"),document,
                if (m.isNull("seekable")) null else m.getBoolean("seekable"), PlaylistContentKind.valueOf(m.optString("content", "LIVE")),descriptor.bases[document],
                PlaylistVodMarker.valueOf(m.optString("vodMarker","NONE")),optional(m,"classificationReason")?.let(PlaylistClassificationReason::valueOf),
                m.optInt("classificationVersion"),m.optBoolean("legacyVod")),optional(root,"localplay")?.let(it.lumetv.core.PlaylistLocalplay::valueOf))
    }
    private fun groups(array: JSONArray): List<String> = (0 until minOf(array.length(),20)).map { array.getString(it).take(100) }
    private fun optional(obj: JSONObject, key: String) = obj.optString(key).takeIf { it.isNotBlank() && it != "null" }
    private fun writeMetadata(db: SQLiteDatabase, stored: PlaylistStored) {
        db.execSQL("INSERT OR REPLACE INTO metadata(key,value) VALUES('source',?)",arrayOf(metadata(stored).toString()))
    }
    private fun metadata(stored:PlaylistStored):JSONObject {
        val s=stored.source
        val value=JSONObject().put("version",4).put("id",s.id).put("name",s.name).put("location",s.location.name).put("enabled",s.enabled)
            .put("count",s.count).put("updated",s.updated).put("checked",s.checked).put("revision",s.revision).put("kind",s.defaultKind.name)
            .put("allowHttp",s.allowHttp).put("error",s.error).put("address",stored.address).put("etag",stored.etag).put("modified",stored.modified)
            .put("attempted",stored.attempted).put("retryAt",stored.retryAt).put("failures",stored.failures).put("serverRetryAt",stored.serverRetryAt)
            .put("complete",s.metadataComplete).put("importVersion",stored.importVersion).put("settings",stored.settings.json())
            .put("classificationVersion",stored.classificationVersion).put("classificationNeedsRefresh",stored.classificationNeedsRefresh).put("classificationConflicts",stored.classificationConflicts)
            .put("documents",JSONObject().apply { stored.descriptor.documents.forEach { (id, attrs) -> put(id,JSONObject(attrs)) } })
            .put("bases",JSONObject(stored.descriptor.bases))
            .put("report",stored.report?.let(::encodeReport))
        return value
    }
    /** Use the source policy from the same database as the export or import preview. */
    internal fun liveRecordFilter(db: SQLiteDatabase): String {
        val override = db.rawQuery("SELECT value FROM metadata WHERE key='source'", null).use {
            check(it.moveToFirst())
            decodeMetadata(JSONObject(it.getString(0))).settings.contentOverride
        }
        return when (override) {
            PlaylistContentKind.LIVE -> "kind='TV'"
            PlaylistContentKind.VOD -> "0"
            else -> "kind='TV' AND +content='LIVE'"
        }
    }

    private fun decodeMetadata(root: JSONObject): PlaylistStored {
        require(root.getInt("version") in 2..4)
        val id=root.getString("id");require(validId(id))
        val source=PersonalPlaylistSource(id,root.getString("name"),PlaylistLocation.valueOf(root.getString("location")),root.getBoolean("enabled"),
            root.getInt("count"),root.getLong("updated"),root.getLong("checked"),root.getLong("revision"),MediaKind.valueOf(root.getString("kind")),
            root.optString("error"),allowHttp=root.optBoolean("allowHttp"),metadataComplete=root.optBoolean("complete",false) && root.optInt("importVersion")>=PersonalM3uParser.VERSION)
        return PlaylistStored(source,root.optString("address"),optional(root,"etag"),optional(root,"modified"),root.optLong("attempted"),root.optLong("retryAt"),root.optInt("failures"),root.optLong("serverRetryAt"),
            PlaylistSettings.read(root.optJSONObject("settings")),readDescriptor(root.optJSONObject("documents"),root.optJSONObject("bases")),root.optJSONObject("report")?.let(::decodeReport),
            root.optInt("classificationVersion"),root.optBoolean("classificationNeedsRefresh"),root.optInt("classificationConflicts"),root.optInt("importVersion"))
    }

    private fun readAttributes(value: JSONObject?): Map<String,String> {
        if (value == null) return emptyMap()
        require(value.length() <= 64)
        return value.keys().asSequence().associateWith { value.getString(it).also { text -> require(text.length <= PersonalM3uParser.MAX_LINE) } }
    }
    private fun readDescriptor(value: JSONObject?,bases:JSONObject?=null): PlaylistDescriptor {
        if (value == null) return PlaylistDescriptor()
        require(value.length() <= 16)
        require((bases?.length() ?: 0)<=16)
        return PlaylistDescriptor(value.keys().asSequence().associateWith { readAttributes(value.getJSONObject(it)) },
            bases?.keys()?.asSequence()?.associateWith {bases.getString(it)}.orEmpty())
    }
    private fun encodeReport(r: PlaylistPreview) = JSONObject().put("count",r.count).put("sample",JSONArray(r.sample)).put("excluded",r.excluded)
        .put("duplicates",r.duplicates).put("warnings",JSONArray(r.warnings)).put("http",r.httpEntries).put("drm",r.drmEntries)
        .put("diagnostics",JSONArray().apply { r.diagnostics.forEach { put(JSONObject().put("code",it.code.name).put("line",it.line).put("entry",it.entry).put("excluded",it.excluded).put("document",it.document).put("reason",it.reason).put("channel",it.channel).put("property",it.property)) } })
        .put("counts",JSONObject().apply { r.diagnosticCounts.forEach { (code,n) -> put(code.name,n) } })
    private fun decodeReport(r: JSONObject): PlaylistPreview {
        fun strings(name:String,max:Int) = r.optJSONArray(name)?.let { a -> require(a.length()<=max); (0 until a.length()).map { a.getString(it).take(500) } }.orEmpty()
        val d = r.optJSONArray("diagnostics") ?: JSONArray(); require(d.length()<=20)
        val counts=r.optJSONObject("counts") ?: JSONObject();require(counts.length()<=PlaylistDiagnosticCode.entries.size)
        return PlaylistPreview(r.getInt("count"),strings("sample",5),r.getInt("excluded"),r.getInt("duplicates"),strings("warnings",20),r.getInt("http"),r.getInt("drm"),
            (0 until d.length()).map { i -> d.getJSONObject(i).let { PlaylistDiagnostic(PlaylistDiagnosticCode.valueOf(it.getString("code")),it.getInt("line"),it.getInt("entry"),it.getBoolean("excluded"),it.optString("document","root").take(64),optional(it,"reason")?.take(300),it.optString("channel").take(100),optional(it,"property")?.take(100)) } },
            counts.keys().asSequence().associate { PlaylistDiagnosticCode.valueOf(it) to counts.getInt(it) })
    }
    internal fun checkSpace(reserve:Long) {
        val free=directory.usableSpace
        if(free>0 && free<reserve)throw IOException("Spazio insufficiente per verificare la lista. La copia salvata resta disponibile. Libera spazio e riprova.")
    }

    private fun upgradeContent(stored:PlaylistStored) = writeDb(file(stored.source.id)).use {db->
        val exists=db.rawQuery("PRAGMA table_info(records)",null).use {c->var found=false;while(c.moveToNext())if(c.getString(1)=="content")found=true;found}
        db.beginTransaction()
        try {
            if(!exists) {
                db.execSQL("ALTER TABLE records ADD COLUMN content TEXT NOT NULL DEFAULT 'LIVE'")
                db.compileStatement("UPDATE records SET content=? WHERE rowid=?").use {update->
                    db.rawQuery("SELECT rowid,payload FROM records",null).use {c->while(c.moveToNext()) {
                        val kind=JSONObject(PlaylistPayload.read(c,1)).optJSONObject("metadata")?.optString("content","LIVE") ?: "LIVE"
                        update.bindString(1,PlaylistContentKind.valueOf(kind).name);update.bindLong(2,c.getLong(0));update.executeUpdateDelete()
                    }}
                }
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS content_position ON records(active,content,position)")
            writeMetadata(db,stored);db.setTransactionSuccessful()
        } finally {db.endTransaction()}
    }

    fun guideCandidates(stored:PlaylistStored,maxCandidates:Int=100_000,check:()->Unit={}):List<GuideCandidate> {
        val index=LiveGuideIndex(this,stored)
        index.prepare(check)
        return buildList {
            index.visit(check) { candidate ->
                if(size>=maxCandidates)throw SourceException("La guida richiede una lettura a lotti oltre 100.000 dirette.")
                add(candidate)
                true
            }
        }
    }
    fun library(id:String,override:PlaylistContentKind?,query:String,group:String?,offset:Int,limit:Int):Pair<List<String>,Int> = readDb(file(id)).use {db->
        if(override==PlaylistContentKind.LIVE)return@use emptyList<String>() to 0
        val where=StringBuilder("active=1"+if(override==PlaylistContentKind.VOD)"" else " AND content='VOD'")
        val args=mutableListOf<String>()
        fun pattern(value:String)="%"+value.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%"
        if(query.isNotBlank()){where.append(" AND name LIKE ? ESCAPE '\\'");args+=pattern(query.take(300))}
        if(!group.isNullOrBlank()){where.append(" AND groups_json LIKE ? ESCAPE '\\'");args+=pattern(org.json.JSONArray(listOf(group)).toString().removePrefix("[").removeSuffix("]"))}
        val count=db.rawQuery("SELECT COUNT(*) FROM records WHERE $where",args.toTypedArray()).use {it.moveToFirst();it.getInt(0)}
        val ids=db.rawQuery("SELECT id FROM records WHERE $where ORDER BY position,id LIMIT ? OFFSET ?",(args+listOf(limit.coerceIn(1,50).toString(),offset.coerceAtLeast(0).toString())).toTypedArray()).use {c->buildList {while(c.moveToNext())add(c.getString(0))}}
        ids to count
    }
}
