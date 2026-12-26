package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase

/**
 * XMLTV matching for large lists. Android may have very little heap left while a
 * decoder is running. Keep aliases, ambiguous matches and candidate IDs in SQLite
 * instead of retaining one Kotlin object graph per entry. Tables die with the draft.
 */
internal class LiveGuideMatcher(private val db:SQLiteDatabase) : AutoCloseable {
    init {
        db.execSQL("CREATE TEMP TABLE aliases(name TEXT PRIMARY KEY,xml TEXT)")
        db.execSQL("""CREATE TEMP TRIGGER ambiguous BEFORE INSERT ON aliases
            WHEN EXISTS(SELECT 1 FROM aliases WHERE name=NEW.name AND xml<>NEW.xml)
            BEGIN UPDATE aliases SET xml=NULL WHERE name=NEW.name; END""")
        db.execSQL("CREATE TEMP TABLE possible(channel TEXT NOT NULL,priority INTEGER NOT NULL,xml TEXT NOT NULL,shift INTEGER NOT NULL,PRIMARY KEY(channel,priority))")
        db.execSQL("CREATE INDEX temp.wanted ON possible(xml)")
    }
    private val alias = db.compileStatement("INSERT OR IGNORE INTO aliases(name,xml) VALUES(?,?)")
    private val wanted = db.compileStatement("SELECT EXISTS(SELECT 1 FROM possible WHERE xml=?)")
    private var prepared=false

    fun name(value:String, xml:String) {
        if (value.isBlank()) return
        alias.bindString(1,PersonalGuideStore.normalized(value))
        alias.bindString(2,xml)
        alias.executeInsert()
    }
    fun prepare(input:PersonalGuideInput,url:String,feed:Int,manual:Map<String,GuideMapping>,active:()->Unit) {
        if (prepared) return
        prepared=true
        db.compileStatement("INSERT INTO possible VALUES(?,?,?,?)").use { direct ->
            db.compileStatement("""INSERT INTO possible SELECT ?,?,xml,? FROM aliases WHERE name=? AND xml IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM channels WHERE id=?)""").use { fallback ->
                requireNotNull(input.stream).invoke(url,active) { candidate ->
                    val choice=manual[candidate.id]
                    if (choice==null || choice.feed==feed) {
                        val xml=choice?.xmlId ?: candidate.tvgId
                        if (xml.isNotBlank()) {
                            direct.bindString(1,candidate.id); direct.bindLong(2,0)
                            direct.bindString(3,xml); direct.bindLong(4,candidate.shift)
                            direct.executeInsert()
                        }
                        if (choice==null) {
                            fun byName(name:String,priority:Long) {
                                if (name.isBlank()) return
                                fallback.bindString(1,candidate.id); fallback.bindLong(2,priority)
                                fallback.bindLong(3,candidate.shift); fallback.bindString(4,PersonalGuideStore.normalized(name))
                                fallback.bindString(5,xml); fallback.executeInsert()
                            }
                            byName(candidate.tvgName,1)
                            if (candidate.name!=candidate.tvgName) byName(candidate.name,2)
                        }
                    }
                }
            }
        }
    }
    fun wanted(xml:String):Boolean {
        wanted.bindString(1,xml)
        return wanted.simpleQueryForLong()!=0L
    }
    fun bind() {
        // Each earlier assignment wins. An ID with no programmes never hides an eligible name match.
        for (priority in 0..2) db.execSQL("""INSERT OR IGNORE INTO bindings
            SELECT channel,xml,shift FROM possible c WHERE priority=$priority
            AND EXISTS (SELECT 1 FROM programmes p WHERE p.xml=c.xml)""")
    }
    override fun close() { alias.close(); wanted.close() }
}
