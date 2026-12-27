/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.wanderwildwood.kotozute.feature.gallery

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.ExoPlayerFactory
import com.google.android.exoplayer2.source.ExtractorMediaSource
import com.google.android.exoplayer2.trackselection.AdaptiveTrackSelection
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector
import com.google.android.exoplayer2.upstream.DefaultDataSourceFactory
import com.google.android.exoplayer2.util.Util
import com.google.android.mms.ContentType
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.util.einkDialog
import com.wanderwildwood.kotozute.common.DarkMode
import com.wanderwildwood.kotozute.common.base.QkRealmAdapter
import com.wanderwildwood.kotozute.common.base.QkViewHolder
import com.wanderwildwood.kotozute.extensions.isImage
import com.wanderwildwood.kotozute.extensions.isVideo
import com.wanderwildwood.kotozute.model.MmsPart
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.wanderwildwood.kotozute.common.util.extensions.setVisible
import com.wanderwildwood.kotozute.picture.PictureLimit
import com.wanderwildwood.kotozute.picture.PictureTooLargeException
import com.wanderwildwood.kotozute.util.GlideApp
import io.reactivex.subjects.PublishSubject
import io.reactivex.subjects.Subject
import java.util.*
import javax.inject.Inject
import com.wanderwildwood.kotozute.databinding.GalleryImagePageBinding
import com.wanderwildwood.kotozute.databinding.GalleryVideoPageBinding

class GalleryPagerAdapter @Inject constructor(private val context: Context) : QkRealmAdapter<MmsPart, QkViewHolder>() {

    companion object {
        private const val VIEW_TYPE_INVALID = 0
        private const val VIEW_TYPE_IMAGE = 1
        private const val VIEW_TYPE_VIDEO = 2
    }

    val clicks: Subject<View> = PublishSubject.create()

    private val contentResolver = context.contentResolver
    private val exoPlayers = Collections.newSetFromMap(WeakHashMap<ExoPlayer?, Boolean>())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QkViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return QkViewHolder(when (viewType) {
            VIEW_TYPE_IMAGE -> GalleryImagePageBinding.inflate(inflater, parent, false).let { page ->
                DarkMode.keep(page.image)
                // It takes its own touches, to zoom, so the page never hears them.
                page.image.setOnClickListener(clicks::onNext)
                page.root
            }

            VIEW_TYPE_VIDEO -> GalleryVideoPageBinding.inflate(inflater, parent, false).root

            else -> inflater.inflate(R.layout.gallery_invalid_page, parent, false)

        }.apply { setOnClickListener(clicks::onNext) })
    }

    override fun onBindViewHolder(holder: QkViewHolder, position: Int) {
        val part = getItem(position) ?: return
        when (getItemViewType(position)) {
            VIEW_TYPE_IMAGE -> {
                val page = GalleryImagePageBinding.bind(holder.itemView)
                page.message.setVisible(false)
                // We need to explicitly request a gif from glide for animations to work
                when (part.getUri().let(contentResolver::getType)) {
                    ContentType.IMAGE_GIF -> GlideApp.with(context)
                            .asGif()
                            .load(part.getUri())
                            .listener(sayWhyNot(page))
                            .into(page.image)

                    // Full size, not fitted to the page, or 100% would be a stretched thumbnail.
                    // A very large one is scaled down to this edge; saving still keeps all of it.
                    else -> GlideApp.with(context)
                            .asBitmap()
                            .centerInside()
                            .override(PictureLimit.VIEWER_EDGE)
                            .load(part.getUri())
                            .listener(sayWhyNot(page))
                            .into(page.image)
                }
            }

            VIEW_TYPE_VIDEO -> {
                val videoTrackSelectionFactory = AdaptiveTrackSelection.Factory(null)
                val trackSelector = DefaultTrackSelector(videoTrackSelectionFactory)
                val exoPlayer = ExoPlayerFactory.newSimpleInstance(context, trackSelector)
                val video = GalleryVideoPageBinding.bind(holder.itemView).video
                video.player = exoPlayer
                // A video that cannot be played says so, in a dialog that stays until pressed,
                // rather than a blank page.
                exoPlayer?.addListener(object : com.google.android.exoplayer2.Player.EventListener {
                    override fun onPlayerError(error: com.google.android.exoplayer2.ExoPlaybackException?) {
                        val page = video.context
                        if ((page as? android.app.Activity)?.isFinishing == true) return
                        page.einkDialog()
                            .setMessage(R.string.gallery_video_failed)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                })
                exoPlayers.add(exoPlayer)

                val dataSourceFactory = DefaultDataSourceFactory(context, Util.getUserAgent(context, "Messaging"))
                val videoSource = ExtractorMediaSource.Factory(dataSourceFactory).createMediaSource(part.getUri())
                exoPlayer?.prepare(videoSource)
            }
        }
    }

    /** A picture that will not open says so on its page, which was black and empty. */
    private fun <T : Any> sayWhyNot(page: GalleryImagePageBinding) = object : RequestListener<T> {
        override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<T>, isFirstResource: Boolean): Boolean {
            val tooLarge = e?.rootCauses.orEmpty().any { it is PictureTooLargeException }
            page.message.setText(if (tooLarge) R.string.gallery_picture_too_large else R.string.gallery_error)
            page.message.setVisible(true)
            return false
        }

        override fun onResourceReady(resource: T, model: Any, target: Target<T>?, dataSource: DataSource, isFirstResource: Boolean) = false
    }

    override fun getItemViewType(position: Int): Int {
        val part = getItem(position)
        return when {
            part?.isImage() == true -> VIEW_TYPE_IMAGE
            part?.isVideo() == true -> VIEW_TYPE_VIDEO
            else -> VIEW_TYPE_INVALID
        }
    }

    fun destroy() {
        exoPlayers.forEach { exoPlayer -> exoPlayer?.release() }
    }

}
