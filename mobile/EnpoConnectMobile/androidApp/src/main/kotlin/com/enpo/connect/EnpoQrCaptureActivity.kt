package com.enpo.connect

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
import com.enpo.connect.app.state.EnpoAppState
import com.enpo.connect.app.state.EnpoLegacyStorageCompatibility
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import java.util.Locale

class EnpoQrCaptureActivity : CaptureActivity() {
    override fun attachBaseContext(newBase: Context) {
        val storedLanguage = AndroidPreferenceStore(
            newBase,
            EnpoLegacyStorageCompatibility.ApplicationPreferencesFile,
        ).string(EnpoLegacyStorageCompatibility.LanguagePreferenceKey)
        val languageTag = EnpoAppState.languageTagForStoredPreference(storedLanguage)
        val locale = Locale.forLanguageTag(languageTag)
        val configuration = Configuration(newBase.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun initializeContent(): DecoratedBarcodeView {
        setContentView(R.layout.activity_enpo_qr_capture)
        return findViewById<DecoratedBarcodeView>(R.id.zxing_barcode_scanner).also {
            it.barcodeView.setUseTextureView(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        findViewById<View>(R.id.enpo_scanner_close).setOnClickListener { finish() }
        val prompt = intent.getStringExtra(Intents.Scan.PROMPT_MESSAGE).orEmpty()
        findViewById<DecoratedBarcodeView>(R.id.zxing_barcode_scanner).statusView.apply {
            val rightToLeft = prompt.hasRightToLeftBaseDirection()
            layoutDirection = if (rightToLeft) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            textDirection = if (rightToLeft) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_CENTER
        }
    }

    private fun String.hasRightToLeftBaseDirection(): Boolean = firstNotNullOfOrNull { character ->
        when (Character.getDirectionality(character)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> false
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            -> true
            else -> null
        }
    } ?: false
}
