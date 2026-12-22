package com.thunderstream.desktop

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.thunderstream.desktop.player.DesktopVlcPlayerController
import com.thunderstream.desktop.player.LibVlcLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun win32RegistryWritesQuotedProtocolCommandCleanly() {
        val testRoot = "Software\\ThunderStreamRegSmokeTest"
        val cmdKey = "$testRoot\\shell\\open\\command"
        val expected = "\"C:\\Users\\George\\AppData\\Local\\ThunderStream\\ThunderStream.exe\" \"%1\""
        try {
            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, cmdKey)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, cmdKey, "", expected)
            val actual = Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, cmdKey, "")
            assertEquals(expected, actual)
        } finally {
            runCatching { Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, cmdKey) }
            runCatching { Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, "$testRoot\\shell\\open") }
            runCatching { Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, "$testRoot\\shell") }
            runCatching { Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, testRoot) }
            assertFalse(Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, testRoot))
        }
    }
}
