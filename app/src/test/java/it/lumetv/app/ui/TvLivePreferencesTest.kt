package it.lumetv.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.RadioButton
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-land")
class TvLivePreferencesTest {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val focused get() = checkNotNull(activity.findViewById<View>(android.R.id.content).findFocus())
    private val settings = TvLivePreferences(activity)
    private val legacy = activity.getSharedPreferences("lume", Context.MODE_PRIVATE)

    private fun attach(content: View) {
        activity.setContentView(content)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun previousLayoutsSurviveAnUpgradeWithoutAWrite() {
        assertEquals(TvLiveView.GRID, settings.view)
        legacy.edit().putBoolean("tv_live_list", true).apply()
        assertEquals(TvLiveView.NOW_NEXT, TvLivePreferences(activity).view)
        assertFalse(legacy.contains("tv_live_view"))
        settings.view = TvLiveView.GROUPS
        assertTrue(legacy.getBoolean("tv_live_list", false))
        assertEquals(TvLiveView.GROUPS, TvLivePreferences(activity).view)
        legacy.edit().putString("tv_live_view", "unknown").apply()
        assertEquals(TvLiveView.NOW_NEXT, settings.view)
        settings.view = TvLiveView.GRID
        assertFalse(legacy.getBoolean("tv_live_list", true))
    }

    @Test fun perDeviceSettingsAreIndependentOfPlaybackAndFavorites() {
        legacy.edit().putString("catalog_source", "test").putBoolean("zap_favorites_only", true).apply()
        assertEquals(TvLiveSize.NORMAL, settings.size)
        assertEquals(TvLiveProgrammes.AUTO, settings.programmes)
        assertEquals(TvLiveOpening.RESUME, settings.opening)
        assertFalse(legacy.contains("tv_live_opening"))
        assertTrue(settings.showNumbers)
        assertFalse(settings.reducedMotion)
        settings.size = TvLiveSize.LARGE
        settings.programmes = TvLiveProgrammes.HIDDEN
        settings.opening = TvLiveOpening.LAST
        settings.showNumbers = false
        settings.reducedMotion = true
        val restored = TvLivePreferences(activity)
        assertEquals(TvLiveSize.LARGE, restored.size)
        assertEquals(TvLiveProgrammes.HIDDEN, restored.programmes)
        assertEquals(TvLiveOpening.LAST, restored.opening)
        assertFalse(restored.showNumbers)
        assertTrue(restored.reducedMotion)
        assertEquals("test", legacy.getString("catalog_source", null))
        assertTrue(legacy.getBoolean("zap_favorites_only", false))
    }

    @Test fun everySettingHasOneDestinationAndBackReturnsToItsSection() {
        val options = TvOptionsView(activity) {}
        attach(options)
        options.bind("Automatica", false, false, "test", null, "Non attivi")
        options.focusSelection()
        assertEquals("Sezione Canali", focused.contentDescription)
        val items = TvSettingsSection.entries.flatMap { it.items.asList() }
        assertEquals(TvOption.entries.size, items.size)
        assertEquals(TvOption.entries.toSet(), items.toSet())
        for (section in TvSettingsSection.entries) {
            for (option in section.items) {
                options.select(option)
                options.focusSelection()
                assertEquals("tv_option_${option.name}", focused.tag)
                assertTrue(focused.contentDescription.startsWith(option.label + ": "))
                assertTrue(options.back())
                assertEquals("Sezione ${section.label}", focused.contentDescription)
                assertFalse(options.back())
            }
        }
        options.select(TvOption.PROGRAMMES)
        options.focusSelection()
        val state = Bundle().also(options::saveState)
        val restored = TvOptionsView(activity) {}
        attach(restored)
        restored.restoreState(state)
        restored.focusSelection()
        assertEquals("tv_option_PROGRAMMES", focused.tag)
        assertTrue(focused.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertEquals("Sezione Canali", focused.contentDescription)
    }

    @Test fun previewDoesNotWriteUntilConfirmedAndTheHostReturnsToItsOrigin() {
        val opener = View(activity).apply { isFocusableInTouchMode = true }
        attach(FrameLayout(activity).apply { addView(opener) })
        assertTrue(opener.requestFocus())
        val host = CatalogPanelHost.get(activity)
        var calls = 0
        val panel = TvLivePreferencesPanel(activity, settings)
        panel.show(TvOption.VIEW) { calls++ }
        val choices = host.descendants.filterIsInstance<RadioButton>().toList()
        assertEquals(TvLiveView.entries.map { it.label }, choices.map { it.text.toString() })
        assertTrue(choices.first().isChecked)
        choices.last().requestFocusFromTouch()
        assertTrue(host.back())
        assertFalse(legacy.contains("tv_live_view"))
        assertEquals(0, calls)
        assertSame(opener, focused)
        panel.show(TvOption.VIEW) { calls++ }
        checkNotNull(host.findViewWithTag<View>("tv_live_view_GROUPS")).performClick()
        assertEquals(TvLiveView.GROUPS, settings.view)
        assertEquals(1, calls)
        assertFalse(host.isOpen)
        assertSame(opener, focused)
        panel.show(TvOption.OPENING) { calls++ }
        assertEquals("Riprendi la diretta", host.descendants.filterIsInstance<RadioButton>().single { it.isChecked }.text.toString())
        host.descendants.filterIsInstance<RadioButton>().first().performClick()
        assertEquals("FIRST", legacy.getString("tv_live_opening", null))
        panel.show(TvOption.OPENING) { calls++ }
        host.descendants.filterIsInstance<RadioButton>().last().performClick()
        assertEquals(TvLiveOpening.RESUME, settings.opening)
    }
}
