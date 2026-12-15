package com.wanderwildwood.kotozute.common.util

import androidx.annotation.StringRes
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.signal.VoiceNotes
import org.json.JSONArray

/**
 * The one word for what a message with no text carries: "Photo", "Voice message", "Video".
 *
 * A notification and the pinned bar each have a single line and no picture to show, and both
 * used to say the same thing for everything -- a voice note was announced as "Image
 * attachment". The words and their order are Signal's `ThreadBodyUtil.getFormattedBodyForMms`:
 * a file before a voice message, then a GIF, a video, a photo.
 */
object AttachmentWords {

    enum class Kind { FILE, VOICE, GIF, VIDEO, PHOTO, OTHER }

    /** One attachment: its content type, and the two flags a Signal sender may have set. */
    data class Item(val type: String, val voice: Boolean = false, val gif: Boolean = false)

    /** What the attachments together are called, or null when there are none. */
    fun kindOf(items: List<Item>): Kind? {
        if (items.isEmpty()) return null
        val kinds = items.map { kindOf(it) }
        return Kind.values().first { it in kinds }
    }

    private fun kindOf(item: Item): Kind {
        val type = item.type.trim().lowercase()
        return when {
            // The same reading as the thread's own rows: the flag, or anything audio.
            item.voice || VoiceNotes.isPlayableAudio(type) -> Kind.VOICE
            item.gif || type == "image/gif" -> Kind.GIF
            type.startsWith("video/") -> Kind.VIDEO
            type.startsWith("image/") -> Kind.PHOTO
            // No type on record says nothing about what it is, so nothing is claimed.
            type.isBlank() -> Kind.OTHER
            else -> Kind.FILE
        }
    }

    @StringRes
    fun wordFor(kind: Kind): Int = when (kind) {
        Kind.FILE -> R.string.signal_attachment_file
        Kind.VOICE -> R.string.signal_voice_message
        Kind.GIF -> R.string.signal_gif
        Kind.VIDEO -> R.string.signal_attachment_video
        Kind.PHOTO -> R.string.signal_attachment_photo
        Kind.OTHER -> R.string.signal_pinned_attachment
    }

    /**
     * The word for a Signal message's stored attachment list, or null when it has none.
     * A list that cannot be read is still an attachment, and is called only that.
     */
    @StringRes
    fun wordForSignal(attachmentsJson: String): Int? {
        if (attachmentsJson.isBlank()) return null
        val items = runCatching {
            val all = JSONArray(attachmentsJson)
            (0 until all.length()).mapNotNull { all.optJSONObject(it) }.map {
                Item(it.optString("type"), it.optBoolean("voice"), it.optBoolean("gif"))
            }
        }.getOrNull() ?: return wordFor(Kind.OTHER)
        return kindOf(items)?.let { wordFor(it) }
    }

    /** The word for an MMS, from its parts' content types; its text and layout are not attachments. */
    @StringRes
    fun wordForParts(types: List<String>): Int? = kindOf(
        types.filter { it.lowercase() != "text/plain" && it.lowercase() != "application/smil" }.map { Item(it) }
    )?.let { wordFor(it) }
}
