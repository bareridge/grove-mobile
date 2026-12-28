package com.jjrpf.grovemobile.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Install in screenshot mode: nothing is opened, and nothing is left to open by itself afterwards. */
@RunWith(RobolectricTestRunner::class)
class InstallShotTest {
    @After fun off() { Shots.end(); Shots.say = {} }

    @Test fun `a refused install is not one waiting for permission`() {
        val app = RuntimeEnvironment.getApplication()
        Shots.start()
        assertNull(AppInstaller.installOrWait(app, "/made-up/app.apk"))
        assertNull(shadowOf(app).nextStartedActivity)
        Shots.end()
        // A new install of the app isn't allowed to install yet: the file waits while the person says so.
        assertEquals("/made-up/app.apk", AppInstaller.installOrWait(app, "/made-up/app.apk"))
    }
}
