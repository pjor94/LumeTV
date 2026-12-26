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
internal class LiveCatalogQueries(private val store:PersonalPlaylistStore,cache:File) {
    private val legacy=LiveCatalogIndex.Legacy(File(cache,"live-catalog"))
    private data class Key(val epoch:Long,val query:PersonalCatalogQuery)
    private data class Anchor(val position:Int,val number:Int,val title:String)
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

    fun page(stored:PlaylistStored,q:PersonalCatalogQuery,epoch:Long,signal:CancellationSignal,
             onLegacy:()->Unit):PersonalLibraryPage {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return PersonalLibraryPage(emptyList(),0)
        val plain=q.order==LiveOrder.ORIGINAL && q.text.isBlank()
        return read(stored,signal,if(plain)({store.catalog(stored,q).also {if(it.total>0)onLegacy()}}) else null,q.text,onLegacy) {db->
            val listing=Listing(db,stored,q,signal)
            val limit=q.limit.coerceIn(1,200)
            val offset=q.offset.coerceAtLeast(0)
            val cacheable=q.ids==null && q.excluded.size<=1000
            val key=if(cacheable)Key(epoch,q.copy(source=stored.source.id,limit=0,offset=0)) else null
            val total=key?.let {synchronized(counts){counts[it]}} ?: listing.total().also {n->
                if(key!=null)synchronized(counts){counts[key]=n}
            }
            if(offset>=total)return@read PersonalLibraryPage(emptyList(),total)
            val seek=key?.takeIf {plain}
            val anchor=if(seek!=null && offset>0)synchronized(anchors){anchors[Key(epoch,seek.query.copy(offset=offset))]} else null
            val rows=listing.page(if(anchor==null)offset else 0,limit,anchor)
            if(seek!=null && rows.isNotEmpty())synchronized(anchors) {
                val last=rows.last()
                anchors[Key(epoch,seek.query.copy(offset=offset+rows.size))]=Anchor(last.position,0,"")
            }
            PersonalLibraryPage(rows,total)
        }
    }

    fun next(stored:PlaylistStored,current:Channel,q:PersonalCatalogQuery,direction:Int,signal:CancellationSignal):Channel? {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return null
        // This fast path also works for an existing 0.14 snapshot with no derived index yet.
        if(q.order==LiveOrder.ORIGINAL && q.ids==null)
            return store.nextChannel(stored,store.displayChannel(stored,current.id) ?: current,direction,null,q.excluded,q.group)
        return read(stored,signal){Listing(it,stored,q,signal).next(current,direction)}
    }

    fun position(stored:PlaylistStored,current:Channel,q:PersonalCatalogQuery,signal:CancellationSignal):Int {
        if(stored.settings.contentOverride==PlaylistContentKind.VOD)return 0
        val plain=q.group==null && q.order==LiveOrder.ORIGINAL && q.ids==null
        return read(stored,signal,if(plain)({store.catalogPosition(stored,current,null,q.excluded)}) else null) {
            Listing(it,stored,q,signal).position(current)
        }
    }

    fun groups(sources:List<PlaylistStored>,q:PersonalCatalogQuery,names:Set<String>?,hidden:Set<String>,
               initial:String?,signal:CancellationSignal):Pair<List<Pair<String,Int>>,Int> {
        val active=sources.filter {it.settings.contentOverride!=PlaylistContentKind.VOD}
        if(active.isEmpty() || names?.isEmpty()==true)return emptyList<Pair<String,Int>>() to 0
        fun <T> readGroups(stored:PlaylistStored,action:(SQLiteDatabase,String)->T):T =
            SQLiteDatabase.openDatabase(store.file(stored.source.id).path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
                db.execSQL("PRAGMA temp_store=FILE")
                val rows=if(legacy.available(db,stored))LiveGroups.rows(db,q.excluded,signal)
                    else LiveGroups.previous(db,stored,q.excluded,signal)
                action(db,rows)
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
                          private val q:PersonalCatalogQuery,private val signal:CancellationSignal) {
        private val terms=LiveNames.normalize(q.text.take(300))
        private val filter=mutableListOf<String>()
        private val args=mutableListOf<String>()
        private val byName=q.order==LiveOrder.AZ || q.order==LiveOrder.ZA
        private val byNumber=q.order==LiveOrder.NUMBER
        private val hasHistory=q.popular.isNotEmpty() && q.order in setOf(LiveOrder.POPULAR,LiveOrder.RECENT)
        private val history=hasHistory && terms.isEmpty()

        init {
            fun prepare(table:String,ids:Collection<String>) {
                db.execSQL("CREATE TEMP TABLE $table(rid INTEGER PRIMARY KEY,seq INTEGER)")
                db.compileStatement("INSERT OR IGNORE INTO $table SELECT rowid,? FROM records WHERE id=? AND active=1").use {insert->
                    ids.forEachIndexed {i,id->
                        if(i%256==0)signal.throwIfCanceled()
                        insert.bindLong(1,i.toLong());insert.bindString(2,id);insert.executeInsert()
                    }
                }
            }
            if(q.excluded.isNotEmpty()) {
                prepare("omitted",q.excluded)
                filter+="c.rid NOT IN (SELECT rid FROM omitted)"
            }
            q.ids?.let {prepare("selected",it);filter+="c.rid IN (SELECT rid FROM selected)"}
            q.group?.let {
                filter+="c.pos IN (SELECT position FROM record_groups WHERE group_name=?)"
                args+=it
            }
            q.number?.let {filter+="c.num=?";args+=it.toString()}
            if(hasHistory)prepare("recent",q.popular.take(100))
            if(terms.isNotEmpty()) {
                val match=mutableListOf<String>()
                terms.toIntOrNull()?.takeIf {it in 1 until LiveCatalogIndex.UNNUMBERED}?.let {match+="c.num=$it"}
                match+="instr(c.title,?)>0";args+=terms.replace(" ","")
                if(' ' in terms) {
                    val words=terms.split(' ').distinct().sortedByDescending(String::length)
                    match+=words.joinToString(" AND ",prefix="(",postfix=")"){"instr(c.title,?)>0"}
                    args+=words
                }
                filter+=match.joinToString(" OR ",prefix="(",postfix=")")
            }
        }

        private val where get()=filter.joinToString(" AND ").ifBlank {"1"}

        fun total():Int = db.rawQuery("SELECT COUNT(*) FROM live_names c WHERE $where",args.toTypedArray(),signal)
            .use {it.moveToFirst();it.getInt(0)}

        private fun priority():String {
            val value=terms.replace(" ","")
            val title=android.database.DatabaseUtils.sqlEscapeString(value)
            val numeric=terms.toIntOrNull()?.takeIf {it in 1 until LiveCatalogIndex.UNNUMBERED}
                ?.let {"WHEN c.num=$it THEN 0 "}.orEmpty()
            return "CASE ${numeric}WHEN c.title=$title THEN 1 WHEN instr(c.title,$title)=1 THEN 2 WHEN instr(c.title,$title)>1 THEN 3 ELSE 4 END"
        }

        /** Each section is individually seekable. A small history prefix never forces a sort of the full list. */
        private fun from(prefix:Boolean)=if(prefix)"recent h CROSS JOIN live_names c ON c.rid=h.rid" else "live_names c"
        private fun scope(prefix:Boolean)=if(!prefix && history)"$where AND c.rid NOT IN (SELECT rid FROM recent)" else where
        private fun ordering(prefix:Boolean,back:Boolean):String {
            val dir=if(back)"DESC" else "ASC"
            val nameDir=if((q.order==LiveOrder.ZA) xor back)"DESC" else "ASC"
            val order=mutableListOf<String>()
            if(terms.isNotEmpty()) {
                order+=priority()
                if(hasHistory)order+="COALESCE((SELECT seq FROM recent WHERE rid=c.rid),2147483647)"
            }
            when {
                prefix->order+="h.seq $dir"
                byNumber->order+="c.num $dir"
                byName->order+="c.title $nameDir"
            }
            order+="c.pos $dir"
            return order.joinToString(",")
        }

        private fun boundary(anchor:Anchor,back:Boolean,values:MutableList<String>):String {
            val op=if(back)"<" else ">"
            val pos=anchor.position.toString()
            if(!byName && !byNumber){values+=pos;return " AND c.pos$op?"}
            val column=if(byNumber)"c.num" else "c.title"
            val key=if(byNumber)anchor.number.toString() else anchor.title
            val keyOp=if((q.order==LiveOrder.ZA) xor back)"<" else ">"
            values+=listOf(key,key,key,pos)
            // Redundant inclusive condition gives old SQLite versions a single index range.
            return " AND $column$keyOp=? AND ($column$keyOp? OR ($column=? AND c.pos$op?))"
        }

        private fun section(prefix:Boolean,offset:Int,limit:Int,back:Boolean=false,anchor:Anchor?=null,rank:Int?=null):List<Channel> {
            val values=args.toMutableList()
            val relative=when {
                rank!=null -> {values+=rank.toString();" AND h.seq${if(back)"<" else ">"}?"}
                anchor!=null -> boundary(anchor,back,values)
                else -> ""
            }
            val sql="SELECT c.rid FROM ${from(prefix)} WHERE ${scope(prefix)}$relative ORDER BY ${ordering(prefix,back)} LIMIT $limit OFFSET $offset"
            return db.rawQuery("SELECT r.id,r.name,r.number,r.kind,r.groups_json,r.position,r.content FROM ($sql) page CROSS JOIN records r ON r.rowid=page.rid",values.toTypedArray(),signal)
                .use {c->buildList {while(c.moveToNext())add(catalogDisplay(c,stored.source.id,stored.settings.contentOverride))}}
        }
        private fun historySize():Int=if(!history)0 else db.rawQuery(
            "SELECT COUNT(*) FROM ${from(true)} WHERE $where",args.toTypedArray(),signal).use {it.moveToFirst();it.getInt(0)}
        fun page(offset:Int,limit:Int,anchor:Anchor?):List<Channel> {
            val size=historySize()
            val first=if(offset<size)section(true,offset,limit) else emptyList()
            return if(first.size==limit)first else first+section(false,(offset-size).coerceAtLeast(0),limit-first.size,anchor=anchor)
        }

        private fun anchor(channel:Channel):Anchor {
            val row=if(channel.isPersonal)db.rawQuery("SELECT c.pos,c.num,c.title FROM records r CROSS JOIN live_names c ON c.rid=r.rowid WHERE r.id=?",arrayOf(channel.id),signal)
                .use {if(it.moveToFirst())Anchor(it.getInt(0),it.getInt(1),it.getString(2)) else null} else null
            return row ?: Anchor(channel.position,channel.displayNumber ?: LiveCatalogIndex.UNNUMBERED,LiveCatalogIndex.compact(channel.name))
        }
        fun next(current:Channel,direction:Int):Channel? {
            val back=direction<0
            val rank=if(history)q.popular.take(100).indexOf(current.id) else -1
            fun prefix(after:Int?=null)=if(history)section(true,0,1,back,rank=after).firstOrNull() else null
            fun rest(after:Anchor?=null)=section(false,0,1,back,after).firstOrNull()
            return if(rank>=0)prefix(rank) ?: rest() ?: prefix()
                   else rest(anchor(current)) ?: prefix() ?: rest()
        }
        fun position(current:Channel):Int {
            val rank=if(history)q.popular.take(100).indexOf(current.id) else -1
            val prefix=rank>=0
            val values=args.toMutableList()
            val before=if(prefix)" AND h.seq<$rank" else boundary(anchor(current),true,values)
            val count=db.rawQuery("SELECT COUNT(*) FROM ${from(prefix)} WHERE ${scope(prefix)}$before",values.toTypedArray(),signal)
                .use {it.moveToFirst();it.getInt(0)}
            return count+if(prefix)0 else historySize()
        }
    }
}
