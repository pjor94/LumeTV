package it.lumetv.app.data

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Both keys are indexed by VideoItem.key. A legacy favorite has no invented date. */
internal object VideoSaves {
    const val DATES="vod14.savedAt"
    const val ORDER="vod14.savedOrder"
    private var last:String?=null
    private var parsed:Map<String,Long> = emptyMap()
    private var lastOrder:String?=null
    private var ordered:List<String> = emptyList()

    @Synchronized fun order(prefs:SharedPreferences):List<String> {
        val raw=prefs.getString(ORDER,null) ?: return emptyList()
        if(lastOrder===raw)return ordered
        val values=runCatching {JSONArray(raw)}.getOrNull() ?: return emptyList()
        ordered=List(values.length()){values.optString(it)}.filter(String::isNotBlank).distinct()
        lastOrder=raw
        return ordered
    }

    @Synchronized fun dates(prefs:SharedPreferences):Map<String,Long> {
        val raw=prefs.getString(DATES,null) ?: return emptyMap()
        if(last===raw)return parsed
        val values=runCatching {JSONObject(raw)}.getOrNull() ?: return emptyMap()
        parsed=buildMap {
            for(key in values.keys())values.optLong(key).takeIf {it>0L}?.let {put(key,it)}
        }
        last=raw
        return parsed
    }

    /** Stage date/order and membership in the same preference edit. */
    fun change(prefs:SharedPreferences,editor:SharedPreferences.Editor,key:String,added:Boolean) {
        val values=JSONObject(dates(prefs))
        if(added)values.put(key,System.currentTimeMillis()) else values.remove(key)
        if(values.length()==0)editor.remove(DATES) else editor.putString(DATES,values.toString())
        if(added)return
        val previous=order(prefs)
        if(key !in previous)return
        val next=previous-key
        if(next.isEmpty())editor.remove(ORDER) else editor.putString(ORDER,JSONArray(next).toString())
    }
}
