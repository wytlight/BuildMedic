package io.github.wytlight.buildmedic.core

import kotlin.test.Test
import kotlin.test.assertEquals

class EmulatorsTest {
    @Test fun `reads ready emulators and their storage from adb`() {
        val devices = "List of devices attached\nemulator-5554\tdevice\nemulator-5556\toffline\n0A1B2C\tdevice\n\n"
        assertEquals(listOf("emulator-5554"), Emulators.serials(devices))
        // Shape from a real Android 14 emulator.
        val df = "Filesystem       1K-blocks    Used Available Use% Mounted on\n/dev/block/dm-39   6082144 1330128   4609804  23% /data/user/0\n"
        assertEquals(6082144L to 4609804L, Emulators.df(df))
    }
}
