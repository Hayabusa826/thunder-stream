package com.thunderstream.desktop

import com.thunderstream.desktop.player.DesktopVlcPlayerController
import com.thunderstream.desktop.player.LibVlcLocator
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopEnginesSmokeTest {

    @Test
    fun bundledLibVlcInitializesCleanly() {
        val dir = LibVlcLocator.locateAndRegister()
        assertNotNull("Bundled LibVLC x64 runtime directory should be found", dir)

        val controller = DesktopVlcPlayerController()
        try {
            val state = controller.state.value
            assertTrue("LibVLC should initialize cleanly, error=${state.errorMessage}", state.vlcReady)
            assertNotNull(state.vlcRuntimePath)
        } finally {
            controller.release()
        }
    }
}
