package com.barrandfarm.podwash.ui.components

import android.content.Context
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import okhttp3.OkHttpClient

/** The process-wide Coil loader: artwork over OkHttp, kept on disk across launches. */
object ArtworkImageLoader {
    private const val DISK_CACHE_BYTES = 100L * 1024 * 1024

    fun create(context: Context): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { OkHttpClient() })) }
        .diskCache {
            DiskCache.Builder()
                .directory(context.cacheDir.resolve("artwork"))
                .maxSizeBytes(DISK_CACHE_BYTES)
                .build()
        }
        .crossfade(true)
        .build()
}
