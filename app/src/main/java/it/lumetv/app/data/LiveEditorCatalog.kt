package it.lumetv.app.data

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import it.lumetv.core.Channel
import it.lumetv.core.MediaKind
import it.lumetv.core.PlaylistContentKind

/** One cancellable pass over channel labels only. No Channel objects or URLs for 200k rows. */
internal fun PersonalPlaylistStore.numberingPreview(
    stored:PlaylistStored, reference:List<Channel>, region:String?, skip:Set<String>, signal:CancellationSignal
):List<ItalianNumbering.Pick> {
    if(stored.settings.contentOverride==PlaylistContentKind.VOD)return emptyList()
    val wizard=ItalianNumbering(reference,region)
    val live=if(stored.settings.contentOverride==null)" AND content='LIVE'" else ""
    SQLiteDatabase.openDatabase(file(stored.source.id).path,null,SQLiteDatabase.OPEN_READONLY).use {db->
        db.rawQuery("SELECT id,name,number FROM records WHERE active=1 AND kind='TV'$live ORDER BY position",null,signal).use {cursor->
            while(cursor.moveToNext()){
                if(cursor.position%128==0)signal.throwIfCanceled()
                val id=cursor.getString(0)
                if(id !in skip)wizard.accept(id,cursor.getString(1),if(cursor.isNull(2))null else cursor.getInt(2))
            }
        }
    }
    return wizard.result()
}

/** One source at a time. Never include a user-hidden channel or a delayed/other regional edition. */
internal suspend fun ChannelRepository.liveVariants(channel:Channel):List<Channel> {
    if(channel.isVod || channel.isRadio || personalization.isHidden(channel))return emptyList()
    val current=if(channel.isPersonal)personal.channel(channel.id,channel.sourceId)
        else backupBuiltins().firstOrNull {it.id==channel.id}
    if(current==null || current.isRadio || current.isVod)return emptyList()
    val key=LiveMatching.base(current.name).takeIf {it.isNotBlank()} ?: return listOf(current)
    val rows=if(current.isPersonal)personal.catalog(PersonalCatalogQuery(
        source=current.sourceId,kind=MediaKind.TV,variantKey=key,includeVariants=true
    )).rows else personalization.visible(backupBuiltins()).filter {it.sourceId==current.sourceId &&
            !it.isVod && !it.isRadio && LiveMatching.base(it.name)==key}
    return (listOf(current)+rows).distinctBy {it.id}.sortedByDescending {LiveMatching.quality(it.name)}
}
