package com.wanderwildwood.kotozute.signalstore

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LongTextTest {

    private val whole = "Ada Whitlock wrote a long letter. ".repeat(130)
    private val cut = whole.take(2000)

    private fun entry(id: String, type: String, pending: Boolean = false) =
        JSONObject().put("id", id).put("type", type).put("filename", "").put("size", 0).put("pending", pending)

    @Test
    fun `the whole text replaces the cut body and the text file is not shown`() {
        val json = JSONArray().put(entry("t1", LongText.CONTENT_TYPE)).toString()
        val folded = LongText.fold(cut, json) { if (it == "t1") whole.toByteArray() else null }!!
        assertEquals(whole, folded.body)
        assertEquals("", folded.attachmentsJson)
        assertEquals(listOf("t1"), folded.usedIds)
    }

    @Test
    fun `the list as Android writes it, with the slash escaped, is folded too`() {
        // What the phone stores: org.json on Android writes "/" as "\/". The JVM's org.json
        // here does not, so the escaped form is written out by hand.
        val json = """[{"id":"t1","type":"text\/x-signal-plain","filename":"","size":2498,"pending":false}]"""
        val folded = LongText.fold(cut, json) { if (it == "t1") whole.toByteArray() else null }!!
        assertEquals(whole, folded.body)
        assertEquals("", folded.attachmentsJson)
    }

    @Test
    fun `a picture sent with a long text stays`() {
        val json = JSONArray().put(entry("p1", "image/jpeg")).put(entry("t1", LongText.CONTENT_TYPE)).toString()
        val folded = LongText.fold(cut, json) { whole.toByteArray() }!!
        assertEquals(whole, folded.body)
        val left = JSONArray(folded.attachmentsJson)
        assertEquals(1, left.length())
        assertEquals("p1", left.getJSONObject(0).getString("id"))
    }

    @Test
    fun `a pending text waits for the retry`() {
        val json = JSONArray().put(entry("", LongText.CONTENT_TYPE, pending = true)).toString()
        assertNull(LongText.fold(cut, json) { whole.toByteArray() })
    }

    @Test
    fun `an unreadable or oversized text leaves the message as it was`() {
        val json = JSONArray().put(entry("t1", LongText.CONTENT_TYPE)).toString()
        assertNull(LongText.fold(cut, json) { null })
        assertNull(LongText.fold(cut, json) { ByteArray(LongText.MAX_BYTES + 1) { 'a'.code.toByte() } })
    }

    @Test
    fun `no long text, nothing to do`() {
        assertNull(LongText.fold("hi", JSONArray().put(entry("p1", "image/png")).toString()) { null })
        assertNull(LongText.fold("hi", "") { null })
    }

    @Test
    fun `content type with parameters still counts`() {
        assert(LongText.isLongText("text/x-signal-plain; charset=utf-8"))
        assert(!LongText.isLongText("text/plain"))
    }
}
