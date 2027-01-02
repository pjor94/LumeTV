package it.lumetv.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** The media index is shared. Only VOD preferences, authorization and history are scoped. */
data class VideoProfile(
    val id:String, val name:String, val kids:Boolean=false,
    val allowedGroups:Map<String,Set<String>> = emptyMap()
) {
    fun allows(source:String,groups:Collection<String>):Boolean =
        !kids || allowedGroups[source]?.let {allowed->groups.any {it in allowed}}==true
}

class VideoProfiles private constructor(private val app:Context) {
    companion object {
        const val DEFAULT="default"
        private val instances=java.util.WeakHashMap<Context,VideoProfiles>()
        fun get(context:Context):VideoProfiles=synchronized(instances) {
            val app=context.applicationContext
            instances.getOrPut(app){VideoProfiles(app)}
        }
        internal fun storage(id:String):String {
            require(id==DEFAULT || runCatching {UUID.fromString(id).toString()==id}.getOrDefault(false))
            return if(id==DEFAULT)"lume" else "lume_video_$id"
        }
    }
    private val config=app.getSharedPreferences("lume_video_profiles",Context.MODE_PRIVATE)
    private fun read():List<VideoProfile> = buildList {
        add(VideoProfile(DEFAULT,config.getString("default_name",null) ?: "Principale"))
        val data=runCatching {JSONArray(config.getString("profiles",null) ?: "[]")}.getOrNull() ?: return@buildList
        for(i in 0 until data.length())runCatching {
            val item=data.getJSONObject(i)
            val id=item.getString("id")
            require(id!=DEFAULT);storage(id)
            val groups=item.getJSONObject("groups")
            val allowed=groups.keys().asSequence().associateWith {key->
                val names=groups.getJSONArray(key)
                (0 until names.length()).mapTo(linkedSetOf()){names.getString(it)}
            }
            add(VideoProfile(id,item.getString("name"),item.getBoolean("kids"),allowed))
        }
    }
    @Volatile private var profiles=read()
    private val initialId=config.getString("active",DEFAULT) ?: DEFAULT
    // Missing or malformed profile data cannot fall through to the adult preferences or history.
    private val current=MutableStateFlow(profiles.find {it.id==initialId}
        ?: VideoProfile(UUID(0L,0L).toString(),"Profilo bloccato",true))
    val active=current.asStateFlow()
    // An approval is valid only for this visit, even if the user reselects the same profile.
    @Volatile internal var selection=0L
        private set
    private val changes=MutableStateFlow(0L)
    val version=changes.asStateFlow()
    val prefs:SharedPreferences get()=preferences(active.value.id)
    private fun preferences(id:String)=app.getSharedPreferences(storage(id),Context.MODE_PRIVATE)
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener {_,key->
        if(key=="favorites" || key=="video_saved_series" || key=="vod14.collections" || key=="vod14.hiddenTitles" ||
            key==VideoSaves.DATES || key==VideoSaves.ORDER || key==null)changed()
    }
    init {prefs.registerOnSharedPreferenceChangeListener(listener)}
    @Synchronized internal fun changed(){changes.value++}
    fun list():List<VideoProfile> = profiles.toList()
    val hasPin get()=config.contains("hash")
    val lockSeconds get()=((config.getLong("blocked_until",0)-System.currentTimeMillis()+999)/1000).coerceIn(0L,60L)
    private fun hash(pin:String,salt:ByteArray):ByteArray {
        val spec=PBEKeySpec(pin.toCharArray(),salt,120_000,256)
        return try {SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded}
        finally {spec.clearPassword()}
    }
    /** Run PIN operations off the UI thread, including lockout persistence. */
    @Synchronized internal fun verify(pin:String):Boolean {
        if(!hasPin || lockSeconds>0)return false
        val match=runCatching {
            val salt=Base64.decode(config.getString("salt",""),Base64.NO_WRAP)
            val expected=Base64.decode(config.getString("hash",""),Base64.NO_WRAP)
            MessageDigest.isEqual(expected,hash(pin,salt))
        }.getOrDefault(false)
        val count=if(match)0 else config.getInt("attempts",0)+1
        config.edit().putInt("attempts",if(count>=5)0 else count)
            .putLong("blocked_until",if(count>=5)System.currentTimeMillis()+60_000 else 0).commit()
        return match
    }
    @Synchronized internal fun setPin(pin:String,previous:String?=null) {
        check(!active.value.kids && (!hasPin || verify(previous.orEmpty())))
        require(pin.matches(Regex("[0-9]{4,8}")))
        val salt=ByteArray(16).also {SecureRandom().nextBytes(it)}
        check(config.edit().putString("salt",Base64.encodeToString(salt,Base64.NO_WRAP))
            .putString("hash",Base64.encodeToString(hash(pin,salt),Base64.NO_WRAP)).commit())
    }
    private fun persist(next:List<VideoProfile>) {
        val data=JSONArray()
        next.drop(1).forEach {profile->
            val groups=JSONObject()
            profile.allowedGroups.forEach {(source,names)->groups.put(source,JSONArray(names.toList()))}
            data.put(JSONObject().put("id",profile.id).put("name",profile.name).put("kids",profile.kids).put("groups",groups))
        }
        check(config.edit().putString("profiles",data.toString()).putString("default_name",next.first().name).commit())
        profiles=next
        current.value=profiles.first {it.id==active.value.id}
        changed()
    }
    @Synchronized internal fun save(name:String,kids:Boolean,groups:Map<String,Set<String>> = emptyMap(),id:String?=null):VideoProfile {
        check(!active.value.kids)
        val label=name.trim()
        require(label.length in 1..36 && profiles.none {it.id!=id && it.name.equals(label,true)})
        require(if(id==null)profiles.size<10 else profiles.any {it.id==id && it.kids==kids})
        if(kids)require(hasPin)
        val profile=VideoProfile(id ?: UUID.randomUUID().toString(),label,kids,if(kids)groups.mapValues {it.value.toSet()} else emptyMap())
        persist(if(id==null)profiles+profile else profiles.map {if(it.id==id)profile else it})
        return profile
    }
    private val switching=Mutex()
    internal suspend fun select(id:String,pin:String?=null):Boolean=switching.withLock {
        val previous=active.value
        if(id==previous.id)return true
        if(profiles.none {it.id==id})return false
        if(previous.kids && !verify(pin.orEmpty()))return false
        // Stop and drain before changing the database. Never hold the profile monitor while
        // awaiting playback on the main thread or the serialized history writer.
        PersonalPlaybackStore.get(app).finishVideoBeforeSwitch()
        RakutenProgress.get(app).flush()
        activate(id,previous)
    }
    @Synchronized private fun activate(id:String,previous:VideoProfile):Boolean {
        val next=profiles.firstOrNull {it.id==id} ?: return false
        if(previous!=active.value)return false
        if(!config.edit().putString("active",id).commit())return false
        selection++
        RakutenWatchNext.clear(app)
        OnlineSettings.get(app).endVisit()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        PersonalPlaybackStore.get(app).switchProfile(next.id)
        current.value=next
        prefs.registerOnSharedPreferenceChangeListener(listener)
        changed()
        return true
    }
    @Synchronized internal fun delete(id:String) {
        require(!active.value.kids && id!=DEFAULT && id!=active.value.id && profiles.any {it.id==id})
        persist(profiles.filterNot {it.id==id})
        preferences(id).edit().clear().commit()
        val categories=app.getSharedPreferences("video-category-order",Context.MODE_PRIVATE)
        val editor=categories.edit()
        categories.all.keys.filter {it.startsWith("$id.")}.forEach {editor.remove(it)}
        editor.commit()
        PersonalPlaybackStore.get(app).deleteProfile(id)
        RakutenProgress.get(app).deleteProfile(id)
    }
}
