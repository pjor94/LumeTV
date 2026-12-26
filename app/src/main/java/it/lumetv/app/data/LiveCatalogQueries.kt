package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.Channel
import it.lumetv.core.PlaylistContentKind
import java.io.File

/**
 * Keep order, lookup, zapping and focus restoration on the same SQL path. Only the requested
 * page joins back to records. Large skips never materialise intermediate Channel objects.
 */
internal class LiveCatalogQueries(private val store:PersonalPlaylistStore,cache:File,private val edits:LiveEdits) {
    private val sorting=LiveSortIndex(File(cache,"live-sorting"))
    private val PersonalCatalogQuery.standard get()=order==LiveOrder.ORIGINAL && text.isBlank() &&
        quality==null && market==null && variantKey==null && number==null
    private val legacy=LiveCatalogIndex.Legacy(File(cache,"live-catalog"))
    private data class Key(val epoch:Long,val query:PersonalCatalogQuery)
    private data class Anchor(val position:Int,val key:String="")
    private val counts=object:LinkedHashMap<Key,Int>(32,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Key,Int>?)=size>48
    }
    private val anchors=object:LinkedHashMap<Key,Anchor>(32,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Key,Anchor>?)=size>48
    }
    fun remove(id:String) {
        synchronized(counts){counts.keys.removeAll {it.query.source==id}}
        synchronized(anchors){anchors.keys.removeAll {it.query.source==id}}
        legacy.remove(id)
        sorting.remove(id)
    }

    private fun <T> read(stored:PlaylistStored,signal:CancellationSignal,original:(()->T)?=null,
                                search:String="",onLegacy:()->Unit={},
                                action:(SQLiteDatabase)->T):T =
        SQLiteDatabase.openDatabase(store.file(stored.source.id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            signal.throwIfCanceled()
            db.execSQL("PRAGMA temp_store=FILE")
            if(!legacy.available(db,stored)) {
                if(original!=null)return original()
                if(search.isNotBlank())onLegacy()
                if(search.isBlank() || !legacy.matches(db,stored,search,signal))legacy.attach(db,stored,signal)
            }
            action(db)
        }

    fun prepare(stored:PlaylistStored,signal:CancellationSignal) {
        read(stored,signal){ Unit }
    }

    internal fun attachGuideFilters(db:SQLiteDatabase,stored:PlaylistStored,signal:CancellationSignal) {
        if(!legacy.available(db,stored))legacy.attach(db,stored,signal)
        sorting.attach(db,stored,signal,false)
    }

    fun page(stored:PlaylistStored,q:PersonalCatalogQuery,epoch:Long,signal:CancellationSignal,
             onLegacy:()->Unit):PersonalLibraryPage {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return PersonalLibraryPage(emptyList(),0)
        val (raw,state)=edits.snapshot(stored.source.id)
        val plain=q.standard && state==LiveLayout.EMPTY
        val seekable=q.text.isBlank() && q.number==null && q.order in setOf(LiveOrder.ORIGINAL,LiveOrder.CUSTOM,
            LiveOrder.NUMBER,LiveOrder.AZ,LiveOrder.ZA,LiveOrder.QUALITY,LiveOrder.NEWEST)
        val legacyText=if(q.standard || state!=LiveLayout.EMPTY || q.variantKey!=null || q.quality!=null || q.market!=null ||
                q.order in setOf(LiveOrder.AZ,LiveOrder.ZA,LiveOrder.QUALITY))"" else q.text
        return read(stored,signal,if(plain)({store.catalog(stored,q).also {if(it.total>0)onLegacy()}}) else null,legacyText,onLegacy) {db->
            val listing=Listing(db,stored,q,signal,state,sorting)
            val limit=q.limit.coerceIn(1,200)
            val offset=q.offset.coerceAtLeast(0)
            // The complete search renders a small slice and a "more" button. Avoid scanning all
            // titles before showing the first five. Never cache a lower bound as an exact count.
            if(q.boundedSearch && q.source!=null && q.text.isNotBlank()) {
                val rows=listing.page(offset,limit,null)
                val total=if(rows.isEmpty() && offset>0)listing.total() else offset+rows.size
                return@read PersonalLibraryPage(rows,total)
            }
            val cacheable=q.ids==null && q.excluded.size<=1000 && raw.length<=16384 && q.popular.size<=1000
            val key=if(cacheable)Key(epoch,q.copy(source=stored.source.id,limit=0,offset=0,editsKey=raw)) else null
            val total=key?.let {synchronized(counts){counts[it]}} ?: listing.total().also {n->
                if(key!=null)synchronized(counts){counts[key]=n}
            }
            if(offset>=total)return@read PersonalLibraryPage(emptyList(),total)
            val seek=key?.takeIf {seekable}
            val anchor=if(seek!=null && offset>0)synchronized(anchors){anchors[Key(epoch,seek.query.copy(offset=offset))]} else null
            val rows=listing.page(offset,limit,anchor)
            if(seek!=null && rows.isNotEmpty()) {
                listing.pageEnd(rows)?.let {last->
                    synchronized(anchors){anchors[Key(epoch,seek.query.copy(offset=offset+rows.size))]=last}
                }
            }
            PersonalLibraryPage(rows,total)
        }
    }

    fun next(stored:PlaylistStored,current:Channel,q:PersonalCatalogQuery,direction:Int,signal:CancellationSignal):Channel? {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return null
        // This fast path also works for an existing 0.14 snapshot with no derived index yet.
        val state=edits.layout(stored.source.id)
        if(q.standard && q.ids==null && state==LiveLayout.EMPTY)
            return store.nextChannel(stored,store.displayChannel(stored,current.id) ?: current,direction,null,q.excluded,q.group)
        return read(stored,signal){Listing(it,stored,q,signal,state,sorting).next(current,direction)}
    }

    fun movePositions(stored:PlaylistStored,rows:List<Channel>,q:PersonalCatalogQuery,signal:CancellationSignal):
        Pair<Map<String,Int>,Map<String,Int>> {
        require(rows.size<=100)
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return emptyMap<String,Int>() to emptyMap()
        val state=edits.layout(stored.source.id)
        return read(stored,signal){Listing(it,stored,q,signal,state,sorting).movePositions(rows)}
    }

    fun position(stored:PlaylistStored,current:Channel,q:PersonalCatalogQuery,signal:CancellationSignal):Int {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return 0
        val state=edits.layout(stored.source.id)
        val plain=q.group==null && q.standard && q.ids==null && state==LiveLayout.EMPTY
        return read(stored,signal,if(plain)({store.catalogPosition(stored,current,null,q.excluded)}) else null) {
            Listing(it,stored,q,signal,state,sorting).position(current)
        }
    }

    fun groups(sources:List<PlaylistStored>,q:PersonalCatalogQuery,names:Set<String>?,hidden:Set<String>,
               initial:String?,signal:CancellationSignal):Pair<List<Pair<String,Int>>,Int> {
        val active=sources.filter {it.settings.contentOverride!=PlaylistContentKind.VOD}
        if(active.isEmpty() || names?.isEmpty()==true)return emptyList<Pair<String,Int>>() to 0
        fun <T> readGroups(stored:PlaylistStored,action:(SQLiteDatabase,String)->T):T =
            SQLiteDatabase.openDatabase(store.file(stored.source.id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
                db.execSQL("PRAGMA temp_store=FILE")
                val layout=edits.layout(stored.source.id)
                val excluded=if(q.includeVariants)q.excluded else q.excluded+layout.hiddenOn(db,stored,signal,q.excluded)
                val indexed=legacy.available(db,stored)
                val rows=if(indexed)LiveGroups.rows(db,excluded,signal) else LiveGroups.previous(db,stored,excluded,signal)
                action(db,LiveGroups.personalized(db,stored,layout,rows,excluded,signal))
            }
        if(active.size==1)return readGroups(active.single()){db,rows->
            LiveGroups.page(db,rows,q,names,hidden,initial,signal)
        }
        // A combined chooser may span ten databases. Stream into a disk-backed temporary table
        // rather than retaining every group or exhausting Android's ATTACH limit.
        return SQLiteDatabase.create(null).use {all->
            all.execSQL("PRAGMA temp_store=FILE")
            all.execSQL("CREATE TEMP TABLE merged(name TEXT PRIMARY KEY,label TEXT,n INTEGER)")
            all.compileStatement("INSERT OR REPLACE INTO merged VALUES(?1,?2,?3+COALESCE((SELECT n FROM merged WHERE name=?1),0))").use {insert->
                active.forEach {stored->readGroups(stored){db,rows->
                    db.rawQuery(rows,null,signal).use {cursor->
                        while(cursor.moveToNext()) {
                            signal.throwIfCanceled()
                            insert.bindString(1,cursor.getString(0));insert.bindString(2,cursor.getString(1))
                            insert.bindLong(3,cursor.getLong(2));insert.executeInsert()
                        }
                    }
                }}
            }
            LiveGroups.page(all,"SELECT name,label,n FROM merged",q,names,hidden,initial,signal)
        }
    }

    private class Listing(private val db:SQLiteDatabase,private val stored:PlaylistStored,
                          private val q:PersonalCatalogQuery,private val signal:CancellationSignal,
                          private val layout:LiveLayout,sortIndex:LiveSortIndex) {
        private val terms=LiveNames.normalize(q.text.take(300))
        private val filter=mutableListOf<String>()
        private val args=mutableListOf<String>()
        private val byName=q.order==LiveOrder.AZ || q.order==LiveOrder.ZA
        private val byNumber=q.order==LiveOrder.NUMBER
        private val byQuality=q.order==LiveOrder.QUALITY
        private val labelsOnly=byName && q.quality==null && q.market==null && q.variantKey==null
        private val sorted=byName || byQuality || q.quality!=null || q.market!=null || q.variantKey!=null
        // Two-column beta.4 snapshots are still usable without migration. New imports
        // store position as the tie-breaker in the addition-date index.
        private val addedColumns=if(q.order==LiveOrder.NEWEST)
            db.rawQuery("PRAGMA table_info(live_added)",null,signal).use {it.count} else 0
        private val newest=addedColumns>0
        private val hasHistory=q.popular.isNotEmpty() && q.order in setOf(
            LiveOrder.POPULAR,LiveOrder.RECENT,LiveOrder.FAVORITES,LiveOrder.RECOMMENDED)
        private val history=hasHistory && terms.isEmpty()
        private val moved=if(q.order==LiveOrder.CUSTOM && terms.isEmpty() && q.number==null)layout.slots(q.group) else emptyMap()
        private val numberOverrides=layout.numbers.isNotEmpty() && (byNumber || q.number!=null || terms.toIntOrNull()!=null)
        private val nameOverrides=(byName || terms.isNotEmpty()) && layout.entries.values.any { it.name!=null }
        // Preserve the indexed number order even with LCN overrides. SQLite merges
        // the original index with a small, indexed set of corrected rows.
        private val corrected=byNumber && numberOverrides && terms.isEmpty() && q.number==null
        private val source=if(corrected)"""(SELECT rid,pos,num,title FROM live_names
            WHERE rid NOT IN (SELECT rid FROM renumbered)
            UNION ALL SELECT rid,pos,num,title FROM renumbered)""" else "live_names"
        private val matchTitle=if(nameOverrides)"COALESCE((SELECT label FROM changed WHERE rid=c.rid),c.title)" else "c.title"
        private val number=if(numberOverrides && !corrected)"COALESCE((SELECT num FROM changed WHERE rid=c.rid),c.num)" else "c.num"
        private var exact:Int?=null
        // Merge a handful of renamed rows into the existing alphabetical index. A
        // COALESCE expression in ORDER BY would sort every channel again on each zap.
        private val renamed=labelsOnly && nameOverrides && terms.isEmpty()
        private val alphabet=if(renamed)"""(SELECT rid,pos,natural_key FROM sorting.details
            WHERE rid NOT IN (SELECT rid FROM renamed)
            UNION ALL SELECT rid,pos,natural_key FROM renamed)""" else "sorting.details"
        private val sortColumn=when {
            byName && nameOverrides && !renamed -> "COALESCE((SELECT name_key FROM changed WHERE rid=c.rid),s.natural_key)"
            byName -> "s.natural_key"
            byNumber -> number
            byQuality -> "s.quality"
            newest -> "COALESCE(a.stamp,0)"
            else -> null
        }
        private val desc=byQuality || newest || q.order==LiveOrder.ZA
        private val pos=if(byName || byQuality)"s.pos" else "c.pos"
        private val baseFrom=when {
            sorted && (byName || byQuality) -> "$alphabet s CROSS JOIN live_names c ON s.rid=c.rid"
            sorted -> "$source c JOIN sorting.details s ON s.rid=c.rid"
            else -> "$source c"
        }
        private val sortFrom=baseFrom + if(newest)" LEFT JOIN live_added a ON a.rid=c.rid" else ""
        private val omitted=if(q.includeVariants || layout.hidden.isEmpty())q.excluded
            else q.excluded+layout.hiddenOn(db,stored,signal,q.excluded)
        private val onlyExclusions get()=filter.size==(if(omitted.isEmpty())0 else 1)

        private fun prepare(table:String,ids:Collection<String>) {
            db.execSQL("CREATE TEMP TABLE $table(rid INTEGER PRIMARY KEY,seq INTEGER)")
            if(table!="recent" && ids.size>1) {
                // Hide/move operations don't need the input sequence. Resolve many IDs with
                // one call and leave room below the oldest Android SQLite parameter limit.
                ids.asSequence().chunked(256).forEach {batch->
                    signal.throwIfCanceled()
                    val binds=batch.joinToString(","){"?"}
                    // This is a covering primary-key lookup. Adding active=1 here makes
                    // SQLite scan all 200k active rows for *each* batch of IDs. live_names
                    // already excludes inactive rows; assigned also checks its records join.
                    db.execSQL("INSERT OR IGNORE INTO $table(rid) SELECT rowid FROM records WHERE id IN ($binds)",
                        batch.toTypedArray())
                }
                return
            }
            db.compileStatement("INSERT OR IGNORE INTO $table SELECT rowid,? FROM records WHERE id=? AND active=1").use {insert->
                ids.forEachIndexed {i,id->
                    if(i%256==0)signal.throwIfCanceled()
                    insert.bindLong(1,i.toLong());insert.bindString(2,id);insert.executeInsert()
                }
            }
        }

        private fun changes() {
            db.execSQL("CREATE TEMP TABLE changed(rid INTEGER PRIMARY KEY,num INTEGER,label TEXT,name_key TEXT)")
            db.compileStatement("INSERT INTO changed SELECT rowid,?,?,? FROM records WHERE id=? AND active=1").use {statement->
                layout.entries.forEach { (id,e)->
                    if(e.number==null && e.name==null)return@forEach
                    signal.throwIfCanceled()
                    if(e.number==null)statement.bindNull(1) else statement.bindLong(1,e.number.toLong())
                    if(e.name==null) {
                        statement.bindNull(2)
                        statement.bindNull(3)
                    }else {
                        val label=LiveCatalogIndex.compact(e.name)
                        statement.bindString(2,label)
                        statement.bindString(3,LiveNames.natural(label))
                    }
                    statement.bindString(4,id)
                    statement.executeInsert()
                }
            }
        }

        init {
            if(sorted)sortIndex.attach(db,stored,signal,labelsOnly)
            if(numberOverrides || nameOverrides)changes()
            if(renamed) {
                db.execSQL("CREATE TEMP TABLE renamed(rid INTEGER PRIMARY KEY,pos INTEGER,natural_key TEXT)")
                db.execSQL("""INSERT INTO renamed SELECT c.rid,c.pos,e.name_key FROM changed e
                    CROSS JOIN live_names c ON c.rid=e.rid WHERE e.name_key IS NOT NULL""")
                db.execSQL("CREATE INDEX corrected_labels ON renamed(natural_key,pos)")
            }
            if(corrected) {
                db.execSQL("CREATE TEMP TABLE renumbered(rid INTEGER PRIMARY KEY,pos INTEGER,num INTEGER,title TEXT)")
                db.execSQL("""INSERT INTO renumbered SELECT c.rid,c.pos,e.num,c.title FROM changed e
                    CROSS JOIN live_names c ON c.rid=e.rid WHERE e.num IS NOT NULL""")
                db.execSQL("CREATE INDEX corrected_numbers ON renumbered(num,pos)")
            }
            if(omitted.isNotEmpty()) {
                prepare("omitted",omitted)
                filter+="c.rid NOT IN (SELECT rid FROM omitted)"
            }
            q.ids?.let {prepare("selected",it);filter+="c.rid IN (SELECT rid FROM selected)"}
            q.group?.let { group ->
                val names=layout.groups[group] ?: setOf(group)
                val custom=layout.entries.filterValues { group in it.groups }.keys
                val parts=mutableListOf<String>()
                if(names.size==1) {
                    parts+="SELECT position FROM record_groups WHERE group_name=?"
                    args+=names.single()
                }else if(names.isNotEmpty()){
                    db.execSQL("CREATE TEMP TABLE included(name TEXT PRIMARY KEY)")
                    db.compileStatement("INSERT OR IGNORE INTO included VALUES(?)").use {s->
                        for(name in names){s.bindString(1,name);s.executeInsert()}
                    }
                    parts+="SELECT position FROM record_groups WHERE group_name IN (SELECT name FROM included)"
                }
                if(custom.isNotEmpty()){
                    prepare("assigned",custom)
                    parts+="SELECT r.position FROM assigned x CROSS JOIN records r ON r.rowid=x.rid WHERE r.active=1"
                }
                filter+=if(parts.isEmpty())"0" else "c.pos IN (${parts.joinToString(" UNION ALL ")})"
            }
            q.quality?.let {filter+="s.quality=?";args+=it.toString()}
            q.market?.let {filter+="s.market=?";args+=it}
            q.variantKey?.let {filter+="s.base=?";args+=it}
            if(hasHistory)prepare("recent",q.popular)
            if(moved.isNotEmpty())prepare("moved",moved.keys)
            val typed=terms.toIntOrNull()?.takeIf {it in 1 until LiveCatalogIndex.UNNUMBERED}
            val target=q.number ?: typed?.takeIf {q.exactNumeric}
            if(target!=null) {
                val candidate=if(numberOverrides)"""((c.num=$target AND c.rid NOT IN (SELECT rid FROM changed WHERE num IS NOT NULL))
                    OR c.rid IN (SELECT rid FROM changed WHERE num=$target))""" else "c.num=$target"
                if(q.number!=null || db.rawQuery("SELECT 1 FROM $sortFrom WHERE $where AND $candidate LIMIT 1",args.toTypedArray(),signal)
                    .use {it.moveToFirst()}) {
                    exact=target
                    filter+=candidate
                }
            }
            if(terms.isNotEmpty() && (exact==null || q.number!=null)) {
                val match=mutableListOf<String>()
                if(typed!=null)match+="$number=$typed"
                match+="instr($matchTitle,?)>0";args+=terms.replace(" ","")
                if(' ' in terms) {
                    val words=terms.split(' ').distinct().sortedByDescending(String::length)
                    match+=words.joinToString(" AND ",prefix="(",postfix=")"){"instr($matchTitle,?)>0"}
                    args+=words
                }
                filter+=match.joinToString(" OR ",prefix="(",postfix=")")
            }
        }

        private val where get()=filter.joinToString(" AND ").ifBlank {"1"}
        // An unqualified COUNT uses SQLite's fast count opcode. With a sparse set of
        // exclusions, resolve only those keys, including IDs belonging to other sources.
        private val allSize by lazy { scalar("SELECT COUNT(*) FROM live_names") }
        private fun scalar(sql:String,values:List<String> = emptyList())=
            db.rawQuery(sql,values.toTypedArray(),signal).use {it.moveToFirst();it.getInt(0)}
        private val count by lazy {
            when {
                filter.isEmpty() -> allSize
                onlyExclusions -> allSize-scalar("SELECT COUNT(*) FROM omitted o CROSS JOIN live_names c WHERE c.rid=o.rid")
                else -> {
                    val table=if(q.quality==null && q.market==null && q.variantKey==null)"live_names c" else baseFrom
                    scalar("SELECT COUNT(*) FROM $table WHERE $where",args)
                }
            }
        }
        fun total():Int=count

        private fun priority():String {
            val title=android.database.DatabaseUtils.sqlEscapeString(terms.replace(" ",""))
            val numeric=terms.toIntOrNull()?.takeIf {it in 1 until LiveCatalogIndex.UNNUMBERED}
                ?.let {"WHEN $number=$it THEN 0 "}.orEmpty()
            return "CASE ${numeric}WHEN $matchTitle=$title THEN 1 WHEN instr($matchTitle,$title)=1 THEN 2 WHEN instr($matchTitle,$title)>1 THEN 3 ELSE 4 END"
        }

        /** Each history section is individually seekable. No full list sort is necessary. */
        private fun from(prefix:Boolean)=if(prefix)"recent h CROSS JOIN $sortFrom" else sortFrom
        private fun scope(prefix:Boolean)=when {
            prefix -> "$where AND h.rid=c.rid"
            !prefix && history -> "$where AND c.rid NOT IN (SELECT rid FROM recent)"
            moved.isNotEmpty() -> "$where AND c.rid NOT IN (SELECT rid FROM moved)"
            else -> where
        }
        private fun ordering(prefix:Boolean,back:Boolean):String {
            val dir=if(back)"DESC" else "ASC"
            val order=mutableListOf<String>()
            if(exact!=null && numberOverrides)order+="(c.rid IN (SELECT rid FROM changed WHERE num=$exact)) DESC"
            if(terms.isNotEmpty() && exact==null) {
                order+=priority()
                if(hasHistory)order+="COALESCE((SELECT seq FROM recent WHERE rid=c.rid),2147483647)"
            }
            if(prefix)order+="h.seq $dir"
            else if(sortColumn!=null)order+="$sortColumn "+if(desc xor back)"DESC" else "ASC"
            order+="$pos $dir"
            return order.joinToString(",")
        }

        private fun boundary(anchor:Anchor,back:Boolean,values:MutableList<String>):String {
            val op=if(back)"<" else ">"
            val position=anchor.position.toString()
            if(sortColumn==null){values+=position;return " AND $pos$op?"}
            val keyOp=if(desc xor back)"<" else ">"
            val key=anchor.key
            values+=listOf(key,key,key,position)
            // Expressions like COALESCE have no SQLite affinity, unlike physical columns.
            val bind=if(byName)"?" else "CAST(? AS INTEGER)"
            return " AND $sortColumn$keyOp=$bind AND ($sortColumn$keyOp$bind OR ($sortColumn=$bind AND $pos$op?))"
        }

        private fun channels(sql:String,values:List<String>):List<Channel> =
            db.rawQuery("""SELECT r.id,r.name,r.number,r.kind,r.groups_json,r.position,r.content
                FROM ($sql) page CROSS JOIN records r ON r.rowid=page.rid""",values.toTypedArray(),signal)
                .use {c->buildList {while(c.moveToNext())add(layout.apply(catalogDisplay(c,stored.source.id,stored.settings.contentOverride)))}}

        /** In provider order all exact titles precede all prefixes, including an exact
         * match near the end of the playlist. Probe those two ranks only. If the bounded
         * prefix probe cannot fill a page, use the general substring / reordered-word
         * ranking. Never promote a partial match above an exact one. */
        private fun leadingMatches(offset:Int,limit:Int):List<Channel>? {
            if(terms.isEmpty() || terms.toIntOrNull()!=null || exact!=null || hasHistory ||
                sortColumn!=null || q.group!=null || q.ids!=null || sorted || offset>=4096)return null
            val term=terms.replace(" ","")
            val visible=if(omitted.isEmpty())"" else " AND c.rid NOT IN (SELECT rid FROM omitted)"
            val exactTitle=if(nameOverrides) {
                """((c.title=? AND c.rid NOT IN (SELECT rid FROM changed WHERE label IS NOT NULL))
                    OR c.rid IN (SELECT rid FROM changed WHERE label=?))"""
            } else "c.title=?"
            val binds=List(if(nameOverrides)4 else 3){term}
            // Each branch can stream in provider order. Limit even a very rare query's
            // extra work to a small position range before falling back to the full match.
            val bound=((offset+limit)*16).coerceIn(1024,16384)
            val end=offset+limit
            val sql="""SELECT rid FROM (
                    SELECT c.rid FROM live_names c WHERE $exactTitle$visible ORDER BY c.pos LIMIT $end)
                UNION ALL SELECT rid FROM (
                    SELECT c.rid FROM live_names c WHERE c.pos<$bound AND instr($matchTitle,?)=1
                    AND $matchTitle<>?$visible ORDER BY c.pos LIMIT $end)
                LIMIT $limit OFFSET $offset"""
            val rows=channels(sql,binds)
            if(rows.size==limit)return rows
            if(nameOverrides || ' ' in terms || offset!=0 && rows.isEmpty())return null
            // A common word may occur only in the middle of labels. If the title
            // index proves no prefixes were skipped, all remaining hits tie at rank 3.
            val unseen=db.rawQuery("""SELECT 1 FROM live_names WHERE title GLOB ?
                AND title<>? AND pos>=$bound LIMIT 1""",arrayOf("$term*",term),signal).use {it.moveToFirst()}
            if(unseen)return null
            val rest=channels("""SELECT c.rid FROM live_names c WHERE c.pos<$bound
                AND instr(c.title,?)>1$visible ORDER BY c.pos LIMIT ${limit-rows.size}""",listOf(term))
            return if(rows.size+rest.size==limit)rows+rest else null
        }

        /** New entries form an indexed prefix. Stream that prefix, then older entries in
         * provider order, with the opposite sequence for CH-. Avoid sorting the complete
         * playlist by COALESCE(stamp,0) on every page and every channel change. */
        private fun recentAdditions(offset:Int,limit:Int,back:Boolean,anchor:Anchor?):List<Channel> {
            val dir=if(back)"DESC" else "ASC"
            val dateDir=if(back)"ASC" else "DESC"
            val op=if(back)"<" else ">"
            val dateOp=if(back)">" else "<"
            val stamp=anchor?.key?.toLongOrNull() ?: 0L
            val position=if(addedColumns>=3)"a.pos" else "c.pos"
            val end=offset.toLong()+limit
            val added=when {
                anchor==null || back && stamp==0L -> ""
                stamp==0L -> " AND 0"
                else -> " AND a.stamp$dateOp=$stamp AND (a.stamp$dateOp$stamp OR $position$op${anchor.position})"
            }
            val others=when {
                anchor==null -> ""
                stamp==0L -> " AND c.pos$op${anchor.position}"
                back -> " AND 0"
                else -> ""
            }
            val first="""SELECT rid FROM (SELECT c.rid FROM live_added a CROSS JOIN $baseFrom
                WHERE a.rid=c.rid AND $where$added ORDER BY a.stamp $dateDir,$position $dir LIMIT $end)"""
            val second="""SELECT rid FROM (SELECT c.rid FROM $baseFrom
                WHERE c.rid NOT IN (SELECT rid FROM live_added) AND $where$others ORDER BY c.pos $dir LIMIT $end)"""
            val union=if(back)"$second UNION ALL $first" else "$first UNION ALL $second"
            return channels("$union LIMIT $limit OFFSET $offset",args+args)
        }

        private fun addedPosition(anchor:Anchor):Int {
            val stamp=anchor.key.toLongOrNull() ?: 0L
            val p=anchor.position
            val pos=if(addedColumns>=3)"a.pos" else "c.pos"
            val added="FROM live_added a CROSS JOIN $baseFrom WHERE a.rid=c.rid AND $where"
            if(stamp>0L)return scalar("""SELECT COUNT(*) $added AND a.stamp>=$stamp
                AND (a.stamp>$stamp OR $pos<$p)""",args)
            // Older channels keep provider order except for additions originally
            // below them. Count that sparse suffix instead of joining every row.
            return scalar("SELECT COUNT(*) FROM $baseFrom WHERE $where AND c.pos<$p",args)+
                scalar("SELECT COUNT(*) $added AND $pos>=$p",args)
        }

        private fun section(prefix:Boolean,offset:Int,limit:Int,back:Boolean=false,anchor:Anchor?=null,rank:Int?=null):List<Channel> {
            if(newest && terms.isEmpty() && q.number==null)return recentAdditions(offset,limit,back,anchor)
            val values=args.toMutableList()
            val relative=when {
                rank!=null -> {values+=rank.toString();" AND h.seq${if(back)"<" else ">"}?"}
                anchor!=null -> boundary(anchor,back,values)
                else -> ""
            }
            // SQLite can stream the two index scans as an ordered UNION ALL when the
            // projection includes every ORDER BY key. Returning only rid forces a sort.
            val columns=if(renamed || corrected)"c.rid,$sortColumn,$pos" else "c.rid"
            val sql="SELECT $columns FROM ${from(prefix)} WHERE ${scope(prefix)}$relative ORDER BY ${ordering(prefix,back)} LIMIT $limit OFFSET $offset"
            return channels(sql,values)
        }
        private fun historySize():Int=if(!history)0 else db.rawQuery(
            "SELECT COUNT(*) FROM ${from(true)} WHERE h.rid=c.rid AND $where",args.toTypedArray(),signal).use {it.moveToFirst();it.getInt(0)}

        /** Resolve only the IDs actually moved. Ordinary rows stay indexed in provider order. */
        private val moveRows by lazy {
            if(moved.isEmpty())emptyMap() else db.rawQuery(
                "SELECT r.id,c.pos FROM moved m CROSS JOIN $sortFrom CROSS JOIN records r ON r.rowid=m.rid WHERE c.rid=m.rid AND $where",
                args.toTypedArray(),signal).use {c->buildMap {while(c.moveToNext())put(c.getString(0),c.getInt(1))}}
        }
        private val slots by lazy {
            if(moved.isEmpty())emptyMap() else customSlots(moved.filterKeys {it in moveRows},total())
        }
        // A pure live list usually has contiguous provider positions. Even with hidden
        // channels we can seek by position and account only for holes before the target.
        private val contiguousStart by lazy {
            if(!onlyExclusions || omitted.size>16384 ||
                q.order!=LiveOrder.CUSTOM && q.order!=LiveOrder.ORIGINAL)null else db.rawQuery(
                "SELECT (SELECT MIN(pos) FROM live_names),(SELECT MAX(pos) FROM live_names)",null,signal).use {
                it.moveToFirst()
                it.getInt(0).takeIf {first->it.getInt(1)-first+1==allSize}
            }
        }
        private val holes by lazy {
            // moveRows has already excluded hidden entries. A hidden move contributes
            // exactly one hole. Never retain one position for every visible channel.
            val skipped=ArrayList<Int>(moveRows.size+omitted.size)
            skipped.addAll(moveRows.values)
            if(omitted.isNotEmpty())db.rawQuery(
                "SELECT c.pos FROM omitted o CROSS JOIN live_names c WHERE c.rid=o.rid",null,signal).use {c->
                while(c.moveToNext())skipped.add(c.getInt(0))
            }
            skipped.sort()
            skipped
        }

        private fun ordinary(offset:Int,limit:Int,anchor:Anchor?):List<Channel> {
            if(anchor!=null || offset==0)return section(false,0,limit,anchor=anchor)
            val start=contiguousStart ?: return section(false,offset,limit)
            var first=start+offset
            for(p in holes)if(p<=first)first++ else break
            return section(false,0,limit,anchor=Anchor(first-1))
        }

        private fun customPage(offset:Int,limit:Int,anchor:Anchor?=null):List<Channel> {
            val before=slots.keys.count { it<offset }
            val fill=slots.filterKeys { it in offset until offset+limit }
            val ordinary=if(fill.size==limit)emptyList() else ordinary(offset-before,limit-fill.size,anchor)
            if(fill.isEmpty())return ordinary
            val inserted=mutableMapOf<String,Channel>()
            val placeholders=fill.values.joinToString(","){"?"}
            db.rawQuery("SELECT id,name,number,kind,groups_json,position,content FROM records WHERE id IN ($placeholders)",
                fill.values.toTypedArray(),signal).use {c->
                while(c.moveToNext())inserted[c.getString(0)]=layout.apply(catalogDisplay(c,stored.source.id,stored.settings.contentOverride))
            }
            val rows=ordinary.iterator()
            return buildList {
                for(index in offset until offset+limit) {
                    val custom=fill[index]?.let(inserted::get)
                    if(custom!=null)add(custom) else if(rows.hasNext())add(rows.next()) else break
                }
            }
        }

        fun page(offset:Int,limit:Int,anchor:Anchor?):List<Channel> {
            if(moved.isNotEmpty())return customPage(offset,limit,anchor)
            leadingMatches(offset,limit)?.let {return it}
            if(!history)return ordinary(offset,limit,anchor)
            val size=historySize()
            val first=if(offset<size)section(true,offset,limit) else emptyList()
            return if(first.size==limit)first else first+section(false,(offset-size).coerceAtLeast(0),limit-first.size,anchor=anchor)
        }

        // A page may end with a pinned channel whose provider position is unrelated
        // to the next ordinary row. Only ordinary rows are valid seek boundaries.
        fun pageEnd(rows:List<Channel>):Anchor?=rows.lastOrNull {it.id !in moved}?.let {anchor(it,fresh=!newest)}

        fun anchor(channel:Channel,fresh:Boolean=false):Anchor {
            if(fresh && sortColumn==null)return Anchor(channel.position)
            if(fresh && byNumber)return Anchor(channel.position,(channel.displayNumber ?: LiveCatalogIndex.UNNUMBERED).toString())
            val columns=if(fresh)"live_names c" else sortFrom
            val rid=if(!fresh && (byName || byQuality))"s.rid" else "c.rid"
            if(fresh && (byName || byQuality)){
                return db.rawQuery("SELECT pos,${if(byName)"natural_key" else "quality"} FROM sorting.details WHERE rid=(SELECT rowid FROM records WHERE id=?)",
                    arrayOf(channel.id),signal).use {
                    if(it.moveToFirst())Anchor(it.getInt(0),if(byName && nameOverrides)LiveNames.natural(LiveCatalogIndex.compact(channel.name)) else it.getString(1))
                    else Anchor(channel.position)
                }
            }
            return db.rawQuery("SELECT c.pos,${sortColumn ?: "''"} FROM $columns WHERE $rid=(SELECT rowid FROM records WHERE id=?)",
                arrayOf(channel.id),signal).use {
                if(it.moveToFirst())Anchor(it.getInt(0),it.getString(1))
                else Anchor(channel.position)
            }
        }
        fun next(current:Channel,direction:Int):Channel? {
            val back=direction<0
            if(moved.isNotEmpty()){
                val size=total()
                if(size==0)return null
                val to=Math.floorMod(position(current)+(if(back)-1 else 1),size)
                return customPage(to,1).firstOrNull()
            }
            val rank=if(history)q.popular.indexOf(current.id) else -1
            fun prefix(after:Int?=null)=if(history)section(true,0,1,back,rank=after).firstOrNull() else null
            fun rest(after:Anchor?=null)=section(false,0,1,back,after).firstOrNull()
            return if(rank>=0)prefix(rank) ?: rest() ?: prefix()
                   else rest(anchor(current)) ?: prefix() ?: rest()
        }
        /** Selected indices are zero-based, saved move targets are one-based. Re-resolve
         * IDs in the current group, omitting stale / hidden items after a refresh. */
        fun movePositions(rows:List<Channel>):Pair<Map<String,Int>,Map<String,Int>> {
            prepare("targets",rows.map {it.id})
            val saved=slots.entries.associate {(index,id)->id to index+1}
            val result=mutableMapOf<String,Int>()
            val pending=mutableMapOf<Int,String>()
            val sql="""SELECT c.pos,r.id FROM targets t CROSS JOIN $sortFrom CROSS JOIN records r
                ON r.rowid=t.rid WHERE c.rid=t.rid AND $where"""
            db.rawQuery(sql,args.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                val id=c.getString(1)
                val slot=saved[id]
                if(slot!=null)result[id]=slot-1 else pending[c.getInt(0)]=id
            }}
            if(pending.isEmpty())return result to saved
            val taken=slots.keys.sorted()
            fun visible(index:Int):Int {
                var at=index
                for(slot in taken)if(slot<=at)at++ else break
                return at
            }
            val start=contiguousStart
            if(start!=null) {
                pending.forEach {(p,id)->result[id]=visible(p-start-holes.count {it<p}) }
            } else if(pending.size==1) {
                val (p,id)=pending.entries.single()
                result[id]=visible(scalar("SELECT COUNT(*) FROM $sortFrom WHERE ${scope(false)} AND c.pos<$p",args))
            } else {
                // Count consecutive ranges once instead of rescanning a large group for
                // each selected item. Android 6 does not provide window functions.
                db.execSQL("CREATE TEMP TABLE endpoints(pos INTEGER PRIMARY KEY)")
                db.execSQL("INSERT INTO endpoints VALUES "+pending.keys.joinToString(","){"($it)"})
                val ranges="""SELECT (SELECT MIN(pos) FROM endpoints WHERE pos>=c.pos) AS endpoint,COUNT(*)
                    FROM $sortFrom WHERE ${scope(false)} AND c.pos<=${pending.keys.max()}
                    GROUP BY endpoint ORDER BY endpoint"""
                var count=0
                db.rawQuery(ranges,args.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                    count+=c.getInt(1)
                    result[pending.getValue(c.getInt(0))]=visible(count-1)
                }}
            }
            return result to saved
        }

        fun position(current:Channel):Int {
            if(newest)return addedPosition(anchor(current))
            slots.entries.firstOrNull { it.value==current.id }?.let {return it.key}
            val rank=if(history)q.popular.indexOf(current.id) else -1
            val prefix=rank>=0
            val values=args.toMutableList()
            val start=contiguousStart
            var result=if(start!=null) {
                val physical=anchor(current).position
                physical-start-holes.count { it<physical }
            }else{
                val before=if(prefix)" AND h.seq<$rank" else boundary(anchor(current),true,values)
                val n=db.rawQuery("SELECT COUNT(*) FROM ${from(prefix)} WHERE ${scope(prefix)}$before",values.toTypedArray(),signal)
                    .use {it.moveToFirst();it.getInt(0)}
                n+if(prefix)0 else historySize()
            }
            for(slot in slots.keys.sorted())if(slot<=result)result++ else break
            return result
        }
    }
}
