package com.enpo.connect.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun rememberEnpoAndroidArtworkPainter(): EnpoArtworkPainter {
    val applicationContext = LocalContext.current.applicationContext
    val loader = remember(applicationContext) {
        EnpoAndroidArtworkLoader(applicationContext)
    }
    DisposableEffect(loader) {
        onDispose(loader::clear)
    }
    return remember(loader) { AndroidEnpoArtworkPainter(loader) }
}

private class AndroidEnpoArtworkPainter(
    private val loader: EnpoAndroidArtworkLoader,
) : EnpoArtworkPainter {
    @Composable
    override fun painterFor(artwork: EnpoArtwork): Painter {
        val state by produceState<EnpoArtworkLoadState>(
            initialValue = EnpoArtworkLoadState.Loading,
            key1 = artwork,
            key2 = loader,
        ) {
            value = try {
                EnpoArtworkLoadState.Ready(loader.load(artwork))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                EnpoArtworkLoadState.Failed(failure)
            }
        }

        return when (val current = state) {
            EnpoArtworkLoadState.Loading -> remember(artwork) {
                TransparentArtworkPainter(artwork.sourceSize)
            }
            is EnpoArtworkLoadState.Ready -> remember(current.artwork) {
                EnpoDecodedArtworkPainter(current.artwork)
            }
            is EnpoArtworkLoadState.Failed -> throw IllegalStateException(
                "Unable to decode required ENPO artwork ${artwork.fileName}.",
                current.cause,
            )
        }
    }
}

private class EnpoAndroidArtworkLoader(
    private val applicationContext: Context,
) {
    private val decodeMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val cache = object : LruCache<EnpoArtwork, EnpoDecodedArtwork>(CacheBudgetBytes) {
        override fun sizeOf(key: EnpoArtwork, value: EnpoDecodedArtwork): Int =
            value.bitmap.allocationByteCount.coerceAtLeast(1)
    }

    suspend fun load(artwork: EnpoArtwork): EnpoDecodedArtwork {
        ensureOpen()
        cache.get(artwork)?.let { return it }

        return withContext(Dispatchers.IO) {
            decodeMutex.withLock {
                ensureOpen()
                cache.get(artwork)?.let { return@withLock it }

                val decoded = decode(artwork)
                ensureOpen()
                cache.put(artwork, decoded)
                decoded
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) {
            throw CancellationException("The ENPO artwork loader was disposed.")
        }
    }

    fun clear() {
        closed.set(true)
        cache.evictAll()
    }

    private fun decode(artwork: EnpoArtwork): EnpoDecodedArtwork {
        val assetPath = ComposeDrawableAssetPrefix + artwork.fileName
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        applicationContext.assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Invalid bounds for required ENPO artwork ${artwork.fileName}.")
        }

        val decodeSpec = artwork.decodeSpec
        val preferredSample = enpoArtworkSampleSize(
            width = bounds.outWidth,
            height = bounds.outHeight,
            bytesPerPixel = decodeSpec.bytesPerPixel,
            budgetBytes = PerAssetDecodedBudgetBytes,
        )
        val preferred = decodeAtSample(assetPath, artwork, bounds, decodeSpec, preferredSample)
        if (preferred.bitmap.allocationByteCount.toLong() <= PerAssetDecodedBudgetBytes) {
            return preferred
        }

        // RGB_565 is advisory. If a decoder ignores it, retry once with the conservative
        // four-byte sample rather than accepting an allocation beyond the per-asset bound.
        val conservativeSample = enpoArtworkSampleSize(
            width = bounds.outWidth,
            height = bounds.outHeight,
            bytesPerPixel = ArgbBytesPerPixel,
            budgetBytes = PerAssetDecodedBudgetBytes,
        )
        if (conservativeSample <= preferredSample) {
            preferred.bitmap.recycle()
            throw IOException("Decoded ENPO artwork exceeds its memory budget: ${artwork.fileName}.")
        }

        preferred.bitmap.recycle()
        val conservative = decodeAtSample(
            assetPath,
            artwork,
            bounds,
            decodeSpec,
            conservativeSample,
        )
        if (conservative.bitmap.allocationByteCount.toLong() > PerAssetDecodedBudgetBytes) {
            conservative.bitmap.recycle()
            throw IOException("Decoded ENPO artwork exceeds its memory budget: ${artwork.fileName}.")
        }
        return conservative
    }

    private fun decodeAtSample(
        assetPath: String,
        artwork: EnpoArtwork,
        bounds: BitmapFactory.Options,
        decodeSpec: EnpoArtworkDecodeSpec,
        sampleSize: Int,
    ): EnpoDecodedArtwork {
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inScaled = false
            inPreferredConfig = decodeSpec.config
            @Suppress("DEPRECATION")
            inDither = decodeSpec.dither
        }
        val bitmap = applicationContext.assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: throw IOException("Unable to decode required ENPO artwork ${artwork.fileName}.")

        return EnpoDecodedArtwork(
            bitmap = bitmap,
            sourceWidth = bounds.outWidth,
            sourceHeight = bounds.outHeight,
        )
    }

    private companion object {
        const val ComposeDrawableAssetPrefix =
            "composeResources/com.enpo.connect.resources/drawable/"
        const val PerAssetDecodedBudgetBytes = 1L * 1024L * 1024L
        const val CacheBudgetBytes = 2 * 1024 * 1024
        const val ArgbBytesPerPixel = 4
    }
}

private data class EnpoDecodedArtwork(
    val bitmap: Bitmap,
    val sourceWidth: Int,
    val sourceHeight: Int,
)

private sealed interface EnpoArtworkLoadState {
    data object Loading : EnpoArtworkLoadState
    data class Ready(val artwork: EnpoDecodedArtwork) : EnpoArtworkLoadState
    data class Failed(val cause: IOException) : EnpoArtworkLoadState
}

private data class EnpoArtworkDecodeSpec(
    val config: Bitmap.Config,
    val bytesPerPixel: Int,
    val dither: Boolean,
)

private val EnpoArtwork.decodeSpec: EnpoArtworkDecodeSpec
    get() = when (this) {
        EnpoArtwork.SplashCinematicBackground -> EnpoArtworkDecodeSpec(
            config = Bitmap.Config.RGB_565,
            bytesPerPixel = 2,
            dither = true,
        )
        EnpoArtwork.ConnectLogoDark,
        EnpoArtwork.ConnectLogoLight,
        EnpoArtwork.OrganizationLogoDark,
        EnpoArtwork.OrganizationLogoLight,
        -> EnpoArtworkDecodeSpec(
            config = Bitmap.Config.ARGB_8888,
            bytesPerPixel = 4,
            dither = false,
        )
    }

private val EnpoArtwork.sourceSize: Size
    get() = when (this) {
        EnpoArtwork.SplashCinematicBackground -> Size(852f, 1846f)
        EnpoArtwork.ConnectLogoDark,
        EnpoArtwork.ConnectLogoLight,
        -> Size(1520f, 440f)
        EnpoArtwork.OrganizationLogoDark -> Size(1431f, 1099f)
        EnpoArtwork.OrganizationLogoLight -> Size(1355f, 1161f)
    }

private class TransparentArtworkPainter(
    override val intrinsicSize: Size,
) : Painter() {
    override fun DrawScope.onDraw() = Unit
}

private class EnpoDecodedArtworkPainter(
    artwork: EnpoDecodedArtwork,
) : Painter() {
    private val delegate = BitmapPainter(artwork.bitmap.asImageBitmap())
    override val intrinsicSize = Size(
        artwork.sourceWidth.toFloat(),
        artwork.sourceHeight.toFloat(),
    )

    override fun DrawScope.onDraw() {
        with(delegate) {
            draw(size = this@onDraw.size)
        }
    }
}
