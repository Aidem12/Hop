package io.github.aidem12.hop

import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.core.Progress
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.core.Source
import io.github.aidem12.hop.core.State
import io.github.aidem12.hop.data.Entry
import io.github.aidem12.hop.data.Found
import io.github.aidem12.hop.data.History
import io.github.aidem12.hop.data.HopService
import io.github.aidem12.hop.data.Pick
import io.github.aidem12.hop.ui.Actions
import io.github.aidem12.hop.ui.HopTheme
import io.github.aidem12.hop.ui.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Every situation of the app, drawn to build/screens to look at them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "es-w393dp-h852dp-xhdpi")
class ScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val said = ArrayList<Int>()

    /** The state can only be changed by Hop itself; the test needs situations that take two devices. */
    private fun put(name: String, value: Any?) = compose.runOnUiThread {
        Hop::class.java.declaredMethods.single { it.name == "set$name" }.apply { isAccessible = true }.invoke(Hop, value)
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val folder = File("build/screens").apply { mkdirs() }
        val view = compose.activity.window.decorView
        val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(picture)) }
        File(folder, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Test fun everySituation() {
        compose.setContent { HopTheme { Screen(Actions({}, {}, {}, {}, { said += it })) } }
        shot("1-empty")
        compose.runOnUiThread { Hop.peers.add(Peer("d", "Steam Deck", "deck", listOf("192.168.1.40"), bluetooth = "AA:BB:CC:DD:EE:FF", last = "bluetooth")); Hop.peers.add(Peer("p", "Mi PC", "pc", last = "wifi")) }
        put("Unprepared", setOf("d"))
        shot("2-linked")
        compose.onNodeWithContentDescription("Ajustes de Steam Deck").performClick()
        compose.onNodeWithText("Preparar Bluetooth").assertExists()
        shot("2-settings")
        for ((name, use) in listOf("Bluetooth" to "bluetooth", "WiFi" to "wifi", "Automática" to "auto")) {
            compose.onNodeWithText(name).performClick()
            assertEquals(use to false, Hop.peers.get("d")!!.run { this.use to told })     // the other one does not know
            if (use != "auto") assertEquals(listOf(use), Hop.ways(Hop.peers.get("d")!!))
        }
        compose.onNodeWithText("Listo").performScrollTo().performClick()
        compose.onNodeWithText("Preparar Bluetooth").assertDoesNotExist()       // it is in the settings
        put("Unprepared", emptySet<String>())
        put("BluetoothReady", setOf("d"))
        assertEquals(listOf("wifi", "bluetooth"), Hop.ways(Hop.peers.get("d")!!))
        assertEquals(listOf("wifi"), Hop.ways(Hop.peers.get("p")!!))
        assertNull(Hop.target)                           // with two devices the person chooses

        put("Chosen", listOf("IMG_2041.jpg", "IMG_2042.jpg", "informe.pdf").map { Pick(Source(it, 3_400_000) { error("") }, Uri.parse("content://x/$it"), it.endsWith("jpg")) })
        compose.onNodeWithContentDescription("Quitar informe.pdf").performClick()
        compose.onNodeWithContentDescription("Ampliar IMG_2041.jpg").performClick()
        compose.onNodeWithContentDescription("Cerrar").performClick()
        assertNull(Hop.way(Hop.peers.get("d")!!))       // not known yet
        put("Near", setOf("p"))
        assertNull(Hop.way(Hop.peers.get("d")!!))       // Bluetooth has not answered yet
        assertFalse(Hop.off(Hop.peers.get("d")!!, "bluetooth"))
        put("Reached", mapOf("d" to false))
        assertNull(Hop.way(Hop.peers.get("d")!!))
        assertTrue(Hop.off(Hop.peers.get("d")!!, "bluetooth"))
        put("Reached", mapOf("d" to true))
        assertEquals(listOf("bluetooth", "wifi"), listOf("d", "p").map { Hop.way(Hop.peers.get(it)!!) })
        assertEquals(listOf(true, false), listOf("wifi", "bluetooth").map { Hop.off(Hop.peers.get("d")!!, it) })
        val d = Hop.peers.get("d")!!
        assertEquals(listOf(null, "bluetooth"), listOf("wifi", "bluetooth").map { Hop.way(d.copy(use = it)) })
        put("Near", setOf("d", "p"))
        assertEquals(listOf("wifi", "wifi", "bluetooth"), listOf("auto", "wifi", "bluetooth").map { Hop.way(d.copy(use = it)) })
        put("Near", setOf("p"))
        put("WithoutBluetooth", setOf("d"))
        assertNull(Hop.way(Hop.peers.get("d")!!))       // neither of the two
        shot("3-off")
        put("WithoutBluetooth", emptySet<String>())
        compose.onNodeWithText("Enviar (2 archivos)").performClick()
        assertEquals(listOf(R.string.aim_first), said)
        compose.onNodeWithText("Steam Deck").performClick()
        assertEquals("d", Hop.target?.id)
        assertNull(Hop.sending)                          // choosing a device sends nothing
        shot("3-chosen")
        val progress = Progress("1", State.Running, 6_800_000, 4_200_000, 2, 1, "IMG_2042.jpg", "wifi")
        put("Sending", Shown(progress, "Steam Deck"))
        shot("4-wifi")
        put("Sending", Shown(progress.copy(route = "bluetooth", done = 4_500_000), "Steam Deck"))
        shot("5-bluetooth")
        put("Sending", Shown(progress.copy(state = State.Failed, error = "unreachable"), "Steam Deck"))
        shot("6-failed")
        compose.onNodeWithText("Listo").performClick()
        assertNull(Hop.sending)

        put("Chosen", emptyList<Source>())
        val photo = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3366CC.toInt()) }
        Hop.history.keep("1", photo)
        compose.runOnUiThread {
            Hop.history.add(Entry("1", true, "Steam Deck", System.currentTimeMillis() - 90_000_000, "bluetooth", listOf(Saved("IMG_2041.jpg", ""))))
            Hop.history.add(Entry("2", false, "Mi PC", System.currentTimeMillis(), "wifi", listOf(Saved("informe.pdf", "content://x"))))
            Hop.history.add(Entry("2", false, "Mi PC", System.currentTimeMillis(), "wifi", listOf(Saved("informe.pdf", "content://x"))))
        }
        assertEquals(listOf("2", "1"), Hop.history.all.map { it.id })
        assertEquals(Hop.history.all, History(compose.activity).all)      // it is still there after closing
        assertEquals(240, Hop.history.picture("1")!!.width)
        compose.onNodeWithText("informe.pdf").performScrollTo()
        shot("7-received")
        compose.onNodeWithContentDescription("Ampliar IMG_2041.jpg").performScrollTo().performClick()       // the picture that was kept
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("IMG_2041.jpg").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Cerrar").performClick()
        compose.onNodeWithText("Borrar").performScrollTo().performClick()
        compose.onNodeWithText("Cancelar").performClick()
        assertEquals(2, Hop.history.all.size)                                // it asks first
        compose.onNodeWithText("Borrar").performScrollTo().performClick()
        compose.onNode(hasText("Borrar") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); Hop.history.all.size == 1 }
        assertEquals(listOf("content://x"), shadowOf(compose.activity.contentResolver).deletedUris.map { it.toString() })

        val three = listOf(Saved("a.jpg", "content://a"), Saved("b.pdf", "content://b"), Saved("c.png", "content://c"))
        Hop.history.keep("3", photo)
        compose.runOnUiThread { Hop.history.add(Entry("3", false, "Steam Deck", System.currentTimeMillis(), "bluetooth", three)) }
        compose.onNodeWithContentDescription("Borrar b.pdf").performScrollTo()
        shot("7-several")
        compose.runOnUiThread { Hop.history.drop("3", three[0]) }
        assertEquals(three.drop(1), Hop.history.all[0].files)
        assertEquals(Hop.history.all, History(compose.activity).all)
        // Its picture is never read: here on Windows it would stay open and could not be deleted.
        History(compose.activity).run {
            val kept = File(compose.activity.filesDir, "pictures/4.jpg")
            keep("4", photo)
            add(Entry("4", false, "Steam Deck", 0, "wifi", three))
            drop("4", three[1])
            assertTrue(kept.exists())
            drop("4", three[0])
            assertFalse(kept.exists())                                       // it was of the one that is gone
            drop("4", three[2])
            assertEquals(Hop.history.all, all)
        }

        // Without notices, what arrives is not announced; with them, it is.
        val notices = shadowOf(compose.activity.getSystemService(NotificationManager::class.java))
        val end = progress.copy(id = "9", state = State.Done)
        compose.onNodeWithText("Notificaciones").performScrollTo().performClick()
        shot("7-notices")
        assertFalse(Hop.notices)
        HopService.ended(compose.activity, "Mi PC", end, three.take(1))
        assertEquals(0, notices.size())
        compose.onNodeWithText("Notificaciones").performClick()
        HopService.ended(compose.activity, "Mi PC", end, three.take(1))
        assertEquals(1, notices.size())

        put("Linking", Linking.Search(listOf(Found("x", "Steam Deck", "deck", "192.168.1.40", 47321), Found("y", "Mi PC", "pc", null, 0, "AA:BB:CC:DD:EE:FF")), false))
        shot("8-search")
        compose.onNodeWithText("No aparece: escribir su dirección").performScrollTo().performClick()
        compose.onNodeWithText("Conectar").performScrollTo().performClick()
        compose.onNodeWithText("Escribe una dirección como 192.168.1.20").assertExists()
        put("Linking", Linking.Code("482915", Peer("x", "Steam Deck", "deck")))
        shot("9-code")
        assertTrue(File("build/screens").list()!!.size >= 9)
    }
}
