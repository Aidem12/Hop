package io.github.aidem12.hop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.LocaleList
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.data.inItsLanguage
import io.github.aidem12.hop.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/** The real activity on a phone in French, which gets English. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-rFR-w393dp-h852dp-xhdpi")
class LanguageTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun spanishOrElseEnglish() {
        compose.runOnUiThread { Hop.peers.add(Peer("d", "Steam Deck", "deck", last = "wifi")) }
        compose.onNodeWithText("Choose files").assertExists()
        compose.onNodeWithText("Always ready to receive").assertExists()
        assertEquals("en", Locale.getDefault().language)
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(picture)) }
        File("build/screens").mkdirs()
        File("build/screens/10-english.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }

        val context = ApplicationProvider.getApplicationContext<Context>()
        // As Android does: the list of the person, and which of them it would use for an app that has Spanish and English.
        val use = LocaleList::class.java.getMethod("setDefault", LocaleList::class.java, Int::class.javaPrimitiveType)
        for ((languages, text) in listOf("es-MX" to "Recibido", "es-ES" to "Recibido", "es-419" to "Recibido", "es-US,en-US" to "Recibido", "en-GB" to "Received",
            "en-US,es-MX" to "Received", "fr-FR,es-ES" to "Received", "pt-BR" to "Received", "ja-JP" to "Received")) {
            val list = LocaleList.forLanguageTags(languages)
            use.invoke(null, list, (0 until list.size()).firstOrNull { list[it].language in listOf("es", "en") } ?: 0)
            assertEquals(languages, text, context.inItsLanguage().getString(R.string.received))
        }
    }
}
