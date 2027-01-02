package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.CancellationSignal
import it.lumetv.core.VodMediaType
import it.lumetv.core.VodTitleCandidate
import org.json.JSONArray
import org.json.JSONObject

internal data class VideoLookup(val source:String,val key:String,val epoch:Long,val query:it.lumetv.core.VodLookupQuery,
    val explicitPoster:Boolean=false,val explicitBackdrop:Boolean=false) {
    override fun toString()="VideoLookup(type=${query.type})"
}
internal data class VideoStoredMatch(val id:Int?,val candidates:List<VodTitleCandidate>,val manual:Boolean,
    val excluded:Boolean,val expires:Long)
internal data class VideoStoredMetadata(val value:TmdbMetadata,val expires:Long)
internal data class VideoFactRow(val fact:VideoCatalogFact,val fingerprint:String,val rowId:Long,val updated:Long)

/** Independent of playlist databases, which are atomically replaced by imports. */
internal class VideoMetadataStore(context:Context):SQLiteOpenHelper(context,"video-metadata.sqlite",null,2) {
    private val app=context.applicationContext
    @Volatile var eviction=0L
        private set
    private var limit=0L

    override fun onConfigure(db:SQLiteDatabase){
        limit=VideoStorageProfile.effective(app).bytes
        db.setMaximumSize(limit)
    }

    override fun onOpen(db:SQLiteDatabase){
        if(!db.isReadOnly && app.getDatabasePath("video-metadata.sqlite").length()>limit)
            makeRoom(db,compact=true)
    }

    /**
     * A count alone does not bound large plot, credits and recommendation payloads.
     * Reserve headroom before inserting so a full database keeps accepting new movies.
     * Never delete a manual association or an explicit exclusion to make space.
     */
    private fun makeRoom(db:SQLiteDatabase,reserve:Long=256*1024L,compact:Boolean=false):Boolean {
        val requested=VideoStorageProfile.effective(app).bytes
        val changed=requested!=limit
        if(changed)limit=requested
        val page=db.pageSize
        fun pages(key:String)=db.rawQuery("PRAGMA $key",null).use {it.moveToFirst();it.getLong(0)}
        fun used()=(pages("page_count")-pages("freelist_count"))*page
        if(used()>limit-reserve) {
            val target=limit-maxOf(reserve,limit/10)
            // Bound rollback files too. Each short transaction can finish independently.
            while(used()>target) {
                if(!evictBatch(db)) {
                    db.execSQL("UPDATE matches SET candidates='[]' WHERE manual=1 AND candidates<>'[]'")
                    break
                }
                eviction++
            }
        }
        // VACUUM is for explicit maintenance or reducing an old allowance only.
        // Defer it when the temporary file would crowd out the user's own data.
        var reclaimed=true
        val fileSize=pages("page_count")*page
        if((compact || changed) && (fileSize>limit || fileSize-used()>=page*8)) {
            if(app.filesDir.usableSpace>fileSize*2+1024*1024)db.execSQL("VACUUM")
            else reclaimed=false
        }
        if(changed || compact)db.setMaximumSize(limit)
        return reclaimed
    }

    private fun evictBatch(db:SQLiteDatabase):Boolean {
        val removed=db.delete("details","rowid IN (SELECT rowid FROM details ORDER BY updated LIMIT 64)",null)
        val matches=db.delete("matches","rowid IN (SELECT rowid FROM matches WHERE manual=0 ORDER BY updated LIMIT 64)",null)
        return removed+matches>0
    }

    @Synchronized fun applyStorageLimit():Boolean=makeRoom(writableDatabase,compact=true)

    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE matches(source TEXT NOT NULL,local_key TEXT NOT NULL,fingerprint TEXT NOT NULL,kind TEXT NOT NULL,tmdb_id INTEGER,manual INTEGER NOT NULL,excluded INTEGER NOT NULL,candidates TEXT NOT NULL,expires INTEGER NOT NULL,updated INTEGER NOT NULL,PRIMARY KEY(source,local_key))")
        db.execSQL("CREATE TABLE details(kind TEXT NOT NULL,tmdb_id INTEGER NOT NULL,language TEXT NOT NULL,payload TEXT NOT NULL,expires INTEGER NOT NULL,updated INTEGER NOT NULL,catalog TEXT,PRIMARY KEY(kind,tmdb_id,language))")
        db.execSQL("CREATE INDEX matches_updated ON matches(manual,updated)")
        db.execSQL("CREATE INDEX details_updated ON details(updated)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        // Existing details remain readable offline. Never rewrite a whole library at startup.
        if(oldVersion<2)db.execSQL("ALTER TABLE details ADD COLUMN catalog TEXT")
    }

    @Synchronized fun onlineFingerprints(): Set<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT fingerprint FROM matches WHERE source='@online-tmdb' AND tmdb_id IS NOT NULL AND excluded=0",
        null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    @Synchronized fun match(input:VideoLookup):VideoStoredMatch?=readableDatabase.rawQuery(
        "SELECT tmdb_id,candidates,manual,excluded,expires FROM matches WHERE source=? AND local_key=? AND fingerprint=? AND kind=?",
        arrayOf(input.source,input.key,input.query.fingerprint,input.query.type.name)).use {c->
        if(!c.moveToFirst())null else VideoStoredMatch(if(c.isNull(0))null else c.getInt(0),
            TmdbClient.candidates(JSONArray(c.getString(1)),input.query.type),c.getInt(2)!=0,c.getInt(3)!=0,c.getLong(4))
    }
    @Synchronized fun details(type:VodMediaType,id:Int):VideoStoredMetadata?=readableDatabase.rawQuery(
        "SELECT payload,expires FROM details WHERE kind=? AND tmdb_id=? AND language='it-IT'",arrayOf(type.name,id.toString())).use {c->
        if(!c.moveToFirst())null else VideoStoredMetadata(decode(JSONObject(c.getString(0))),c.getLong(1))
    }
    /** A single local join, never an online lookup for each catalog entry. */
    fun catalogFacts(source:String):List<VideoCatalogFact> = associated(source).values.map {it.fact}
    @Synchronized fun associated(source:String,previous:Map<String,VideoFactRow> = emptyMap(),
                                signal:CancellationSignal?=null):Map<String,VideoFactRow> =
        readableDatabase.rawQuery(
        """SELECT m.local_key,d.rowid,d.updated,m.fingerprint,d.kind,d.tmdb_id,COALESCE(d.catalog,d.payload)
           FROM matches m JOIN details d
           ON d.tmdb_id=m.tmdb_id AND d.kind=m.kind AND d.language='it-IT'
           WHERE m.source=? AND m.excluded=0""",arrayOf(source),signal).use {cursor->
        buildMap {
            while(cursor.moveToNext()) {
                signal?.throwIfCanceled()
                val key=cursor.getString(0)
                val row=cursor.getLong(1)
                val updated=cursor.getLong(2)
                val fingerprint=cursor.getString(3)
                val kind=cursor.getString(4)
                val id=cursor.getInt(5)
                val old=previous[key]
                if(old!=null && old.rowId==row && old.updated==updated && old.fingerprint==fingerprint &&
                    old.fact.tmdbId==id && old.fact.type==kind) {
                    put(key,old)
                    continue
                }
                val fact=runCatching {readFact(key,kind,id,JSONObject(cursor.getString(6)))}.getOrNull() ?: continue
                put(key,VideoFactRow(fact,fingerprint,row,updated))
            }
        }
    }
    /** A manual selection can point to an existing detail even before it has an online match row. */
    @Synchronized fun selectedFacts(ids: Set<Int>): Map<Pair<String, Int>, VideoCatalogFact> = buildMap {
        for (batch in ids.chunked(512)) {
            val slots = batch.joinToString(",") { "?" }
            readableDatabase.rawQuery("""SELECT kind,tmdb_id,COALESCE(catalog,payload) FROM details
                WHERE language='it-IT' AND tmdb_id IN ($slots)""",
                batch.map(Int::toString).toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    val kind = c.getString(0)
                    val id = c.getInt(1)
                    val fact = runCatching { readFact("details/$kind/$id", kind, id, JSONObject(c.getString(2))) }
                        .getOrNull() ?: continue
                    put(kind to id, fact)
                }
            }
        }
    }

    @Synchronized fun save(input:VideoLookup,match:VideoStoredMatch,metadata:TmdbMetadata?,now:Long,valid:()->Boolean) {
        if(!valid())return
        val db=writableDatabase
        makeRoom(db)
        db.beginTransaction()
        try {
            if(match.manual) {
                val count=db.rawQuery("SELECT COUNT(*) FROM matches WHERE manual=1 AND NOT(source=? AND local_key=?)",arrayOf(input.source,input.key)).use {it.moveToFirst();it.getInt(0)}
                require(count<5000){"Troppe associazioni salvate"}
            }
            db.execSQL("INSERT OR REPLACE INTO matches VALUES(?,?,?,?,?,?,?,?,?,?)",arrayOf<Any?>(input.source,input.key,input.query.fingerprint,
                input.query.type.name,match.id,if(match.manual)1 else 0,if(match.excluded)1 else 0,candidatesJson(match.candidates).toString(),match.expires,now))
            if(metadata!=null) {
                val ttl=if(metadata.overview.isBlank())DAY else if(metadata.inProduction)7L*DAY else 30L*DAY
                db.execSQL("INSERT OR REPLACE INTO details VALUES(?,?,?,?,?,?,?)",arrayOf<Any?>(metadata.type.name,metadata.id,"it-IT",
                    encode(metadata).toString(),now+ttl,now,catalog(metadata).toString()))
            }
            db.execSQL("DELETE FROM matches WHERE manual=0 AND rowid IN (SELECT rowid FROM matches WHERE manual=0 ORDER BY updated DESC LIMIT -1 OFFSET 5000)")
            db.execSQL("DELETE FROM details WHERE rowid IN (SELECT rowid FROM details ORDER BY updated DESC LIMIT -1 OFFSET 5000)")
            if(valid())db.setTransactionSuccessful()
        }finally {db.endTransaction()}
    }
    @Synchronized fun removeSource(source:String) {
        writableDatabase.execSQL("DELETE FROM matches WHERE source=?",arrayOf(source));prune()
    }
    private fun prune(){writableDatabase.execSQL("DELETE FROM details WHERE NOT EXISTS(SELECT 1 FROM matches m WHERE m.kind=details.kind AND m.tmdb_id=details.tmdb_id)")}
    @Synchronized fun clear():Boolean {
        val db=writableDatabase
        while(evictBatch(db)) eviction++
        db.execSQL("UPDATE matches SET candidates='[]' WHERE manual=1 AND candidates<>'[]'")
        return makeRoom(db,compact=true)
    }

    @Synchronized fun manualChoices():JSONArray=JSONArray().also {out->
        readableDatabase.rawQuery("SELECT source,local_key,fingerprint,kind,tmdb_id,excluded FROM matches WHERE manual=1 LIMIT 5000",null).use {c->while(c.moveToNext()) {
            out.put(JSONObject().put("source",c.getString(0)).put("key",c.getString(1)).put("fingerprint",c.getString(2))
                .put("type",c.getString(3)).put("id",if(c.isNull(4))JSONObject.NULL else c.getInt(4)).put("excluded",c.getInt(5)!=0))
        }}
    }
    fun restoreChoices(values:JSONArray,sources:Set<String>)=restoreWithChoices(values,sources){Unit}
    @Synchronized fun <T> restoreWithChoices(values:JSONArray,sources:Set<String>,commit:()->T):T {
        validateChoices(values,sources)
        val db=writableDatabase
        if(values.length()>0)makeRoom(db,reserve=values.length()*768L)
        db.beginTransaction()
        try {for(i in 0 until values.length()) {
            val row=values.getJSONObject(i)
            db.execSQL("INSERT OR IGNORE INTO matches VALUES(?,?,?,?,?,1,?,'[]',?,?)",arrayOf<Any?>(row.getString("source"),row.getString("key"),row.getString("fingerprint"),row.getString("type"),
                if(row.isNull("id"))null else row.getInt("id"),if(row.getBoolean("excluded"))1 else 0,Long.MAX_VALUE,System.currentTimeMillis()))
        }
            require(db.rawQuery("SELECT COUNT(*) FROM matches WHERE manual=1",null).use {it.moveToFirst();it.getInt(0)}<=5000)
            val result=commit();db.setTransactionSuccessful();return result
        }finally {db.endTransaction()}
    }
    companion object {
        const val DAY=86_400_000L
        /** Omit synopsis, trailers, artwork, characters and recommendations from local filtering. */
        private fun catalog(value:TmdbMetadata)=JSONObject().put("year",value.year)
            .put("runtime",value.runtimeMinutes).put("rating",value.rating).put("popularity",value.popularity)
            .put("collectionId",value.collectionId).put("genres",JSONArray(value.genres))
            .put("cast",JSONArray(value.cast)).put("directors",JSONArray(value.directors))
            .put("ids",JSONArray(value.people.mapNotNull {it.id}.distinct()))
        private fun readFact(key:String,kind:String,id:Int,value:JSONObject):VideoCatalogFact {
            fun strings(name:String):List<String> {
                val array=value.optJSONArray(name) ?: return emptyList()
                return (0 until minOf(array.length(),20)).map {array.getString(it).take(120)}
            }
            val ids=value.optJSONArray("ids") ?: value.optJSONArray("people")
            return VideoCatalogFact(key=key,type=kind,tmdbId=id,
                year=value.optInt("year").takeIf {it>0},
                duration=value.optInt("runtime").coerceIn(0,1440)*60_000L,
                rating=value.optDouble("rating").takeIf {it in 0.0..10.0},
                popularity=value.optDouble("popularity").takeIf {it.isFinite() && it>=0},
                collectionId=value.optInt("collectionId").takeIf {it>0},
                genres=strings("genres"),people=(strings("directors")+strings("cast")).distinct(),
                peopleIds=if(ids==null)emptyList() else (0 until minOf(ids.length(),18)).mapNotNull {i->
                    (ids.optJSONObject(i)?.optInt("id") ?: ids.optInt(i)).takeIf {it>0}
                }.distinct())
        }
        internal fun candidatesJson(values:List<VodTitleCandidate>)=JSONArray().apply {values.take(20).forEach {candidate->put(JSONObject()
            .put("id",candidate.id).put("title",candidate.title).put("name",candidate.title)
            .put("original_title",candidate.originalTitle).put("original_name",candidate.originalTitle)
            .put("release_date",candidate.year?.toString().orEmpty()).put("first_air_date",candidate.year?.toString().orEmpty()))}}
        internal fun validateChoices(values:JSONArray,sources:Set<String>) {
            require(values.length()<=5000);val seen=hashSetOf<String>()
            for(i in 0 until values.length()) {
                val row=values.getJSONObject(i);val source=row.getString("source");val key=row.getString("key")
                require(source in sources && source.length<=100 && key.matches(Regex("[is]:[A-Za-z0-9_-]{1,160}")))
                require(row.getString("fingerprint").matches(Regex("[a-f0-9]{64}")))
                VodMediaType.valueOf(row.getString("type"))
                require(row.get("excluded") is Boolean && (row.getBoolean("excluded") && row.isNull("id") || !row.getBoolean("excluded") && row.getInt("id")>0))
                require(seen.add("$source|$key"))
            }
        }
        private fun encode(value:TmdbMetadata)=JSONObject().put("id",value.id).put("type",value.type.name).put("title",value.title)
            .put("year",value.year ?: JSONObject.NULL).put("overview",value.overview).put("overviewLanguage",value.overviewLanguage)
            .put("genres",JSONArray(value.genres)).put("cast",JSONArray(value.cast)).put("directors",JSONArray(value.directors))
            .put("runtime",value.runtimeMinutes).put("poster",value.posterPath).put("backdrop",value.backdropPath).put("inProduction",value.inProduction)
            .put("trailers",TmdbTrailers.encode(value.trailers)).put("trailersLoaded",value.trailersLoaded)
            .put("people",JSONArray().apply {value.people.take(18).forEach {person->
                put(JSONObject().put("id",person.id).put("name",person.name).put("role",person.role).put("photo",person.photo))
            }})
            .put("rating",value.rating).put("votes",value.votes).put("popularity",value.popularity)
            .put("collectionId",value.collectionId).put("collectionName",value.collectionName)
            .put("relatedIds",JSONArray(value.relatedIds.take(30))).put("discoveryLoaded",value.discoveryLoaded)
        private fun decode(value:JSONObject):TmdbMetadata {
            fun strings(key:String)=value.getJSONArray(key).let {a->(0 until minOf(a.length(),20)).map {a.getString(it).take(120)}}
            val people=value.optJSONArray("people")?.let {a->
                (0 until minOf(a.length(),18)).mapNotNull {index->
                    val person=a.optJSONObject(index) ?: return@mapNotNull null
                    TmdbPerson(person.optInt("id").takeIf {it>0},person.optString("name").take(120),
                        person.optString("role").take(100),person.optString("photo").take(160))
                }
            }.orEmpty()
            val related=value.optJSONArray("relatedIds")?.let {a->
                (0 until minOf(a.length(),30)).mapNotNull {a.optInt(it).takeIf {id->id>0}}
            }.orEmpty()
            return TmdbMetadata(value.getInt("id"),VodMediaType.valueOf(value.getString("type")),value.getString("title").take(300),
                if(value.isNull("year"))null else value.getInt("year"),value.getString("overview").take(4000),value.getString("overviewLanguage"),
                strings("genres"),strings("cast"),strings("directors"),value.getInt("runtime"),value.getString("poster"),value.getString("backdrop"),value.getBoolean("inProduction"),
                TmdbTrailers.parse(value.optJSONArray("trailers")),value.optBoolean("trailersLoaded",false),
                people,value.optDouble("rating").takeIf {it in 0.0..10.0},value.optInt("votes"),
                value.optDouble("popularity").takeIf {it.isFinite() && it>=0},value.optInt("collectionId").takeIf {it>0},
                value.optString("collectionName").take(150),related,value.optBoolean("discoveryLoaded",false))
        }
    }
}
