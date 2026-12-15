package com.wanderwildwood.kotozute.common.util

import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.util.AttachmentWords.Item
import com.wanderwildwood.kotozute.common.util.AttachmentWords.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A message with no text is named for what it carries. The case that started this: a voice
 * note announced as "Image attachment".
 */
class AttachmentWordsTest {

    private fun one(type: String, voice: Boolean = false, gif: Boolean = false) =
        AttachmentWords.kindOf(listOf(Item(type, voice, gif)))

    @Test
    fun nothingAttachedHasNoWord() {
        assertNull(AttachmentWords.kindOf(emptyList()))
        assertNull(AttachmentWords.wordForSignal(""))
        assertNull(AttachmentWords.wordForParts(emptyList()))
    }

    @Test
    fun aPictureIsAPhoto() {
        assertEquals(Kind.PHOTO, one("image/jpeg"))
        assertEquals(Kind.PHOTO, one("IMAGE/PNG"))
    }

    @Test
    fun aVoiceNoteIsAVoiceMessageByItsFlagOrByBeingAudio() {
        assertEquals(Kind.VOICE, one("audio/aac", voice = true))
        assertEquals(Kind.VOICE, one("audio/ogg"))
        // The flag wins over a type that says nothing.
        assertEquals(Kind.VOICE, one("", voice = true))
    }

    @Test
    fun aVideoIsAVideoUnlessItIsAGif() {
        assertEquals(Kind.VIDEO, one("video/mp4"))
        assertEquals(Kind.GIF, one("video/mp4", gif = true))
        assertEquals(Kind.GIF, one("image/gif"))
    }

    @Test
    fun anythingElseWithATypeIsAFile() {
        assertEquals(Kind.FILE, one("application/pdf"))
        assertEquals(Kind.FILE, one("application/epub+zip"))
        assertEquals(Kind.FILE, one("text/x-vcard"))
    }

    @Test
    fun noTypeOnRecordClaimsNothing() {
        assertEquals(Kind.OTHER, one(""))
        assertEquals(Kind.OTHER, one("  "))
    }

    @Test
    fun severalTogetherAreNamedInSignalsOrder() {
        val photo = Item("image/jpeg")
        val video = Item("video/mp4")
        val voice = Item("audio/aac", voice = true)
        val file = Item("application/pdf")
        assertEquals(Kind.PHOTO, AttachmentWords.kindOf(listOf(photo, photo)))
        assertEquals(Kind.VIDEO, AttachmentWords.kindOf(listOf(photo, video)))
        assertEquals(Kind.VOICE, AttachmentWords.kindOf(listOf(photo, video, voice)))
        assertEquals(Kind.FILE, AttachmentWords.kindOf(listOf(photo, voice, file)))
        assertEquals(Kind.PHOTO, AttachmentWords.kindOf(listOf(Item(""), photo)))
    }

    @Test
    fun everyKindHasItsOwnWord() {
        assertEquals(R.string.signal_attachment_photo, AttachmentWords.wordFor(Kind.PHOTO))
        assertEquals(R.string.signal_voice_message, AttachmentWords.wordFor(Kind.VOICE))
        assertEquals(R.string.signal_attachment_video, AttachmentWords.wordFor(Kind.VIDEO))
        assertEquals(R.string.signal_gif, AttachmentWords.wordFor(Kind.GIF))
        assertEquals(R.string.signal_attachment_file, AttachmentWords.wordFor(Kind.FILE))
        assertEquals(R.string.signal_pinned_attachment, AttachmentWords.wordFor(Kind.OTHER))
        assertEquals(Kind.values().size, Kind.values().map { AttachmentWords.wordFor(it) }.toSet().size)
    }

    @Test
    fun anMmsIsNamedForItsMediaNotItsTextOrLayout() {
        assertEquals(
            R.string.signal_attachment_photo,
            AttachmentWords.wordForParts(listOf("application/smil", "text/plain", "image/jpeg"))
        )
        assertEquals(
            R.string.signal_voice_message,
            AttachmentWords.wordForParts(listOf("application/smil", "audio/amr"))
        )
        assertNull(AttachmentWords.wordForParts(listOf("application/smil", "text/plain")))
    }
}
