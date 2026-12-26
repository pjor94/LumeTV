package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import org.json.JSONArray

/** Group counts come from the import. Only the user's hidden channels must be subtracted. */
internal object LiveGroups {
    /** Existing lists can open the chooser while their persistent projection is being built. */
    fun previous(db:SQLiteDatabase,stored:PlaylistStored,excluded:Set<String>,signal:CancellationSignal):String {
        prepareHidden(db,excluded)
        db.execSQL("CREATE TEMP TABLE found_groups(name TEXT PRIMARY KEY,label TEXT,n INTEGER)")
        val (filter,args)=catalogWhere(stored,PersonalCatalogQuery(kind=it.lumetv.core.MediaKind.TV,excluded=excluded))
        val sql="SELECT g.group_name,COUNT(*) FROM record_groups g JOIN records r ON r.position=g.position WHERE $filter GROUP BY g.group_name"
        db.compileStatement("INSERT INTO found_groups VALUES(?,?,?)").use {s->
            db.rawQuery(sql,args.toTypedArray(),signal).use {c->while(c.moveToNext()) {
                signal.throwIfCanceled()
                val name=c.getString(0)
                s.bindString(1,name);s.bindString(2,LiveNames.normalize(name));s.bindLong(3,c.getLong(1));s.executeInsert()
            }}
        }
        return "SELECT name,label,n FROM found_groups"
    }

    fun rows(db:SQLiteDatabase,excluded:Set<String>,signal:CancellationSignal):String {
        if(excluded.isEmpty())return "SELECT name,label,n FROM live_groups"
        prepareHidden(db,excluded)
        db.execSQL("CREATE TEMP TABLE subtracted(name TEXT PRIMARY KEY,n INTEGER)")
        val sql="SELECT r.groups_json FROM hidden_ids h CROSS JOIN records r ON r.id=h.id CROSS JOIN live_names c ON c.rid=r.rowid"
        db.compileStatement("INSERT OR REPLACE INTO subtracted VALUES(?1,1+COALESCE((SELECT n FROM subtracted WHERE name=?1),0))").use {s->
            db.rawQuery(sql,null,signal).use {c->while(c.moveToNext()) {
                signal.throwIfCanceled()
                val values=JSONArray(c.getString(0))
                val distinct=buildSet {for(i in 0 until minOf(values.length(),20))add(values.getString(i))}
                distinct.forEach {s.bindString(1,it);s.executeInsert()}
            }}
        }
        return "SELECT g.name,g.label,g.n-COALESCE(s.n,0) AS n FROM live_groups g LEFT JOIN subtracted s ON s.name=g.name"
    }

    /** Group aliases and merged groups are derived from indexed membership, without
     * scanning or replacing the provider rows. A channel can belong to both inputs of a merge. */
    fun personalized(db:SQLiteDatabase,stored:PlaylistStored,layout:LiveLayout,rows:String,
                     excluded:Set<String>,signal:CancellationSignal):String {
        if(layout.groups.isEmpty())return rows
        db.execSQL("CREATE TEMP TABLE custom_groups(name TEXT PRIMARY KEY,label TEXT,n INTEGER)")
        db.execSQL("CREATE TEMP TABLE replaced_names(name TEXT PRIMARY KEY)")
        db.compileStatement("INSERT OR IGNORE INTO replaced_names VALUES(?)").use {s->
            for(key in layout.aliases.keys+layout.groups.keys){s.bindString(1,key);s.executeInsert()}
        }
        db.execSQL("CREATE TEMP TABLE links(name TEXT,channel TEXT,PRIMARY KEY(name,channel))")
        db.compileStatement("INSERT OR IGNORE INTO links VALUES(?,?)").use {s->
            for((id,edit) in layout.entries)for(name in edit.groups){
                s.bindString(1,name);s.bindString(2,id);s.executeInsert()
            }
        }
        db.execSQL("CREATE TEMP TABLE parts(name TEXT,provider TEXT,PRIMARY KEY(name,provider))")
        db.compileStatement("INSERT OR IGNORE INTO parts VALUES(?,?)").use {s->
            for((name,parts) in layout.groups)for(part in parts){
                s.bindString(1,name);s.bindString(2,part);s.executeInsert()
            }
        }
        val (filter,params)=catalogWhere(stored,PersonalCatalogQuery(kind=it.lumetv.core.MediaKind.TV,excluded=excluded))
        val sql="""SELECT COUNT(*) FROM (
            SELECT g.position AS pos FROM parts p CROSS JOIN record_groups g ON g.group_name=p.provider WHERE p.name=?
            UNION SELECT r.position AS pos FROM links l CROSS JOIN records r ON r.id=l.channel WHERE l.name=? AND r.active=1
            ) m CROSS JOIN records r ON r.position=m.pos WHERE $filter"""
        db.compileStatement("INSERT INTO custom_groups VALUES(?,?,?)").use {s->
            for(name in layout.groups.keys) {
                val n=db.rawQuery(sql,(listOf(name,name)+params).toTypedArray(),signal).use {it.moveToFirst();it.getInt(0)}
                s.bindString(1,name);s.bindString(2,LiveNames.normalize(name));s.bindLong(3,n.toLong());s.executeInsert()
            }
        }
        return "SELECT name,label,n FROM ($rows) WHERE name NOT IN (SELECT name FROM replaced_names) UNION ALL SELECT name,label,n FROM custom_groups"
    }

    fun page(db:SQLiteDatabase,rows:String,q:PersonalCatalogQuery,names:Set<String>?,hidden:Set<String>,
             initial:String?,signal:CancellationSignal):Pair<List<Pair<String,Int>>,Int> {
        fun choices(table:String,values:Set<String>) {
            db.execSQL("CREATE TEMP TABLE $table(name TEXT PRIMARY KEY,ordering INTEGER)")
            db.compileStatement("INSERT OR IGNORE INTO $table VALUES(?,?)").use {insert->
                values.forEachIndexed {i,value->
                    if(i%256==0)signal.throwIfCanceled()
                    insert.bindString(1,value);insert.bindLong(2,i.toLong());insert.executeInsert()
                }
            }
        }
        val clauses=mutableListOf("g.n>0")
        val args=mutableListOf<String>()
        val from=if(names==null)"($rows) g" else {
            choices("chosen",names)
            "chosen p JOIN ($rows) g ON g.name=p.name"
        }
        if(hidden.isNotEmpty()) {
            choices("concealed",hidden)
            clauses+="g.name NOT IN (SELECT name FROM concealed)"
        }
        val text=LiveNames.normalize(q.text.take(300))
        if(text.isNotEmpty()) {
            val words=text.split(" ").distinct()
            val either=mutableListOf("instr(replace(g.label,' ',''),?)>0")
            args+=text.replace(" ","")
            if(words.size>1) {
                either+=words.joinToString(" AND ",prefix="(",postfix=")"){"instr(g.label,?)>0"}
                args+=words
            }
            clauses+=either.joinToString(" OR ",prefix="(",postfix=")")
        }
        initial?.takeIf(String::isNotBlank)?.let {
            val first=LiveNames.normalize(it).take(1)
            if(first.isNotEmpty()){clauses+="substr(g.label,1,1)=?";args+=first}
            else if(it=="#")clauses+="substr(g.label,1,1) NOT BETWEEN 'a' AND 'z'"
        }
        val select="FROM $from WHERE ${clauses.joinToString(" AND ")}"
        val total=db.rawQuery("SELECT COUNT(*) $select",args.toTypedArray(),signal).use {it.moveToFirst();it.getInt(0)}
        // Group 2 precedes Group 10, including on 0.14 snapshots.
        val order=if(names==null)"rtrim(g.label,'0123456789'),length(g.label),g.label,g.name" else "p.ordering"
        val sql="SELECT g.name,g.n $select ORDER BY $order LIMIT ${q.limit.coerceIn(1,200)} OFFSET ${q.offset.coerceAtLeast(0)}"
        return db.rawQuery(sql,args.toTypedArray(),signal).use {c->
            buildList {while(c.moveToNext())add(c.getString(0) to c.getInt(1))} to total
        }
    }
}
