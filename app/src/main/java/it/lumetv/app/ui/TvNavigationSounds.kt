package it.lumetv.app.ui

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.AbsListView
import androidx.core.content.edit
import it.lumetv.app.TvActivity

/** Per TV installation. No changes to the system sound setting or the player's audio. */
internal class TvNavigationSounds(context: Context) {
    private val preferences = context.getSharedPreferences("tv-navigation-sounds", Context.MODE_PRIVATE)
    var navigationEnabled = preferences.getBoolean("navigation", false)
        set(value) {
            field = value
            preferences.edit { putBoolean("navigation", value) }
        }
    var clickEnabled = preferences.getBoolean("click", false)
        set(value) {
            field = value
            preferences.edit { putBoolean("click", value) }
        }

    private val focusRect = Rect()

    /** Give the player, editors, scrolling containers and key listeners first refusal.
     * Android's automatic focus move plays a sound independently of the View flag.
     * In silent mode, finish just that move here, including on repeated presses.
     */
    inline fun dispatch(window: Window, event: KeyEvent, deliver: () -> Boolean): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A -> {
                window.currentFocus?.isSoundEffectsEnabled = clickEnabled
                return deliver()
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return deliver()
        }
        if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers()) return deliver()
        val focused = window.currentFocus ?: return deliver()
        // A native dialog list handles arrows and OK itself on the same View.
        if (focused is AbsListView) focused.isSoundEffectsEnabled = navigationEnabled
        if (deliver()) {
            if (navigationEnabled && window.currentFocus?.let { it !== focused } == true) {
                playMove(window.decorView, direction)
            }
            return true
        }
        // When enabled the framework supplies its normal directional/repeat sound.
        if (navigationEnabled || window.currentFocus !== focused) return false
        return moveSilently(window, focused, direction)
    }

    fun playMove(root: View, direction: Int) {
        if (navigationEnabled) root.playSoundEffect(SoundEffectConstants.getContantForFocusDirection(direction))
    }

    private fun moveSilently(window: Window, from: View, direction: Int): Boolean {
        val decor = window.decorView as? ViewGroup ?: return false
        val target = from.focusSearch(direction) ?: return false
        if (target === from || from.rootView !== decor || target.rootView !== decor) return false
        // Match the focus rectangle passed by ViewRootImpl to nested rows and grids.
        from.getFocusedRect(focusRect)
        decor.offsetDescendantRectToMyCoords(from, focusRect)
        decor.offsetRectIntoDescendantCoords(target, focusRect)
        return target.requestFocus(direction, focusRect)
    }
}

// An editor may confirm through a button that does not own the keyboard focus.
internal fun View.performEditorClick(): Boolean {
    context.tvHost()?.let { isSoundEffectsEnabled = it.navigationSounds.clickEnabled }
    return performClick()
}

// Each Dialog has its own input pipeline. Do not replace its key, back or dismissal listeners.
private class TvDialogInput(
    private val original: Window.Callback,
    private val window: Window,
    private val sounds: TvNavigationSounds
) : Window.Callback by original {
    override fun dispatchKeyEvent(event: KeyEvent) =
        sounds.dispatch(window, event) { original.dispatchKeyEvent(event) }
}

private tailrec fun Context.tvHost(): TvActivity? = when (this) {
    is TvActivity -> this
    is ContextWrapper -> baseContext?.tvHost()
    else -> null
}

internal fun <T : Dialog> T.withTvNavigation(context: Context): T = apply {
    val host = context.tvHost() ?: return@apply
    if (this is androidx.activity.ComponentDialog) host.trackVideoDialog(this)
    val target = window ?: return@apply
    val callback = target.callback ?: return@apply
    if (callback !is TvDialogInput) target.callback = TvDialogInput(callback, target, host.navigationSounds)
}

/** Shared screens still use the standard builder outside the TV activity. */
internal fun navigationAlert(host: Context): AlertDialog.Builder {
    if (host.tvHost() == null) return AlertDialog.Builder(host)
    return object : AlertDialog.Builder(host) {
        override fun create(): AlertDialog = super.create().withTvNavigation(host)
    }
}
