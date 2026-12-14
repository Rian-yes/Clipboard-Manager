package nocom.rian.clipboardmanager.service

import org.junit.Assert.*
import org.junit.Test

class ShizukuExecutionModeTest {

    @Test
    fun testModeClassification() {
        assertTrue(ShizukuExecutionMode.ROOT.isPrivilegedRoot)
        assertFalse(ShizukuExecutionMode.ROOT.isAdbShell)

        assertTrue(ShizukuExecutionMode.ADB_SHELL.isAdbShell)
        assertFalse(ShizukuExecutionMode.ADB_SHELL.isPrivilegedRoot)

        assertFalse(ShizukuExecutionMode.SYSTEM.isPrivilegedRoot)
        assertFalse(ShizukuExecutionMode.SYSTEM.isAdbShell)

        assertFalse(ShizukuExecutionMode.UNKNOWN.isPrivilegedRoot)
        assertFalse(ShizukuExecutionMode.UNAVAILABLE.isPrivilegedRoot)
    }


    @Test
    fun testSystemUidIsNotEquatedToRoot() {
        val systemMode = ShizukuExecutionMode.SYSTEM
        assertNotEquals(ShizukuExecutionMode.ROOT, systemMode)
        assertFalse("UID 1000 (System) must NEVER be treated as root", systemMode.isPrivilegedRoot)
    }
}
