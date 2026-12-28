package com.example

import com.example.server.FakeStandbyServer
import com.example.server.FakeStandbyServer.PowerKeyEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerKeyGuardUnitTest {

    @Test
    fun parsePowerKeyEvent_handlesSymbolicGeteventOutput() {
        assertEquals(
            PowerKeyEvent.DOWN,
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event2: EV_KEY       KEY_POWER            DOWN")
        )
        assertEquals(
            PowerKeyEvent.UP,
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event2: EV_KEY       KEY_POWER            UP")
        )
        assertNull(
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event2: EV_KEY       KEY_POWER            REPEAT")
        )
        assertNull(
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event2: EV_KEY       KEY_VOLUMEUP         DOWN")
        )
        assertNull(
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event2: EV_SYN       SYN_REPORT           00000000")
        )
    }

    @Test
    fun parsePowerKeyEvent_handlesRawHexGeteventOutput() {
        assertEquals(
            PowerKeyEvent.DOWN,
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event1: 0001 0074 00000001")
        )
        assertEquals(
            PowerKeyEvent.UP,
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event1: 0001 0074 00000000")
        )
        assertNull(
            FakeStandbyServer.parsePowerKeyEvent("/dev/input/event1: 0001 0074 00000002")
        )
        assertNull(
            FakeStandbyServer.parsePowerKeyEvent("add device 1: /dev/input/event1")
        )
    }

    @Test
    fun isShortPress_distinguishesShortAndLongPress() {
        assertTrue(FakeStandbyServer.isShortPress(downTimeMs = 1000L, upTimeMs = 1150L))
        assertTrue(FakeStandbyServer.isShortPress(downTimeMs = 1000L, upTimeMs = 1600L))
        assertFalse(FakeStandbyServer.isShortPress(downTimeMs = 1000L, upTimeMs = 1601L))
        assertFalse(FakeStandbyServer.isShortPress(downTimeMs = 0L, upTimeMs = 1200L))
        assertFalse(FakeStandbyServer.isShortPress(downTimeMs = 1500L, upTimeMs = 1200L))
    }

    @Test
    fun normalizeAndBuildRestoreCommand_handlesSetAndUnsetValues() {
        val unset = FakeStandbyServer.normalizePowerShortPressValue("null")
        assertEquals("__UNSET__", unset)
        assertArrayEquals(
            arrayOf("settings", "delete", "global", "power_button_short_press"),
            FakeStandbyServer.buildRestorePowerCommand(unset)
        )

        assertEquals("__UNSET__", FakeStandbyServer.normalizePowerShortPressValue(""))
        assertEquals("__UNSET__", FakeStandbyServer.normalizePowerShortPressValue(null))

        val one = FakeStandbyServer.normalizePowerShortPressValue("1\n")
        assertEquals("1", one)
        assertArrayEquals(
            arrayOf("settings", "put", "global", "power_button_short_press", "1"),
            FakeStandbyServer.buildRestorePowerCommand(one)
        )

        val zero = FakeStandbyServer.normalizePowerShortPressValue("0")
        assertEquals("0", zero)
        assertArrayEquals(
            arrayOf("settings", "put", "global", "power_button_short_press", "0"),
            FakeStandbyServer.buildRestorePowerCommand(zero)
        )
    }

    @Test
    fun serializeAndDeserializeBackup_roundTripsAllGuardSettingsAndIgnoresInvalidLines() {
        val shortPress = FakeStandbyServer.SettingRef("global", "power_button_short_press")
        val instantLock = FakeStandbyServer.SettingRef("secure", "lockscreen.power_button_instantly_locks")
        val lockTimeout = FakeStandbyServer.SettingRef("secure", "lock_screen_lock_after_timeout")

        val original = linkedMapOf(
            shortPress to "1",
            instantLock to "__UNSET__",
            lockTimeout to "5000"
        )
        val serialized = FakeStandbyServer.serializeBackup(original)
        val parsed = FakeStandbyServer.deserializeBackup(
            "$serialized\nunknown:key=99\nbadline\nsecure:lock_screen_lock_after_timeout=not_a_number\n"
        )
        assertEquals(original, parsed)

        assertArrayEquals(
            arrayOf("settings", "put", "secure", "lock_screen_lock_after_timeout", "600000"),
            FakeStandbyServer.buildPutSettingCommand(lockTimeout, "600000")
        )
        assertArrayEquals(
            arrayOf("settings", "delete", "secure", "lockscreen.power_button_instantly_locks"),
            FakeStandbyServer.buildRestoreSettingCommand(instantLock, "__UNSET__")
        )
        assertArrayEquals(
            arrayOf("settings", "put", "secure", "lock_screen_lock_after_timeout", "5000"),
            FakeStandbyServer.buildRestoreSettingCommand(lockTimeout, "5000")
        )
    }

    @Test
    fun isAuthorized_enforcesTokenForAllCommandsExceptPing() {
        val secret = "token123"
        assertTrue(FakeStandbyServer.isAuthorized(secret, "wrong", "ping"))
        assertFalse(FakeStandbyServer.isAuthorized(secret, "wrong", "auth_ping"))
        assertFalse(FakeStandbyServer.isAuthorized(secret, "wrong", "version"))
        assertFalse(FakeStandbyServer.isAuthorized(secret, "wrong", "power_guard"))
        assertFalse(FakeStandbyServer.isAuthorized(secret, "wrong", "exit"))

        assertTrue(FakeStandbyServer.isAuthorized(secret, secret, "auth_ping"))
        assertTrue(FakeStandbyServer.isAuthorized(secret, secret, "version"))
        assertTrue(FakeStandbyServer.isAuthorized(secret, secret, "power_guard"))
        assertTrue(FakeStandbyServer.isAuthorized("", "anything", "power_guard"))
        assertEquals(3, FakeStandbyServer.PROTOCOL_VERSION)
    }
}
