package it.lumetv.app.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.ImageView
import it.lumetv.app.R
import androidx.core.widget.doAfterTextChanged
import it.lumetv.app.data.LiveInsertion
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.core.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** A movable preview, not a second catalog. Cache one small window and read only on a miss. */
internal class LiveEditorMovePreview(
    private val editor:LiveEditor,
    private val moving:List<Channel>,
    private val group:String?,
    private val origins:Map<String,Int>,
    private val total:Int,
    private val load:suspend (Int,Int)->List<Channel>,
    private val commit:(Int)->Unit
) {
    private val activity=editor.activity
    private val mobile=editor.mobile
    private val max=total-moving.size+1
    private val columns=if(mobile)1 else 3
    private val cellCount=minOf(total,if(mobile)5 else 9)
    private val first=origins.getValue(moving.first().id).coerceAtMost(max)
    private val grid=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
    private val field=EditText(activity).apply {
        contentDescription="Posizione"
        inputType=InputType.TYPE_CLASS_NUMBER
        filters=arrayOf(InputFilter.LengthFilter(7))
        imeOptions=EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        gravity=Gravity.CENTER
        setSingleLine()
        setText(first.toString())
        minimumHeight=activity.dp(48)
        isSaveEnabled=false
    }
    private var start=1
    private var dragging=false
    private var pending:Job?=null
    private var cachedStart=0
    private var cached=emptyList<Channel>()
    private val cells=List(cellCount){Cell()}
    private val target get()=field.text.toString().toIntOrNull()?.takeIf {it in 1..max}

    fun show() {
        val form=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(activity.dp(16),activity.dp(16),activity.dp(16),activity.dp(6))
        }
        val source=editor.sourceName(moving.first().sourceId)
        val label=if(moving.size==1)moving.first().name else "${moving.size} canali"
        form.addView(TvStyle.text(activity,"Sposta $label",20f,bold=true).apply {
            maxLines=2
            ellipsize=TextUtils.TruncateAt.END
        })
        val dest=group?.let {"Solo gruppo · $it"} ?: "Tutta la lista · $source"
        form.addView(TvStyle.text(activity,"$dest\nPosizione da 1 a $max · Numero TV invariato",14f,TvStyle.muted))
        val row=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL}
        row.addView(CatalogPanelStyle.button(activity,mobile,"Su"){step(-1)},LayoutParams(-2,-2))
        row.addView(field,LayoutParams(0,-2,1f))
        row.addView(CatalogPanelStyle.button(activity,mobile,"Giù"){step(1)},LayoutParams(-2,-2))
        form.addView(row,LayoutParams(-1,-2))
        val hint=if(mobile)"Trascina la maniglia o scrivi il posto."
            else "Frecce per spostare · OK salva · Tieni premuto OK per digitare · Indietro annulla"
        form.addView(TvStyle.text(activity,hint,14f,TvStyle.muted),LayoutParams(-1,-2).apply {bottomMargin=activity.dp(6)})
        cells.chunked(columns).forEach {chunk->
            val line=LinearLayout(activity)
            for(i in 0 until columns)line.addView(chunk.getOrNull(i)?.view ?: View(activity),
                LayoutParams(0,-1,1f).apply {setMargins(activity.dp(2),activity.dp(2),activity.dp(2),activity.dp(2))})
            grid.addView(line,LayoutParams(-1,-2))
        }
        form.addView(grid,LayoutParams(-1,-2))
        val dialog=AlertDialog.Builder(activity)
            .setView(ScrollView(activity).apply {addView(form)})
            .setPositiveButton("Salva",null).setNegativeButton("Annulla",null)
            .setOnDismissListener {pending?.cancel()}.show()
        val metrics=activity.resources.displayMetrics
        dialog.window?.apply {
            setBackgroundDrawable(TvStyle.rounded(TvStyle.background,activity.dp(20).toFloat(),
                TvStyle.raised,activity.dp(1)))
            setLayout(minOf((metrics.widthPixels*0.94).toInt(),activity.dp(if(mobile)510 else 830)),-2)
        }
        val save=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val position=target
            if(position==null){
                field.error="Scegli una posizione da 1 a $max"
                field.requestFocus()
            }else{
                dialog.dismiss()
                commit(position)
            }
        }
        if(!mobile) {
            grid.isFocusable=true
            grid.accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            grid.setOnClickListener {save.performClick()}
            grid.setOnLongClickListener {enterPosition();true}
            grid.setOnKeyListener {_,code,event->
                val amount=when(code){
                    KeyEvent.KEYCODE_DPAD_LEFT -> -1
                    KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                    KeyEvent.KEYCODE_DPAD_UP -> -columns
                    KeyEvent.KEYCODE_DPAD_DOWN -> columns
                    KeyEvent.KEYCODE_PAGE_UP -> -cellCount
                    KeyEvent.KEYCODE_PAGE_DOWN -> cellCount
                    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                        if(event.action==KeyEvent.ACTION_DOWN){
                            field.requestFocus()
                            field.setText((code-KeyEvent.KEYCODE_0).toString())
                            field.setSelection(field.length())
                        }
                        return@setOnKeyListener true
                    }
                    else -> return@setOnKeyListener false
                }
                if(event.action==KeyEvent.ACTION_DOWN)step(amount)
                true
            }
            grid.setOnFocusChangeListener {_,_->refresh()}
            grid.requestFocus()
        }
        field.setOnEditorActionListener {_,action,_ ->
            if(action!=EditorInfo.IME_ACTION_DONE)false else if(mobile)save.performClick() else grid.requestFocus()
        }
        field.doAfterTextChanged {refresh()}
        field.selectAll()
        refresh()
    }

    private fun step(delta:Int) {
        field.setText(((target ?: first)+delta).coerceIn(1,max).toString())
        field.selectAll()
    }

    private fun enterPosition(){
        field.requestFocus()
        field.selectAll()
        activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(field,InputMethodManager.SHOW_IMPLICIT)
    }

    private fun refresh(){
        pending?.cancel()
        val position=target
        if(position==null){
            grid.visibility=View.INVISIBLE
            return
        }
        grid.visibility=View.VISIBLE
        if(!dragging)start=if(mobile)(position-cellCount/2).coerceIn(1,total-cellCount+1)
            else (((position-1)/columns-1).coerceAtLeast(0)*columns+1)
        val plan=LiveInsertion(origins,position)
        val prior=cells.indices.map {i->(start+i).takeIf {it<=total}?.let(plan::previousPosition)}
        fun paint(failed:Boolean=false){
            cells.forEachIndexed { index,cell->
                val at=start+index
                val selected=moving.getOrNull(at-position)
                val neighbor=prior[index]?.let {cached.getOrNull(it-cachedStart)}
                cell.bind(at,selected ?: neighbor,selected!=null,at==position,failed)
            }
            if(!mobile)grid.contentDescription="Posto $position · ${moving.first().name} · OK per salvare"
        }
        paint()
        val needed=prior.filterNotNull()
        if(needed.all {it in cachedStart until cachedStart+cached.size})return
        // At most 100 selected channels may lie between the two neighbours. No distant scans.
        val offset=(needed.min()-1-8).coerceAtLeast(0)
        val limit=(needed.max()-offset+8).coerceAtMost(total-offset)
        pending=editor.scope.launch {
            try {
                delay(65)
                val page=load(offset,limit)
                cachedStart=offset+1
                cached=page
                paint()
            }catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){paint(failed=true)}
        }
    }

    private inner class Cell {
        val view=LinearLayout(activity).apply {
            gravity=Gravity.CENTER_VERTICAL
            minimumHeight=activity.dp(if(mobile)52 else 60)
            setPadding(activity.dp(10),activity.dp(4),activity.dp(4),activity.dp(4))
        }
        private val name=TvStyle.text(activity,"",15f,bold=true).apply {
            maxLines=1
            ellipsize=TextUtils.TruncateAt.END
        }
        private val detail=TvStyle.text(activity,"",13f,TvStyle.muted)
        private val grip=ImageView(activity).apply {
            setImageResource(R.drawable.ic_channel_reorder)
            setColorFilter(TvStyle.background)
            scaleType=ImageView.ScaleType.CENTER
        }
        init {
            val copy=LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL
                addView(name,LayoutParams(-1,-2))
                addView(detail,LayoutParams(-1,-2))
            }
            view.addView(copy,LayoutParams(0,-2,1f))
            if(mobile){
                grip.contentDescription="Trascina per spostare o tocca per inserire la posizione"
                view.addView(grip,LayoutParams(activity.dp(48),activity.dp(48)))
                dragHandle(grip)
            }
        }

        fun bind(at:Int,row:Channel?,selected:Boolean,lead:Boolean,failed:Boolean){
            view.visibility=if(at<=total)View.VISIBLE else View.INVISIBLE
            name.text=row?.name ?: if(failed)"Anteprima non disponibile" else "Carico…"
            detail.text="Posto $at"+row?.displayNumber?.let {" · n. $it"}.orEmpty()
            name.setTextColor(if(selected)TvStyle.background else TvStyle.white)
            detail.setTextColor(if(selected)TvStyle.surface else TvStyle.muted)
            val color=when {
                lead && grid.hasFocus() -> TvStyle.white
                selected -> TvStyle.accent
                else -> TvStyle.surface
            }
            view.background=TvStyle.rounded(color,activity.dp(10).toFloat())
            grip.visibility=if(lead)View.VISIBLE else View.GONE
        }
    }

    @SuppressLint("ClickableViewAccessibility") // performClick also exposes numeric input to TalkBack.
    private fun dragHandle(handle:ImageView) {
        var down=0f
        var origin=0
        var moved=false
        handle.setOnClickListener {enterPosition()}
        handle.setOnTouchListener {v,event->
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN -> {
                    down=event.rawY
                    origin=target ?: return@setOnTouchListener false
                    dragging=true
                    moved=false
                    v.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val distance=((event.rawY-down)*cellCount/grid.height.coerceAtLeast(1)).roundToInt()
                    val at=(origin+distance).coerceIn(start,minOf(start+cellCount-1,max))
                    if(at!=target){
                        moved=true
                        field.setText(at.toString())
                    }
                }
                MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_UP -> {
                    dragging=false
                    v.parent.requestDisallowInterceptTouchEvent(false)
                    if(event.actionMasked==MotionEvent.ACTION_CANCEL)field.setText(origin.toString())
                    else if(!moved)v.performClick()
                    else refresh()
                }
            }
            true
        }
    }
}
