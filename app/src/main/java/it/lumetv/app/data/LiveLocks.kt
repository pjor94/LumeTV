package it.lumetv.app.data

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import it.lumetv.core.BUILTIN_TV_SOURCE
import it.lumetv.core.Channel
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Device-local controls for live television. PIN material never leaves this installation. */
internal class LiveLocks(context: Context) {
    private val app=context.applicationContext
    private val prefs=app.getSharedPreferences("live_controls",Context.MODE_PRIVATE)
    private val edits=LiveEdits(app)
    private fun source(id:String)=if(id==BUILTIN_TV_SOURCE)"builtin" else id
    private fun ids(id:String,group:Boolean)=source(id)+if(group)"/groups" else "/channels"
    private fun keys(id:String,group:Boolean)=prefs.getStringSet(ids(id,group),emptySet()).orEmpty()
    val configured get()=prefs.contains("hash")
    fun hasLocks(id:String)=keys(id,true).isNotEmpty() || keys(id,false).isNotEmpty()
    fun remove(source:String) {
        prefs.edit().remove(ids(source,true)).remove(ids(source,false)).apply()
    }
    fun groupLocked(source:String,group:String)=group in keys(source,true)
    fun channelLocked(channel:Channel)=channel.id in keys(channel.sourceId,false)
    fun locked(channel:Channel):Boolean {
        if(channel.isVod || channel.isRadio)return false
        val restricted=keys(channel.sourceId,false)
        if(restricted.isNotEmpty() && (channel.id in restricted ||
            edits.entry(channel.sourceId,channel.id).variant in restricted))return true
        val names=keys(channel.sourceId,true)
        if(names.isEmpty())return false
        return channel.groups.any(names::contains) || (!channel.isPersonal && channel.family in names) ||
            edits.apply(channel).groups.any(names::contains)
    }
    fun toggle(source:String,name:String,group:Boolean):Boolean {
        check(configured)
        val current=keys(source,group)
        val enable=name !in current
        prefs.edit().putStringSet(ids(source,group),if(enable)current+name else current-name).apply()
        return enable
    }
    val waitSeconds:Long get()=((prefs.getLong("next",0)-System.currentTimeMillis()+999)/1000).coerceIn(0,300)
    private fun derive(pin:String,salt:ByteArray):ByteArray {
        val spec=PBEKeySpec(pin.toCharArray(),salt,150_000,256)
        return try {SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded}
        finally {spec.clearPassword()}
    }
    fun set(pin:String,previous:String?=null)=synchronized(guard) {
        require(pin.matches(Regex("[0-9]{4,8}")))
        if(configured && !verify(previous.orEmpty()))return@synchronized false
        val salt=ByteArray(24).also {SecureRandom().nextBytes(it)}
        prefs.edit().putString("salt",Base64.encodeToString(salt,Base64.NO_WRAP))
            .putString("hash",Base64.encodeToString(derive(pin,salt),Base64.NO_WRAP))
            .remove("next").remove("attempts").commit()
    }
    fun verify(pin:String):Boolean=synchronized(guard) {
        if(!configured || waitSeconds>0)return@synchronized false
        val ok=pin.matches(Regex("[0-9]{4,8}")) && MessageDigest.isEqual(
            Base64.decode(prefs.getString("hash",""),Base64.NO_WRAP),
            derive(pin,Base64.decode(prefs.getString("salt",""),Base64.NO_WRAP)))
        val n=if(ok)0 else prefs.getInt("attempts",0)+1
        val cooldown=if(n<5)0L else System.currentTimeMillis()+minOf(300_000L,30_000L*(n-4))
        prefs.edit().putInt("attempts",n).putLong("next",cooldown).apply()
        ok
    }
    /** A single request for the service, also covering external controllers and numeric tuning. */
    fun grant(channel:Channel)=synchronized(guard) {
        approved=channel.sourceId to channel.id
        expires=SystemClock.elapsedRealtime()+10_000L
    }
    fun permit(channel:Channel):Boolean {
        if(!locked(channel))return true
        return synchronized(guard) {
            val ok=approved==(channel.sourceId to channel.id) && SystemClock.elapsedRealtime()<expires
            approved=null
            ok
        }
    }
    companion object {
        private val guard=Any()
        private var approved:Pair<String,String>?=null
        private var expires=0L
    }
}
