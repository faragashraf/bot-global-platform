package com.enpo.connect.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.painter.Painter
import com.enpo.connect.resources.Res
import com.enpo.connect.resources.connect_logo_dark
import com.enpo.connect.resources.connect_logo_light
import com.enpo.connect.resources.organization_logo_dark
import com.enpo.connect.resources.organization_logo_light
import com.enpo.connect.resources.splash_cinematic_background
import org.jetbrains.compose.resources.painterResource

enum class EnpoArtwork(val fileName: String) {
    SplashCinematicBackground("splash_cinematic_background.png"),
    ConnectLogoDark("connect_logo_dark.png"),
    ConnectLogoLight("connect_logo_light.png"),
    OrganizationLogoDark("organization_logo_dark.png"),
    OrganizationLogoLight("organization_logo_light.png"),
}

@Stable
fun interface EnpoArtworkPainter {
    @Composable
    fun painterFor(artwork: EnpoArtwork): Painter
}

private object ResourceEnpoArtworkPainter : EnpoArtworkPainter {
    @Composable
    override fun painterFor(artwork: EnpoArtwork): Painter = painterResource(
        when (artwork) {
            EnpoArtwork.SplashCinematicBackground -> Res.drawable.splash_cinematic_background
            EnpoArtwork.ConnectLogoDark -> Res.drawable.connect_logo_dark
            EnpoArtwork.ConnectLogoLight -> Res.drawable.connect_logo_light
            EnpoArtwork.OrganizationLogoDark -> Res.drawable.organization_logo_dark
            EnpoArtwork.OrganizationLogoLight -> Res.drawable.organization_logo_light
        },
    )
}

val LocalEnpoArtworkPainter = staticCompositionLocalOf<EnpoArtworkPainter> {
    ResourceEnpoArtworkPainter
}

@Composable
internal fun enpoArtworkPainter(artwork: EnpoArtwork): Painter =
    LocalEnpoArtworkPainter.current.painterFor(artwork)

internal fun enpoArtworkSampleSize(
    width: Int,
    height: Int,
    bytesPerPixel: Int,
    budgetBytes: Long,
): Int {
    require(width > 0) { "Artwork width must be positive." }
    require(height > 0) { "Artwork height must be positive." }
    require(bytesPerPixel > 0) { "Artwork bytes per pixel must be positive." }
    require(budgetBytes >= bytesPerPixel.toLong()) {
        "Artwork budget must hold at least one pixel."
    }

    val pixelBudget = budgetBytes / bytesPerPixel.toLong()
    var sample = 1L
    while (true) {
        val sampledWidth = ceilDivide(width.toLong(), sample)
        val sampledHeight = ceilDivide(height.toLong(), sample)
        if (sampledWidth <= pixelBudget / sampledHeight) {
            return sample.toInt()
        }
        require(sample <= Int.MAX_VALUE.toLong() / 2L) {
            "Artwork cannot fit the budget with a positive power-of-two sample size."
        }
        sample *= 2L
    }
}

private fun ceilDivide(value: Long, divisor: Long): Long =
    value / divisor + if (value % divisor == 0L) 0L else 1L
