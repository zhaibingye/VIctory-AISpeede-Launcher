// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Offline protocol checks; never start PowerShell or Windows Update. */
class DriverRepairTest {
    @Test fun confirmedExitDoesNotDependOnLogText() {
        assertEquals(DriverRepairResult.INSTALLED, DriverRepairResult.fromExit(0, null))
        assertEquals(DriverRepairResult.REBOOT_REQUIRED, DriverRepairResult.fromExit(10, "localized diagnostics"))
    }

    @Test fun unsuccessfulExitIsNotOverriddenBySuccessText() {
        val diagnostic = DriverRepairResult.INSTALLED.message
        val failure = assertFailsWith<IOException> { DriverRepairResult.fromExit(1, diagnostic) }
        assertContains(failure.message.orEmpty(), "退出码 1")
        assertContains(failure.message.orEmpty(), diagnostic)
    }
}
