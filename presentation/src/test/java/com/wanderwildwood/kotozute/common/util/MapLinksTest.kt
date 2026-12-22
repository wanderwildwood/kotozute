package com.wanderwildwood.kotozute.common.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapLinksTest {

    @Test
    fun `short and long map links are map links`() {
        assertTrue(MapLinks.isGoogleMaps("maps.app.goo.gl", "/AbCdEf123"))
        assertTrue(MapLinks.isGoogleMaps("goo.gl", "/maps/abc"))
        assertTrue(MapLinks.isGoogleMaps("www.google.com", "/maps/place/Eiffel+Tower"))
        assertTrue(MapLinks.isGoogleMaps("WWW.Google.co.uk", "/maps"))
        assertTrue(MapLinks.isGoogleMaps("google.com.tw", "/maps/@1.5,2.5,15z"))
        assertTrue(MapLinks.isGoogleMaps("maps.google.de", ""))
    }

    @Test
    fun `other links stay with the browser`() {
        assertFalse(MapLinks.isGoogleMaps("www.google.com", "/search"))
        assertFalse(MapLinks.isGoogleMaps("www.google.com", "/mapsomething"))
        assertFalse(MapLinks.isGoogleMaps("goo.gl", "/abc"))
        assertFalse(MapLinks.isGoogleMaps("maps.app.goo.gl", "/"))
        assertFalse(MapLinks.isGoogleMaps("maps.google.com.example.org", "/maps"))
        assertFalse(MapLinks.isGoogleMaps("notgoogle.com", "/maps"))
        assertFalse(MapLinks.isGoogleMaps(null, null))
    }
}
