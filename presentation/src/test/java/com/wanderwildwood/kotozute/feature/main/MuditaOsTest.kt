package com.wanderwildwood.kotozute.feature.main

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuditaOsTest {

    @Test
    fun aKompaktWithDuraSpeedRunsMuditaOs() {
        assertTrue(DuraSpeed.isMuditaOs("Mudita", true))
    }

    @Test
    fun kompaktOsAndOtherPhonesDoNot() {
        assertFalse(DuraSpeed.isMuditaOs("Mudita", false))
        assertFalse(DuraSpeed.isMuditaOs("Xiaomi", true))
        assertFalse(DuraSpeed.isMuditaOs(null, true))
    }
}
