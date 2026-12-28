package com.wanderwildwood.kotozute.feature.signal

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DeviceLastSeenTest {

    private val newYork = TimeZone.getTimeZone("America/New_York")
    private val tokyo = TimeZone.getTimeZone("Asia/Tokyo")

    private fun at(text: String, zone: TimeZone) =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }.parse(text)!!.time

    private fun shown(serverDay: String, now: String, zone: TimeZone): String {
        val utc = TimeZone.getTimeZone("UTC")
        val seen = lastSeenHere(at("$serverDay 00:00", utc), at(now, zone), zone)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = zone }.format(Date(seen))
    }

    @Test
    fun `a device seen today says today west of Greenwich`() =
        assertEquals("2026-12-28", shown("2026-12-28", "2026-12-28 17:30", newYork))

    @Test
    fun `the server's tomorrow is still today here in the evening`() =
        assertEquals("2026-12-28", shown("2026-12-29", "2026-12-28 20:30", newYork))

    @Test
    fun `an older day stays that day`() =
        assertEquals("2026-12-03", shown("2026-12-03", "2026-12-28 17:30", newYork))

    @Test
    fun `east of Greenwich the day is kept too`() =
        assertEquals("2026-12-28", shown("2026-12-28", "2026-12-28 17:30", tokyo))
}
