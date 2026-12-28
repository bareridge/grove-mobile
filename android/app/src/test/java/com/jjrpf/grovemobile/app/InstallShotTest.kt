package com.jjrpf.grovemobile.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Install in screenshot mode: nothing is opened, and nothing is left to open by itself afterwards. */
class InstallShotTest {
    @After fun off() { Shots.end(); Shots.say = {} }

    @Test fun `a refused install is not one waiting for permission`() {
        var launched = 0
        // Android doesn't allow it yet: the launch answers false, and the file waits while the person says so.
        val notAllowed = { _: String -> launched++; false }
        Shots.start()
        assertNull(AppInstaller.installOrWait("/made-up/app.apk", notAllowed))
        assertEquals(0, launched)
        Shots.end()
        assertEquals("/made-up/app.apk", AppInstaller.installOrWait("/made-up/app.apk", notAllowed))
        assertEquals(1, launched)
    }
}
