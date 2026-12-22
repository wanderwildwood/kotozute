package com.wanderwildwood.kotozute.common.util

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Hands a tapped Google Maps link to Atlas, when Atlas is on the phone and can read one.
 *
 * The link goes over as shared text, which only an Atlas that knows these links answers; with an
 * older Atlas, or none, the link opens in the browser as any other. Nothing is looked up here.
 */
object MapLinks {

    private const val ATLAS = "com.wanderwildwood.chizu"
    private val GOOGLE = Regex("""^(www\.|maps\.)?google\.(?:[a-z]{2,3}|com?\.[a-z]{2})$""")

    /** True for a link to Google Maps, long or short, by its [host] and [path]. */
    fun isGoogleMaps(host: String?, path: String?): Boolean {
        val name = host?.lowercase() ?: return false
        val rest = path.orEmpty()
        if (name == "maps.app.goo.gl") return rest.length > 1
        if (name == "goo.gl") return rest.startsWith("/maps/")
        val google = GOOGLE.find(name) ?: return false
        return google.groupValues[1] == "maps." || rest == "/maps" || rest.startsWith("/maps/")
    }

    /** The intent that shows [uri] in Atlas, or null when it is no map link or Atlas cannot take it. */
    fun toAtlas(context: Context, uri: Uri): Intent? {
        if (!isGoogleMaps(uri.host, uri.path)) return null
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .setPackage(ATLAS)
            .putExtra(Intent.EXTRA_TEXT, uri.toString())
        return intent.takeIf { context.packageManager.resolveActivity(it, 0) != null }
    }
}
