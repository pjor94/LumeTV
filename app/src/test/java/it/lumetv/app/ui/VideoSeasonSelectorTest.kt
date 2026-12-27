package it.lumetv.app.ui

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import it.lumetv.app.ui.TvStyle.dp
import it.lumetv.app.data.VideoItem
import it.lumetv.core.VodKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VideoSeasonSelectorTest {
    private val episode=VideoItem("episode","source","Serie S02E01",VodKind.EPISODE,season=2,episode=1)
    @Test fun `opening a series follows its next episode even before playback starts`() {
        assertEquals(2,VideoSeasonSelector.initialSeason(listOf(0,1,2),episode))
        assertEquals(1,VideoSeasonSelector.initialSeason(listOf(0,1,2),episode.copy(series="aggregate")))
        assertEquals(99,VideoSeasonSelector.initialSeason((1..50).toList(),episode.copy(season=99),99))
        assertEquals(3,VideoSeasonSelector.initialSeason(listOf(3,7),episode))
        assertEquals(0,VideoSeasonSelector.initialSeason(listOf(0),episode))
        assertNull(VideoSeasonSelector.initialSeason(emptyList(),episode))
    }
    @Test fun `an episode in progress selects its season including unknown numbers and later pages`() {
        assertEquals(2,VideoSeasonSelector.initialSeason(listOf(0,1,2),episode.copy(position=21_000)))
        assertEquals(99,VideoSeasonSelector.initialSeason((1..50).toList(),episode.copy(season=99,position=21_000),99))
        assertEquals(0,VideoSeasonSelector.initialSeason(listOf(0,1,2),episode.copy(season=null,position=21_000)))
        assertEquals(2,VideoSeasonSelector.initialSeason(listOf(1,2),episode.copy(position=180_000,completed=true)))
    }
    @Test fun `unknown episodes and all seasons have distinct accessible choices on phone and TV`() {
        for(mobile in listOf(false,true)) {
            val choices=mutableListOf<Int?>()
            val selector=VideoSeasonSelector(RuntimeEnvironment.getApplication(),mobile,{choices+=it}){}
            selector.submit(listOf(0,1,2) to 3,0)
            val unknown=selector.findViewWithTag<View>("video_season_0")
            assertTrue(unknown.isSelected);assertEquals("Altri episodi",(unknown as android.widget.TextView).text.toString())
            selector.findViewWithTag<View>("video_season_2").performClick()
            selector.findViewWithTag<View>("video_season_all").performClick()
            assertEquals(listOf(2,null),choices)
            selector.submit(listOf(0,1,2) to 3,null)
            assertTrue(selector.findViewWithTag<View>("video_season_all").isSelected)
            assertFalse(selector.findViewWithTag<View>("video_season_0").isSelected)
        }
    }
    @Test fun `large series keep a bounded season bar while exposing the resumed season and remaining seasons`() {
        var selected:Int?=null;var more=0
        val selector=VideoSeasonSelector(RuntimeEnvironment.getApplication(),false,{selected=it}){more++}
        selector.submit((0..49).toList() to 10_000,9999)
        val resumed=selector.findViewWithTag<View>("video_season_9999")
        assertTrue(resumed.isSelected);resumed.performClick();assertEquals(9999,selected)
        selector.findViewWithTag<View>("video_seasons_more").performClick();assertEquals(1,more)
        val row=selector.getChildAt(0) as android.view.ViewGroup
        assertTrue(row.childCount<=12)
        selector.submit(listOf(1,2) to 2,2)
        assertNull(selector.findViewWithTag<View>("video_seasons_more"))
        assertNull(selector.findViewWithTag<View>("video_season_9999"))
        assertTrue(selector.findViewWithTag<View>("video_season_2").isSelected)
    }
    @Test fun `a 200k episode list binds only a viewport even inside the phone series page`() {
        val context=RuntimeEnvironment.getApplication()
        val width=context.dp(360)
        val height=context.dp(480)
        fun exact(px:Int)=View.MeasureSpec.makeMeasureSpec(px,View.MeasureSpec.EXACTLY)
        for(mobile in listOf(false,true)){
            val page=if(mobile)VideoSeriesScroll(context) else null
            val section=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL}
            val header=View(context)
            section.addView(header,LinearLayout.LayoutParams(-1,context.dp(80)))
            val manager=LinearLayoutManager(context)
            var bound=0
            val list=VideoEpisodeList(context,page,header).apply {
                layoutManager=manager
                itemAnimator=null
                adapter=object:RecyclerView.Adapter<RecyclerView.ViewHolder>(){
                    override fun getItemCount()=200_000
                    override fun onCreateViewHolder(parent:ViewGroup,type:Int)=object:RecyclerView.ViewHolder(
                        View(context).apply {layoutParams=RecyclerView.LayoutParams(-1,context.dp(80))}
                    ){}
                    override fun onBindViewHolder(holder:RecyclerView.ViewHolder,position:Int){
                        // Fail early if an unbounded measure starts building the entire season.
                        check(++bound<64)
                    }
                }
            }
            section.addView(list,if(mobile)LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(-1,0,1f))
            val root=page?.apply {episodes=section;addView(section)} ?: section
            fun layout(){
                root.measure(exact(width),exact(height))
                root.layout(0,0,width,height)
            }
            layout()
            assertNotNull(manager.findViewByPosition(0))
            manager.scrollToPositionWithOffset(199_990,0)
            layout()
            assertNotNull(manager.findViewByPosition(199_990))
            assertTrue(list.childCount in 1..16)
        }
    }
}
