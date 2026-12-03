package com.wanderwildwood.kotozute.signalstore

import org.json.JSONArray

/**
 * A long Signal message, put back together.
 *
 * Signal never sends a body over 2048 bytes inline (`EnvelopeContentValidator` refuses one).
 * A longer message goes as two parts: the body cut to the limit, and the whole text as an
 * attachment of type `text/x-signal-plain` (`MessageUtil.getSplitMessage`). Upstream shows
 * the attachment's text in place of the cut body (`LongMessageResolveer.readFullBody`) and
 * never shows the attachment itself.
 *
 * This app filed the cut body as the message and the text file as an attachment beside it, so
 * a long message read as if it stopped at about two thousand characters.
 *
 * [fold] swaps the body for the attachment's text and drops that entry, once the text is
 * here. While it is still pending the entry stays, so the retry pass can fold it later.
 */
internal object LongText {

    const val CONTENT_TYPE = "text/x-signal-plain"
    private const val SUBTYPE = "x-signal-plain"

    /** Upstream's ceiling for a whole message, long text included (`MAX_TOTAL_BODY_SIZE_BYTES`). */
    const val MAX_BYTES = 64 * 1024

    data class Folded(val body: String, val attachmentsJson: String, val usedIds: List<String>)

    fun isLongText(type: String?): Boolean =
        type != null && type.substringBefore(';').trim().equals(CONTENT_TYPE, ignoreCase = true)

    /**
     * @param read the bytes behind a stored attachment id, or null.
     * @return the message with its whole text, or null when there is nothing to fold.
     */
    fun fold(body: String, attachmentsJson: String, read: (String) -> ByteArray?): Folded? {
        // A cheap look before parsing, without the slash: Android's org.json writes "/" as "\/",
        // so the stored list says text\/x-signal-plain and never matched the whole type, and no
        // long message was ever put back together on a phone (the JVM's tests wrote it plain).
        if (attachmentsJson.isBlank() || !attachmentsJson.contains(SUBTYPE, ignoreCase = true)) return null
        val entries = runCatching { JSONArray(attachmentsJson) }.getOrNull() ?: return null
        var text: String? = null
        val kept = JSONArray()
        val used = mutableListOf<String>()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i)
            if (entry != null && text == null && isLongText(entry.optString("type")) &&
                !entry.optBoolean("pending", false)
            ) {
                val id = entry.optString("id")
                val bytes = if (id.isBlank()) null else read(id)
                val whole = bytes?.takeIf { it.size <= MAX_BYTES }?.toString(Charsets.UTF_8)
                if (!whole.isNullOrBlank()) {
                    text = whole
                    used += id
                    continue
                }
            }
            kept.put(entries.get(i))
        }
        val whole = text ?: return null
        return Folded(
            body = whole,
            attachmentsJson = if (kept.length() == 0) "" else kept.toString(),
            usedIds = used
        )
    }
}
