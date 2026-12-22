package com.wanderwildwood.kotozute.common.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class WideTapTest {

    @Test fun roomBelowIsUsedBeforeAnyOfTheMessage() {
        assertEquals(100 to 148, WideTap.widen(100, 130, 48, 200, downFirst = true))
        // Only 8 below: the other 10 come from above.
        assertEquals(90 to 138, WideTap.widen(100, 130, 48, 138, downFirst = true))
    }

    @Test fun sidesAreWidenedEvenlyAndStayInTheRow() {
        assertEquals(91 to 139, WideTap.widen(100, 130, 48, 400, downFirst = false))
        assertEquals(82 to 130, WideTap.widen(100, 130, 48, 130, downFirst = false))
        assertEquals(0 to 48, WideTap.widen(2, 32, 48, 400, downFirst = false))
    }

    @Test fun whatIsLargeEnoughIsLeftAlone() {
        assertEquals(10 to 90, WideTap.widen(10, 90, 48, 400, downFirst = false))
    }
}
