/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.wanderwildwood.kotozute.picture

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.ParcelFileDescriptor
import com.bumptech.glide.Registry
import com.bumptech.glide.load.Option
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.ResourceDecoder
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.engine.Resource
import com.bumptech.glide.load.resource.gif.GifDrawable
import com.bumptech.glide.util.ByteBufferUtil
import timber.log.Timber
import java.io.InputStream
import java.nio.ByteBuffer

/** Why a picture was not opened, among a failed load's root causes. */
class PictureTooLargeException : Exception("picture too large to open")

/**
 * Stops Glide opening a picture past [PictureLimit]. Signal Android's `OversizedImageDecoder`
 * and its siblings (commit 2649478c08) in one class.
 *
 * It says it handles a picture that is too large, and then fails. The failure is a
 * [GlideException] so that Glide leaves that way of decoding instead of trying the next decoder
 * for it. Every way that ends in a full decode needs its own guard, registered first.
 */
class OversizedPictureDecoder<Data : Any, Decoded : Any>(
    private val tooLarge: (Data) -> Boolean
) : ResourceDecoder<Data, Decoded> {

    override fun handles(source: Data, options: Options): Boolean =
        blocks(source, own = options.get(OWN_PICTURE) == true)

    /** Apart from [handles] because Glide's options need Android, and a unit test has none. */
    internal fun blocks(source: Data, own: Boolean): Boolean = try {
        !own && tooLarge(source)
    } catch (e: Exception) {
        Timber.w(e, "could not check a picture's size, so it is not opened")
        true
    }

    override fun decode(source: Data, width: Int, height: Int, options: Options): Resource<Decoded>? {
        throw GlideException("Picture is too large to open", PictureTooLargeException())
    }

    companion object {
        /** Set when shrinking a picture picked on this phone to send it: that one is let through. */
        val OWN_PICTURE: Option<Boolean> by lazy {
            Option.memory("com.wanderwildwood.kotozute.picture.OWN_PICTURE", false)
        }

        /** Glide can rewind a stream by 5 MB, and the decoders after this one need it rewound. */
        private const val MAX_STREAM_READ = 4L * 1024 * 1024

        private val stream: (InputStream) -> Boolean = { PictureLimit.tooLarge(it, MAX_STREAM_READ) }
        private val buffer: (ByteBuffer) -> Boolean =
            { data -> ByteBufferUtil.toStream(data.duplicate()).use { PictureLimit.tooLarge(it) } }
        private val descriptor: (ParcelFileDescriptor) -> Boolean =
            { PictureLimit.tooLarge(it.fileDescriptor) }

        fun register(registry: Registry) {
            registry.prepend(InputStream::class.java, Bitmap::class.java, OversizedPictureDecoder(stream))
            registry.prepend(ByteBuffer::class.java, Bitmap::class.java, OversizedPictureDecoder(buffer))
            registry.prepend(ParcelFileDescriptor::class.java, Bitmap::class.java, OversizedPictureDecoder(descriptor))
            registry.prepend(InputStream::class.java, BitmapDrawable::class.java, OversizedPictureDecoder(stream))
            registry.prepend(ByteBuffer::class.java, BitmapDrawable::class.java, OversizedPictureDecoder(buffer))
            registry.prepend(ParcelFileDescriptor::class.java, BitmapDrawable::class.java, OversizedPictureDecoder(descriptor))
            registry.prepend(InputStream::class.java, GifDrawable::class.java, OversizedPictureDecoder(stream))
            registry.prepend(ByteBuffer::class.java, GifDrawable::class.java, OversizedPictureDecoder(buffer))
        }
    }
}
