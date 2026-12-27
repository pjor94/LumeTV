package it.lumetv.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import it.lumetv.core.VodKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VideoCompactIndexTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()
    private val store get()=PersonalPlaylistStore(File(context.filesDir,"personal-playlists"))
    private val input get()=buildString {
        appendLine("#EXTM3U")
        repeat(23) { i ->
            val category=if(i%2==0)"Cinema" else "VOD · Cinema"
            appendLine("""#EXTINF:90 type="movie" group-title="$category" year="2021" genre="Azione;Avventura" plot="Prima <b>parte</b> $i" poster="https://example.org/$i.jpg" backdrop="https://example.org/b$i.jpg",Film""")
            appendLine("https://example.org/movie/$i.mp4")
        }
        repeat(2) {i->
            appendLine("""#EXTINF:60 type="series" group-title="Serie",Orbita S01E0${i+1}""")
            appendLine("https://example.org/series/$i.mp4")
        }
    }.toByteArray()

    @Before fun reset() {
        store.directory.deleteRecursively()
        context.getSharedPreferences("lume",0).edit().clear().commit()
    }

    private fun <T> open(id:String,block:(SQLiteDatabase)->T)=
        SQLiteDatabase.openDatabase(store.file(id).path,null,SQLiteDatabase.OPEN_READWRITE).use(block)

    @Test fun detailsAreFetchedFromRecordsOnlyForTheRequestedRows()=runTest {
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Film",repo.prepareFile(input))
        val query=VideoQuery(source=id,kind=VodKind.MOVIE,details=false)
        val lean=repo.videos(query).rows
        assertEquals(23,lean.size)
        assertTrue(lean.all { it.description.isEmpty() && it.groups.isEmpty() && it.genres.isEmpty() })
        open(id) { db ->
            db.rawQuery("PRAGMA table_info(video_metadata)",null).use {c->
                while(c.moveToNext())assertFalse(c.getString(1) in setOf("description","groups_json","genres","poster","backdrop"))
            }
            db.rawQuery("SELECT COUNT(*) FROM video_titles WHERE group_id=0 AND display_key IS NULL",null).use {c->
                c.moveToFirst();assertEquals(23,c.getInt(0))
            }
        }
        val detail=repo.videoDetails(lean[13])!!
        assertEquals("Prima parte 13",detail.description)
        assertEquals(listOf("Azione","Avventura"),detail.genres)
        assertEquals(listOf("VOD · Cinema"),detail.groups)
        assertEquals(23,repo.videoCategories(query).single().count)
        // The title window must not touch the stream or inflate a whole page of metadata.
        open(id) {db->db.execSQL("UPDATE records SET payload=X'00' WHERE position=0")}
        repo.clearVideoReadCache()
        assertEquals(lean,repo.videos(query).rows)
        assertEquals(detail,repo.videoDetails(lean[13]))
    }

    @Test fun numericTiesAndLegacyIdsGiveTheSameOrderAcrossSourcesAndPages()=runTest {
        val repo=PersonalPlaylistRepository(context)
        val first=repo.save("Prima",repo.prepareFile(input))
        val second=repo.save("Seconda",repo.prepareFile(input))
        val films=VideoQuery(kind=VodKind.MOVIE)
        val original=repo.videos(films).rows
        val expected=original.sortedWith(compareBy(VideoItem::source, VideoItem::id))
        assertEquals(46,expected.size)
        assertEquals(expected,repo.videos(films.copy(order=VideoOrder.TITLE)).rows)
        legacyTitles(first)
        val updated=PersonalPlaylistRepository(context)
        for(order in listOf(VideoOrder.TITLE,VideoOrder.TITLE_DESC,VideoOrder.ADDED)) {
            val ordered=updated.videos(films.copy(order=order,source=first)).rows
            assertEquals(expected.filter {it.source==first},ordered)
        }
        val pages=(0 until 46 step 7).flatMap {
            updated.videos(films.copy(order=VideoOrder.TITLE,limit=7,offset=it)).rows
        }
        assertEquals(expected,pages)
        for(id in listOf(first,second)) {
            val episodes=updated.videos(VideoQuery(source=id,kind=VodKind.EPISODE)).rows.single()
            assertEquals(2,updated.videoDetails(episodes)!!.episodes)
            assertEquals(23,updated.videoCategories(films.copy(source=id)).single().count)
            assertEquals(listOf(VideoYearCount(2021,23)),updated.videoYears(films.copy(source=id)))
        }
        open(first){db->
            db.rawQuery("SELECT value FROM metadata WHERE key='video-index'",null).use {c->
                assertTrue(c.moveToFirst());assertEquals("6",c.getString(0))
            }
        }
    }

    @Test fun mixedSchemasKeepMovieEditionsAndOnlyShowPermittedGroupsToChildren()=runTest {
        val fixture="""#EXTM3U
            #EXTINF:90 type="movie" tmdb-id="12" group-title="Famiglia;Privato" plot="Bimbi",Sogno
            https://example.org/movie/first.mp4
            #EXTINF:90 type="movie" tmdb-id="12" group-title="Privato" plot="Extra",Sogno UHD
            https://example.org/movie/second.mp4
            #EXTINF:90 type="movie" group-title="Privato",Titolo escluso
            https://example.org/movie/third.mp4
        """.trimIndent().replace("            ","").toByteArray()
        val repo=PersonalPlaylistRepository(context)
        val first=repo.save("Prima",repo.prepareFile(fixture))
        val second=repo.save("Seconda",repo.prepareFile(fixture))
        val movies=VideoQuery(kind=VodKind.MOVIE)
        assertEquals(3,repo.videos(movies).total)
        legacyTitles(first)
        val current=PersonalPlaylistRepository(context)
        val all=current.videos(movies)
        assertEquals(3,all.total)
        val edition=all.rows.single {it.versionKey.isNotEmpty()}
        assertEquals(4,edition.versions)
        assertEquals(4,current.videos(VideoQuery(versionKey=edition.versionKey)).total)
        val profiles=VideoProfiles.get(context)
        profiles.setPin("3268")
        val child=profiles.save("Bimbi",true,mapOf(first to setOf("Famiglia"),second to setOf("Famiglia")))
        assertTrue(profiles.select(child.id))
        try {
            val movie=current.videos(movies).rows.single()
            assertEquals(2,movie.versions)
            assertEquals(listOf("Famiglia"),movie.groups)
            assertEquals("Bimbi",movie.description)
            assertEquals(0,current.videos(movies.copy(text="escluso")).total)
            assertEquals(2,current.videos(VideoQuery(versionKey=edition.versionKey)).total)
            assertEquals(listOf("Famiglia"),current.videoCategories(movies).map {it.name})
        } finally { assertTrue(profiles.select(VideoProfiles.DEFAULT,"3268")) }
    }

    @Test fun losslessStorageConversionReusesThePreviousMetadataAndGenreRows()=runTest {
        val repo=PersonalPlaylistRepository(context)
        val id=repo.save("Prima",repo.prepareFile(input))
        val films=VideoQuery(source=id,kind=VodKind.MOVIE,genre="Azione")
        assertEquals(23,repo.videos(films).total)
        legacyTitles(id)
        val stored=store.read(id)!!
        val original=store.file(id)
        val draft=File(store.directory,".draft-compact.sqlite")
        original.copyTo(draft)
        SQLiteDatabase.openDatabase(draft.path,null,SQLiteDatabase.OPEN_READWRITE).use {db->
            db.execSQL("DELETE FROM metadata WHERE key='video-index'")
            val payload=db.rawQuery("SELECT payload FROM records WHERE position=1",null).use {c->
                c.moveToFirst();PlaylistPayload.read(c,0)
            }
            // Encode the same JSON in the alternate storage representation.
            db.execSQL("UPDATE records SET payload=CASE WHEN typeof(payload)='text' THEN ? ELSE ? END WHERE position=1",
                arrayOf(PlaylistPayload.encode(payload),payload))
        }
        val counts=mutableListOf<Int>()
        VideoCatalogIndex.build(store,stored,draft,{}, {_,n,_->counts+=n},previous=original,identicalSource=true)
        assertEquals(listOf(0,25),counts)
        SQLiteDatabase.openDatabase(draft.path,null,SQLiteDatabase.OPEN_READONLY).use {db->
            db.rawQuery("SELECT COUNT(*) FROM video_genre_items WHERE genre='Azione'",null).use {c->
                c.moveToFirst();assertEquals(23,c.getInt(0))
            }
        }
        draft.delete()
    }

    // The old layout stores text kinds, full display keys and ID strings as tie-breakers.
    private fun legacyTitles(id:String)=open(id) { db ->
        db.execSQL("CREATE TABLE old_titles AS SELECT t.scope,t.group_id,m.display_key,m.id,m.kind,t.position,t.episodes,t.sort_title,t.added,t.catalog_year,t.version_key FROM video_titles t JOIN video_items m ON m.position=t.position")
        db.execSQL("DROP TABLE video_titles")
        db.execSQL("ALTER TABLE old_titles RENAME TO video_titles")
        for((name,columns) in mapOf("year" to "catalog_year,position,kind","kind" to "kind,position,id",
            "title" to "sort_title COLLATE NOCASE,id,kind","added" to "added DESC,id,kind")) {
            db.execSQL("CREATE INDEX video_title_$name ON video_titles(scope,group_id,$columns)")
        }
        db.execSQL("CREATE INDEX video_title_key ON video_titles(scope,group_id,display_key) WHERE kind='EPISODE'")
        val json=db.rawQuery("SELECT rowid,payload FROM records",null).use {c->buildList {
            while(c.moveToNext())add(c.getLong(0) to PlaylistPayload.read(c,1))
        }}
        for((row,text) in json)db.execSQL("UPDATE records SET payload=? WHERE rowid=?",arrayOf<Any>(text,row))
        db.execSQL("UPDATE metadata SET value='6' WHERE key='video-index'")
    }
}
