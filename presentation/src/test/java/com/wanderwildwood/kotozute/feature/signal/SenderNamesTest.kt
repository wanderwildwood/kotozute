package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.signal.SignalName
import org.junit.Assert.assertEquals
import org.junit.Test

class SenderNamesTest {

    private val ada = "11111111-1111-1111-1111-111111111111"
    private val tomas = "22222222-2222-2222-2222-222222222222"
    private val number = "+15550100123"

    @Test
    fun `somebody who wrote after the group was opened has no name yet`() {
        assertEquals(setOf(tomas), SenderNames.unnamed(mapOf(ada to "", tomas to ""), mapOf(ada to "Ada Whitlock")))
    }

    @Test
    fun `Unknown is not a name`() {
        assertEquals(setOf(ada), SenderNames.unnamed(mapOf(ada to ""), mapOf(ada to SignalName.unknown)))
    }

    @Test
    fun `a bare number is not a name`() {
        val shown = SignalName.of(name = "", number = number, serviceId = ada)
        assertEquals(setOf(ada), SenderNames.unnamed(mapOf(ada to number), mapOf(ada to shown)))
    }

    @Test
    fun `nothing is read again once everybody has a name`() {
        assertEquals(
            emptySet<String>(),
            SenderNames.unnamed(mapOf(ada to number, tomas to ""), mapOf(ada to "Ada Whitlock", tomas to "Tomas Reyes"))
        )
    }
}
