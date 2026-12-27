package it.lumetv.app.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TvNavigationSoundsTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val sounds = TvNavigationSounds(activity)
    private val second = Button(activity).apply { isFocusableInTouchMode = true }
    private var searches = 0
    private val first = object : Button(activity) {
        init { isFocusableInTouchMode = true }
        override fun focusSearch(direction: Int): View? {
            searches++
            return if (direction == View.FOCUS_DOWN) second else null
        }
    }

    init {
        activity.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(first)
            addView(second)
        })
        assertTrue(first.requestFocus())
    }

    @Test fun defaultsAndIndependentPreferencesSurviveRecreation() {
        assertFalse(sounds.navigationEnabled)
        assertFalse(sounds.clickEnabled)
        sounds.clickEnabled = true
        val next = TvNavigationSounds(activity)
        assertTrue(next.clickEnabled)
        assertFalse(next.navigationEnabled)
        next.navigationEnabled = true
        next.clickEnabled = false
        assertTrue(TvNavigationSounds(activity).navigationEnabled)
        assertFalse(TvNavigationSounds(activity).clickEnabled)
    }

    @Test fun aRepeatedArrowUsesTheWidgetsFocusSearchOnlyAfterNormalDelivery() {
        val arrow = KeyEvent(1, 2, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 3)
        var deliveries = 0
        assertTrue(sounds.dispatch(activity.window, arrow) {
            assertSame(first, activity.window.currentFocus)
            deliveries++
            false
        })
        assertSame(second, activity.window.currentFocus)
        assertEquals(1, deliveries)
        assertEquals(1, searches)
    }

    @Test fun playerEditorAndSystemShortcutsAreNeverMovedTwice() {
        val arrow = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(sounds.dispatch(activity.window, arrow) { true })
        for (event in listOf(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN),
            KeyEvent(1, 2, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0, KeyEvent.META_SHIFT_ON),
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CHANNEL_UP),
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK),
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        )) assertFalse(sounds.dispatch(activity.window, event) { false })
        sounds.navigationEnabled = true
        assertFalse(sounds.dispatch(activity.window, arrow) { false })
        assertSame(first, activity.window.currentFocus)
        assertEquals(0, searches)
    }

    @Test fun okIsDeliveredWithTheSelectedSoundEvenOnTheSameView() {
        for (enabled in listOf(false, true, false)) {
            sounds.clickEnabled = enabled
            for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    assertTrue(sounds.dispatch(activity.window, KeyEvent(action, key)) {
                        assertEquals(enabled, first.isSoundEffectsEnabled)
                        true
                    })
                }
            }
        }
        assertEquals(0, searches)
    }

    @Test fun nativeListMayPlayClicksButKeepArrowNavigationSilent() {
        val list = ListView(activity).apply {
            adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_list_item_1, listOf("Uno", "Due"))
            isFocusableInTouchMode = true
        }
        activity.setContentView(list)
        assertTrue(list.requestFocus())
        sounds.clickEnabled = true
        for (key in listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_UP)) {
            assertTrue(sounds.dispatch(activity.window, KeyEvent(KeyEvent.ACTION_DOWN, key)) {
                assertEquals(key == KeyEvent.KEYCODE_DPAD_CENTER, list.isSoundEffectsEnabled)
                true
            })
        }
    }

    @Test fun nonTvDialogRetainsItsOwnKeyHandling() {
        val dialog = navigationAlert(activity).create()
        assertSame(dialog, dialog.window!!.callback)
        assertSame(dialog, dialog.withTvNavigation(activity))
        assertSame(dialog, dialog.window!!.callback)
    }
}
