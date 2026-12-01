// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.math.BigDecimal
import kotlin.test.*

class ContributionGoalTest {
    @Test fun milestonesFollowMeasuredWorkAndNeverRoundUpToCompletion() {
        fun goal(done: Long, target: String?) = ContributionGoal("", done, target?.let(::BigDecimal))
        assertNull(goal(0, null).fraction)
        assertEquals("0%", goal(0, "60").label)
        assertEquals("< 1%", goal(1, "1000").label)
        assertEquals("已完成一半", goal(30, "60").milestone)
        val almost = goal(Long.MAX_VALUE - 1, Long.MAX_VALUE.toString())
        assertFalse(almost.complete)
        assertEquals("99%", almost.label)
        assertEquals("100%", goal(60, "60").label)
        assertEquals("目标达成", goal(113, "112.5").milestone)
    }
}
