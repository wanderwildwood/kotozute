package com.wanderwildwood.kotozute.feature.desktopsync

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/** Sound as a browser sends it: one channel of 16-bit samples, [offset] bytes into the file. */
internal class Wav(val rate: Int, val offset: Int, val length: Int) {
    val millis: Long get() = length * 1000L / (rate * 2L)
}

/** Reads a WAV's header, or null for anything but the mono 16-bit sound this page records. */
internal fun readWav(bytes: ByteArray): Wav? {
    fun tag(at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
    fun int(at: Int) = (0..3).fold(0) { sum, i -> sum or ((bytes[at + i].toInt() and 0xFF) shl (8 * i)) }
    fun short(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    if (bytes.size < 12 || tag(0) != "RIFF" || tag(8) != "WAVE") return null
    var rate = 0
    var at = 12
    while (at + 8 <= bytes.size) {
        val size = int(at + 4)
        if (size < 0) return null
        val body = at + 8
        when (tag(at)) {
            "fmt " -> {
                if (size < 16 || body + 16 > bytes.size) return null
                if (short(body) != 1 || short(body + 2) != 1 || short(body + 14) != 16) return null
                rate = int(body + 4)
            }
            "data" -> {
                val length = minOf(size, bytes.size - body) and 1.inv()
                return if (rate in 8000..48000 && length > 0) Wav(rate, body, length) else null
            }
        }
        val next = body.toLong() + size + (size and 1)
        if (next > bytes.size) return null
        at = next.toInt()
    }
    return null
}

/** The seven bytes ADTS puts before each AAC frame of [frame] bytes, mono. Null for an odd rate. */
internal fun adtsHeader(rate: Int, frame: Int): ByteArray? {
    val index = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
        .indexOf(rate).takeIf { it >= 0 } ?: return null
    val total = frame + 7
    return byteArrayOf(
        0xFF.toByte(), 0xF1.toByte(),
        ((1 shl 6) or (index shl 2)).toByte(), // AAC-LC; the top bit of "one channel" is 0
        ((1 shl 6) or (total shr 11)).toByte(),
        (total shr 3).toByte(),
        (((total and 7) shl 5) or 0x1F).toByte(),
        0xFC.toByte(),
    )
}

/**
 * Turns what the computer's microphone heard into what the phone's own recorder makes: AAC in
 * ADTS for Signal, narrowband AMR for a text message, each the one its recipients can play.
 */
internal object RecordedVoice {

    enum class Kind(val mime: String, val bitRate: Int, val extension: String) {
        SIGNAL(MediaFormat.MIMETYPE_AUDIO_AAC, 32000, "aac"),
        TEXT(MediaFormat.MIMETYPE_AUDIO_AMR_NB, 12200, "amr"),
    }

    private const val TIMEOUT_US = 10_000L
    /** An encoder that has said nothing for this many turns is not going to. */
    private const val MAX_IDLE_TURNS = 1000

    fun encode(wav: ByteArray, kind: Kind): ByteArray {
        val sound = readWav(wav) ?: throw IllegalArgumentException("not a recording from this page")
        require(kind != Kind.TEXT || sound.rate == 8000) { "a text message's sound is 8 kHz" }

        val format = MediaFormat.createAudioFormat(kind.mime, sound.rate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, kind.bitRate)
            if (kind == Kind.SIGNAL)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val out = ByteArrayOutputStream()
        if (kind == Kind.TEXT) out.write("#!AMR\n".toByteArray(Charsets.US_ASCII))

        val codec = MediaCodec.createEncoderByType(kind.mime)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var read = 0
            var fed = false
            var idle = 0
            while (true) {
                if (!fed) {
                    val i = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val buffer = codec.getInputBuffer(i)!!
                        val n = minOf(buffer.remaining() and 1.inv(), sound.length - read)
                        buffer.put(wav, sound.offset + read, n)
                        val at = read / 2 * 1_000_000L / sound.rate
                        read += n
                        fed = read >= sound.length
                        codec.queueInputBuffer(i, 0, n, at, if (fed) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (o < 0) {
                    if (++idle > MAX_IDLE_TURNS) throw IllegalStateException("the phone's sound encoder stopped answering")
                    continue
                }
                idle = 0
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val frame = ByteArray(info.size)
                    codec.getOutputBuffer(o)!!.apply { position(info.offset) }.get(frame)
                    if (kind == Kind.SIGNAL)
                        out.write(adtsHeader(sound.rate, frame.size) ?: throw IllegalArgumentException("odd sample rate"))
                    out.write(frame)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            runCatching { codec.stop() }
        } finally {
            codec.release()
        }
        return out.toByteArray()
    }
}
