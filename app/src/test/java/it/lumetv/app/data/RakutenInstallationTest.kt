package it.lumetv.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import it.lumetv.app.integration.LaunchRequest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RakutenInstallationTest {
    @Test fun platformFollowsTheDeviceAndNotTheChosenLayout() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        fun identifier(mode: Int): String {
            val config = Configuration(app.resources.configuration).apply { uiMode = mode }
            return RakutenDevice.inspect(app.createConfigurationContext(config)).profile.deviceIdentifier
        }
        pm.setSystemFeature(PackageManager.FEATURE_LEANBACK, false)
        assertEquals("android", identifier(Configuration.UI_MODE_TYPE_NORMAL))
        assertEquals("andtv", identifier(Configuration.UI_MODE_TYPE_TELEVISION))
        pm.setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        assertEquals("andtv", identifier(Configuration.UI_MODE_TYPE_NORMAL))
    }

    @Test fun installationIsLocalStableAndRepairedIfInvalid() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("online_video_sources", Context.MODE_PRIVATE)
        val initial = RakutenInstallation.id(app)
        assertEquals(initial, UUID.fromString(initial).toString())
        assertEquals(initial, RakutenInstallation.id(app))
        for (invalid in listOf("", "not-a-uuid", "0-0-0-0-0")) {
            prefs.edit().putString("rakuten_installation", invalid).apply()
            val replaced = RakutenInstallation.id(app)
            assertNotEquals(initial, replaced)
            assertEquals(replaced, UUID.fromString(replaced).toString())
        }
    }

    @Test fun watchNextLinksAllowOnlyOpaqueTokens() {
        val token = "1234abcd".repeat(4)
        assertEquals(LaunchRequest.RakutenResume(token), LaunchRequest.parse("lumetv://rakuten/$token"))
        for (id in listOf("film", "../film", "a~s~ep", "https://example.com", "$token/extra", "$token?foo=bar", "")) {
            assertEquals(LaunchRequest.Invalid, LaunchRequest.parse("lumetv://rakuten/$id"))
        }
    }
}
