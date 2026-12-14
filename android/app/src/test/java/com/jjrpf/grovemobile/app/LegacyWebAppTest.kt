package com.jjrpf.grovemobile.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.jjrpf.grovemobile.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** One app: the native one has the only icon, and the legacy web shell opens from Add a bridge. */
@RunWith(RobolectricTestRunner::class)
class LegacyWebAppTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun theNativeAppIsTheOnlyLauncherIcon() {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val found = context.packageManager.queryIntentActivities(launcher, 0).map { it.activityInfo.name }
        assertEquals(listOf(AppActivity::class.java.name), found)
    }

    @Test fun openAsWebAppStartsTheShellOnThatBridge() {
        assertNull(openLegacyWebApp(context, "Machine.Tailnet.ts.net:8443"))
        val started = shadowOf(context as android.app.Application).nextStartedActivity
        assertNotNull(started)
        assertEquals(MainActivity::class.java.name, started.component?.className)
        assertEquals("https://machine.tailnet.ts.net:8443", started.getStringExtra(MainActivity.EXTRA_URL))
    }

    @Test fun aBadAddressIsSaidAndOpensNothing() {
        assertNotNull(openLegacyWebApp(context, "http://machine.tailnet.ts.net"))
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)
    }
}
