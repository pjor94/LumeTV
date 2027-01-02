package it.lumetv.app.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import it.lumetv.app.data.JustWatchVod
import it.lumetv.app.data.NexoVod
import it.lumetv.app.data.OnlineSettings
import it.lumetv.app.data.OnlineSource
import it.lumetv.app.data.SourceException
import it.lumetv.app.data.VideoProfiles
import it.lumetv.app.data.WedoVod
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineServicesTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val free = setOf(
        OnlineSource.PLUTO, OnlineSource.LA7, OnlineSource.RAKUTEN,
        OnlineSource.NEXO, OnlineSource.WEDOTV, OnlineSource.JUSTWATCH
    )
    private val accounts = setOf(OnlineSource.RAI, OnlineSource.MEDIASET)

    @Test fun anonymousDefaultsMatchOnPhoneAndTvAndOnlyExplicitChoicesPersist() {
        val packages = shadowOf(app.packageManager)
        packages.setSystemFeature(PackageManager.FEATURE_LEANBACK, false)
        val phone = OnlineSettings.get(app)
        assertEquals(free, phone.enabled.value)
        packages.setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        val tv = OnlineSettings(app)
        assertEquals(free, tv.enabled.value)
        assertTrue(tv.provider(OnlineSource.WEDOTV) is WedoVod)
        tv.setEnabled(OnlineSource.WEDOTV, false)
        assertEquals(free - OnlineSource.WEDOTV, OnlineSettings(app).enabled.value)
        tv.setEnabled(OnlineSource.JUSTWATCH, false)
        tv.setEnabled(OnlineSource.RAKUTEN, false)
        tv.setEnabled(OnlineSource.PLUTO, false)
        assertEquals(setOf(OnlineSource.LA7, OnlineSource.NEXO), OnlineSettings(app).enabled.value)
        tv.setEnabled(OnlineSource.LA7, false)
        assertEquals(setOf(OnlineSource.NEXO), OnlineSettings(app).enabled.value)
        assertTrue(tv.provider(OnlineSource.NEXO) is NexoVod)
        tv.setEnabled(OnlineSource.NEXO, false)
        assertTrue(OnlineSettings(app).enabled.value.isEmpty())
    }

    @Test fun storedFlagsAndManualTogglesCannotAuthorizeAccountSources() {
        val prefs = app.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        accounts.forEach { prefs.edit().putBoolean(it.name, true).apply() }
        val settings = OnlineSettings(app)
        for (service in accounts) {
            assertTrue(OnlineSettings.needsAccount(service))
            settings.setEnabled(service, true)
            assertFalse(settings.active(service))
            assertTrue(runCatching { settings.provider(service) }.exceptionOrNull() is SourceException)
        }
        assertEquals(free, settings.enabled.value)
    }

    @Test fun justWatchDefaultsOnWithoutOverwritingExistingServicePreferences() {
        val prefs = app.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        prefs.edit().putBoolean(OnlineSource.PLUTO.name, false).apply()
        val source = OnlineSource.JUSTWATCH
        assertEquals(free - OnlineSource.PLUTO, OnlineSettings(app).enabled.value)
        assertFalse(prefs.contains(source.name))
        prefs.edit().putBoolean(source.name, false).apply()
        assertEquals(free - OnlineSource.PLUTO - source, OnlineSettings(app).enabled.value)
    }

    @Test fun justWatchCanBeDisabledAndReenabledWithoutLoginOrChangingOtherServices() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val settings = OnlineSettings.get(activity)
            val source = OnlineSource.JUSTWATCH
            assertFalse(OnlineSettings.needsAccount(source))
            assertTrue(settings.active(source))
            assertTrue(settings.provider(source) is JustWatchVod)
            OnlineServices.show(activity) { fail("Unexpected login") }
            val menu = ShadowDialog.getLatestDialog().window!!.decorView
            val row = menu.findViewWithTag<OptionsRowView>("online_source_JUSTWATCH")
            assertEquals("JustWatch TV Free", row.label)
            for (enable in listOf(false, true)) {
                row.performClick()
                val sheet = ShadowDialog.getLatestDialog().window!!.decorView
                assertNull(sheet.findViewWithTag<View>("online_login"))
                sheet.findViewWithTag<View>("online_service_toggle").performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(enable, settings.active(source))
                assertEquals(if (enable) free else free - source, OnlineSettings(app).enabled.value)
            }
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun nativeAccountDialogsAreSecureAndClosingWithoutLoginKeepsSourcesDisabled() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val settings = OnlineSettings.get(activity)
            var pauses = 0
            OnlineServices.show(activity) { pauses++ }
            val menu = ShadowDialog.getLatestDialog().window!!.decorView
            for (source in accounts) {
                menu.findViewWithTag<View>("online_source_" + source.name).performClick()
                val dialog = ShadowDialog.getLatestDialog()
                val window = requireNotNull(dialog.window)
                assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                assertNotNull(window.decorView.findViewWithTag<View>("online_login"))
                assertNull(window.decorView.findViewWithTag<View>("online_service_toggle"))
                assertNull(shadowOf(activity).nextStartedActivity)
                dialog.dismiss()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(settings.active(source))
            }
            assertEquals(2, pauses)
            assertEquals(free, settings.enabled.value)
            for (source in listOf(OnlineSource.LA7, OnlineSource.NEXO, OnlineSource.WEDOTV)) {
                assertFalse(OnlineSettings.needsAccount(source))
                menu.findViewWithTag<View>("online_source_" + source.name).performClick()
                val sheet = ShadowDialog.getLatestDialog().window!!.decorView
                assertNull(sheet.findViewWithTag<View>("online_login"))
                sheet.findViewWithTag<View>("online_service_toggle").performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(settings.active(source))
            }
            assertEquals(2, pauses)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun playbackHandoffUsesOnlyAnIdAndExpiresWhenTheProfileChanges() = runBlocking {
        val settings = OnlineSettings.get(app)
        val profiles = VideoProfiles.get(app)
        val source = OnlineSource.PLUTO
        val channel = settings.channel(source, "series~1~ep", "Episodio")
        assertTrue(channel.isOnlineVod)
        assertTrue(channel.supported)
        assertTrue(channel.headers.isEmpty())
        assertEquals("series~1~ep", channel.key)
        assertTrue(settings.authorized(channel))
        assertFalse(settings.authorized(channel.copy(key = "https://invalid.example/video?token=x")))
        assertFalse(settings.authorized(channel.copy(source = OnlineSource.LA7.name)))
        assertFalse(settings.authorized(channel.copy(broadcaster = "direct")))
        settings.setEnabled(source, false)
        assertFalse(settings.authorized(channel))
        assertTrue(runCatching { settings.resolve(channel) }.exceptionOrNull() is SourceException)
        settings.setEnabled(source, true)
        assertTrue(profiles.select(profiles.save("Altro", false).id))
        assertFalse(settings.authorized(channel))
        assertTrue(profiles.select(VideoProfiles.DEFAULT))
        assertFalse(settings.authorized(channel))
        assertTrue(settings.authorized(settings.channel(source, "series~1~ep", "Episodio")))
    }

    @Test fun childProfilesCannotManageOrAccessTheOnlineServices() = runBlocking {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val settings = OnlineSettings.get(activity)
            val profiles = VideoProfiles.get(activity)
            profiles.setPin("4981")
            val child = profiles.save("Bambini", true)
            assertTrue(profiles.select(child.id))
            OnlineServices.show(activity) { fail("Unexpected login") }
            for (source in OnlineSource.entries) {
                assertFalse(settings.active(source))
                assertTrue(runCatching { settings.provider(source) }.exceptionOrNull() is SourceException)
            }
            assertNull(shadowOf(activity).nextStartedActivity)
            assertNull(ShadowDialog.getLatestDialog())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
