package it.lumetv.app.ui

import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.data.*
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.VodKind
import it.lumetv.core.VodMediaType
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/** Suggestions require an existing playlist entry or an active service reference in this catalogue. */
internal class VideoDiscovery(
    private val activity:ComponentActivity,
    private val scope:CoroutineScope,
    private val repository:PersonalPlaylistRepository,
    private val artwork:VideoArtworkRepository,
    private val mobile:Boolean,
    private val browse:(VideoQuery,String)->Unit,
    private val details:(VideoItem)->Unit,
    private val catalog: OnlineCatalog? = null,
    private val openTitle: ((VideoEntry.Card) -> Unit)? = null,
    private val allowedLists: Set<String>? = null,
    private val providers: Set<OnlineSource>? = null
) : LinearLayout(activity) {
    private var key:Any?=null
    private var job:Job?=null
    private val lists=mutableListOf<RecyclerView>()
    private var pending:(()->Unit)?=null
    // Keep an identity, not a child view or bitmap, while another detail or grid is open.
    private var returnTo:String?=null
    private val profiles = VideoProfiles.get(activity)
    private val services = OnlineSettings.get(activity)
    private val filmography = LinearLayout(activity).apply { orientation = VERTICAL }
    private val suggestions = LinearLayout(activity).apply { orientation = VERTICAL }
    private var known: VideoDiscoveryCatalog? = null
    private var selectedPerson: Int? = null
    private var visit = -1L
    private val hasLibrary get() = repository.videoSources.value.any {allowedLists?.contains(it)!=false}

    init {
        tag="video_cast"
        orientation=VERTICAL
        visibility=GONE
        clipChildren=false
    }

    private fun title(value:String, container:LinearLayout=this, button:String="Mostra tutto", action:(()->Unit)?=null) {
        val heading=TvStyle.text(activity,value,if(mobile)19f else 21f,bold=true).apply {
            maxLines=2
            ellipsize=TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this,true)
        }
        val row=LinearLayout(activity).apply {
            gravity=Gravity.CENTER_VERTICAL
            addView(heading,LayoutParams(0,-2,1f))
            if(action!=null)addView(CatalogPanelStyle.button(activity,mobile,button){
                returnTo="all:$value"
                action()
            }.apply {
                contentDescription="$button, $value"
                if(returnTo=="all:$value")post {
                    if(isShown && returnTo=="all:$value"){
                        returnTo=null
                        if(!mobile)requestFocus()
                    }
                }
            })
        }
        container.addView(row,LayoutParams(-1,-2).apply {topMargin=activity.dp(16)})
        visibility=VISIBLE
    }

    private fun horizontal(content:RecyclerView.Adapter<*>,anchors:List<String>,container:LinearLayout=this) {
        val list=RecyclerView(activity).apply {
            layoutManager=LinearLayoutManager(activity,RecyclerView.HORIZONTAL,false)
            itemAnimator=null
            adapter=content
            clipToPadding=false
            setPadding(0,activity.dp(6),0,activity.dp(6))
        }
        lists+=list
        container.addView(list,LayoutParams(-1,-2))
        val saved=returnTo ?: return
        val position=anchors.indexOf(saved)
        if(position<0)return
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position,0)
        list.addOnLayoutChangeListener(object:View.OnLayoutChangeListener {
            override fun onLayoutChange(view:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int) {
                if(returnTo!=saved || !list.isShown)return
                val card=list.findViewHolderForAdapterPosition(position)?.itemView ?: return
                list.removeOnLayoutChangeListener(this)
                returnTo=null
                if(!mobile)card.post {if(card.isShown)card.requestFocus()}
            }
        })
    }

    private fun showTitles(label:String, query:VideoQuery, items:List<VideoItem>) {
        if(items.isEmpty())return
        title(label) {browse(query,label)}
        val visible=items.take(10)
        horizontal(VideoPosterAdapter(activity,mobile,artwork,if(mobile)108 else 122,choose={item->
            returnTo="title:${item.key}"
            details(item)
        }).also {it.items=visible},visible.map {"title:${it.key}"})
    }

    fun bind(item:VideoItem, metadata:TmdbMetadata?, editions:List<VideoItem> = emptyList()) {
        val excluded=editions.mapTo(hashSetOf(item.previewIdentity())) { it.previewIdentity() }
        val signature=listOf(item.key,item.genres,item.groups,metadata,repository.videoCatalogVersion.value,excluded)
        if(signature==key)return
        clear()
        key=signature
        visit=profiles.selection
        val people=metadata?.displayPeople().orEmpty()
        val cast = People(people)
        if(people.isNotEmpty()) {
            title(if(metadata?.type==VodMediaType.TV)"Cast e ideazione" else "Cast e regia")
            horizontal(cast,people.map {it.anchor()})
        }
        val discover = catalog != null && openTitle != null && metadata != null && !profiles.active.value.kids
        if (discover) {
            addView(filmography, LayoutParams(-1, -2))
            addView(suggestions, LayoutParams(-1, -2))
        }
        val genre=item.genres.firstOrNull() ?: metadata?.genres?.firstOrNull()
        val group=item.groups.firstOrNull {it!=VIDEO_ARRIVALS_GROUP}
        if(!discover && metadata?.collectionId==null && metadata?.relatedIds.isNullOrEmpty() && genre==null && group==null)return
        pending={
            job=scope.launch {
                // Yield first layout and playback focus before querying optional rows.
                delay(240)
                if (discover) launch {
                    combine(profiles.active, services.enabled, repository.videoMetadata.updates, catalog.updates) { _, _, _, _ -> Unit }
                        .collectLatest {
                            removeRows(filmography)
                            removeRows(suggestions)
                            if (known != null) {
                                known = null
                                cast.refreshActions()
                            }
                            if (!canDiscover()) return@collectLatest
                            val loaded = VideoDiscoveryCatalog.load(metadata, catalog.matchedTitles(repository.videoMetadata,providers), repository.videoMetadata, ::allowed)
                            if (!canDiscover()) return@collectLatest
                            known = loaded
                            cast.refreshActions()
                            people.firstOrNull { it.id != null && it.id == selectedPerson }?.let { showPerson(it) }
                            for ((label, matches) in loaded.suggestions()) showServices(suggestions, label, matches)
                        }
                }
                if (!hasLibrary) return@launch
                val seen=excluded.toMutableSet()
                val type=item.kind
                suspend fun titles(query:VideoQuery):List<VideoItem> {
                    return try {
                        // Only the small, decorated preview is considered. Avoid a history join
                        // and an exact count for every row below the title.
                        repository.videoPreview(query.copy(sources=allowedLists)).rows.asSequence()
                            // A saga stays in chronological order, including earlier films.
                            .filterNot { query.collectionId == null && (it.completed || it.hiddenFromContinue) }
                            .filter { seen.add(it.previewIdentity()) }
                            .take(10).toList()
                    } catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){emptyList()}
                }
                metadata?.collectionId?.let {id->
                    val query=VideoQuery(kind=VodKind.MOVIE,collectionId=id,details=false,order=VideoOrder.YEAR_ASC)
                    val matches=titles(query)
                    val label=metadata.collectionName.ifBlank {"Altri film della saga"}
                    showTitles(label,query,matches)
                }
                if(!metadata?.relatedIds.isNullOrEmpty()) {
                    val query=VideoQuery(kind=type,tmdbIds=metadata.relatedIds,details=false)
                    val matches=titles(query)
                    if(matches.isNotEmpty()) {
                        showTitles("Simili nelle tue liste",query,matches)
                        return@launch
                    }
                }
                val query=when {
                    genre!=null -> VideoQuery(kind=type,genre=genre,details=false)
                    group!=null -> VideoQuery(kind=type,group=group,details=false)
                    else -> return@launch
                }
                showTitles("Altri titoli · ${genre ?: group}",query,titles(query))
            }
        }
        if(isAttachedToWindow)start()
    }

    private fun canDiscover() = visit == profiles.selection && !profiles.active.value.kids &&
        repository.videoMetadata.enabled

    private fun allowed(title: OnlineTitle) = canDiscover() && title.sources.all {services.active(it) && providers?.contains(it)!=false}

    private fun removeRows(container: LinearLayout) {
        for (i in 0 until container.childCount) {
            val list = container.getChildAt(i) as? RecyclerView ?: continue
            list.adapter = null
            lists.remove(list)
        }
        container.removeAllViews()
    }

    private fun showServices(container: LinearLayout, label: String, matches: List<DiscoveredTitle>,
                             personal: (() -> Unit)? = null) {
        val visible = matches.filter { allowed(it.title) }
        if (visible.isEmpty()) return
        title(label, container, "Nelle mie liste", personal)
        horizontal(Services(visible), visible.map { it.anchor }, container)
    }

    private fun browsePerson(person: TmdbPerson) {
        returnTo = person.anchor()
        browse(VideoQuery(person=person.name,personId=person.id,details=false),person.name)
    }

    private fun showPerson(person: TmdbPerson, clicked: Boolean = false) {
        val matches = known?.withPerson(person).orEmpty().filter { allowed(it.title) }
        if (matches.isEmpty()) {
            if (clicked && hasLibrary) browsePerson(person)
            return
        }
        selectedPerson = person.id
        removeRows(filmography)
        showServices(filmography, "Altri titoli con ${person.name}", matches,
            if (hasLibrary) ({ browsePerson(person) }) else null)
        if (clicked) filmography.post {
            if (!filmography.isShown) return@post
            if (mobile) filmography.requestRectangleOnScreen(android.graphics.Rect(0, 0, filmography.width, filmography.height))
            else (filmography.getChildAt(1) as? RecyclerView)?.requestFocus()
        }
    }

    private fun start() {pending?.invoke();pending=null}
    override fun onAttachedToWindow() {super.onAttachedToWindow();start()}
    override fun onDetachedFromWindow() {super.onDetachedFromWindow();clear()}
    fun clear() {
        pending=null
        job?.cancel();job=null
        lists.forEach {it.adapter=null}
        lists.clear()
        known=null
        filmography.removeAllViews()
        suggestions.removeAllViews()
        removeAllViews()
        key=null
        visibility=GONE
    }

    private inner class Portrait(poster:Boolean=false) : RecyclerView.ViewHolder(LinearLayout(activity).apply {
        orientation=VERTICAL
        gravity=Gravity.CENTER_HORIZONTAL
        isFocusable=true
        isClickable=true
        layoutParams=RecyclerView.LayoutParams(activity.dp(if(mobile)111 else 133),-2)
        setPadding(activity.dp(6),activity.dp(8),activity.dp(6),activity.dp(8))
        TvStyle.buttonSemantics(this)
        background=StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),TvStyle.rounded(TvStyle.surface,activity.dp(12).toFloat(),TvStyle.white,activity.dp(2)))
            addState(intArrayOf(android.R.attr.state_pressed),TvStyle.rounded(TvStyle.raised,activity.dp(12).toFloat()))
        }
    }) {
        var request:Job?=null
        val initials=TvStyle.text(activity,"",21f,TvStyle.accent,true).apply {gravity=Gravity.CENTER}
        val picture=ImageView(activity).apply {scaleType=ImageView.ScaleType.CENTER_CROP}
        val name=TvStyle.text(activity,"",14f,bold=true).apply {maxLines=2;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER}
        val role=TvStyle.text(activity,"",12f,TvStyle.muted).apply {maxLines=2;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER}
        init {
            val size=activity.dp(if (poster) { if(mobile)98 else 120 } else if(mobile)74 else 84)
            val photo=FrameLayout(activity).apply {
                background=TvStyle.rounded(TvStyle.raised,if(poster)activity.dp(9).toFloat() else size/2f)
                clipToOutline=true
                addView(initials,FrameLayout.LayoutParams(-1,-1))
                addView(picture,FrameLayout.LayoutParams(-1,-1))
            }
            (itemView as LinearLayout).apply {
                addView(photo,LayoutParams(size,if(poster)size*3/2 else size))
                addView(name,LayoutParams(-1,-2).apply {topMargin=activity.dp(7)})
                addView(role,LayoutParams(-1,-2).apply {topMargin=activity.dp(3)})
                listOf(photo,name,role).forEach {it.importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS}
            }
        }
    }

    private inner class Services(private val rows: List<DiscoveredTitle>) : RecyclerView.Adapter<Portrait>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Portrait(poster = true)
        override fun onBindViewHolder(holder: Portrait, position: Int) {
            val row = rows[position]
            val title = row.title
            val sources = title.sources.joinToString(" · ") { it.label }
            holder.name.text = title.title
            holder.role.text = sources
            holder.initials.text = title.title.take(1).uppercase()
            holder.itemView.contentDescription = "${title.title}, $sources"
            holder.itemView.setOnClickListener {
                if (allowed(title)) {
                    returnTo = row.anchor
                    openTitle?.invoke(VideoEntry.Card(online = title))
                }
            }
            holder.picture.setImageDrawable(null)
            holder.request?.cancel()
            holder.request = scope.launch {
                if (!allowed(title)) return@launch
                val bitmap = OnlineArtwork.bitmap(title, wide = false, context = activity, extra = row.metadata)
                if (isActive && allowed(title)) holder.picture.setImageBitmap(bitmap)
            }
        }
        override fun onViewRecycled(holder: Portrait) {
            holder.request?.cancel()
            holder.picture.setImageDrawable(null)
        }
    }

    private fun TmdbPerson.anchor()="person:$id:$name:$role"
    private inner class People(val people:List<TmdbPerson>) : RecyclerView.Adapter<Portrait>() {
        override fun getItemCount()=people.size
        override fun onCreateViewHolder(parent:ViewGroup,type:Int)=Portrait()
        // Updating the available actions must not restart portrait downloads or lose TV focus.
        fun refreshActions() = notifyItemRangeChanged(0, itemCount, Unit)
        override fun onBindViewHolder(holder: Portrait, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) onBindViewHolder(holder, position) else action(holder, people[position])
        }
        private fun action(holder: Portrait, person: TmdbPerson) {
            val more = known?.withPerson(person)?.isNotEmpty() == true
            val action = if (more) ". Altri titoli nei servizi" else if (hasLibrary) ". Filmografia nelle tue liste" else ""
            holder.itemView.contentDescription="${person.name}, ${person.role}$action"
            holder.itemView.setOnClickListener { if (visit == profiles.selection) showPerson(person, clicked = true) }
            holder.itemView.isClickable = more || hasLibrary
            if (holder.itemView.isClickable) TvStyle.buttonSemantics(holder.itemView)
            else holder.itemView.accessibilityDelegate = null
        }
        override fun onBindViewHolder(holder:Portrait,position:Int){
            val person=people[position]
            holder.name.text=person.name
            holder.role.text=person.role
            action(holder, person)
            holder.initials.text=person.name.split(' ').filter(String::isNotBlank).take(2).joinToString("") {it.take(1)}.uppercase()
            holder.picture.setImageDrawable(null)
            holder.request?.cancel()
            if(person.photo.isNotBlank())holder.request=scope.launch {
                val bitmap=repository.videoMetadata.portrait(person.photo)
                if(bitmap!=null && isActive)holder.picture.setImageBitmap(bitmap)
            }
        }
        override fun onViewRecycled(holder:Portrait) {holder.request?.cancel();holder.picture.setImageDrawable(null)}
    }
}

internal fun TmdbMetadata.displayPeople():List<TmdbPerson> = people.ifEmpty {
    directors.map {TmdbPerson(null,it,if(type==VodMediaType.MOVIE)"Regia" else "Ideazione")} +
        cast.map {TmdbPerson(null,it,"Cast")}
}
