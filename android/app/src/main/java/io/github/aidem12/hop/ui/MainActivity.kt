package io.github.aidem12.hop.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.R
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.data.HopService
import io.github.aidem12.hop.data.language
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { choose(it, true) }
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { Hop.permissionsChanged() }

    private fun say(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun choose(uris: List<Uri>, more: Boolean) = Hop.choose(uris, more) { say(R.string.unreadable) }

    /** Files shared from another app. */
    private fun shared(intent: Intent?) {
        val uris = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
            else -> return
        }
        if (uris.isEmpty()) say(R.string.unreadable) else choose(uris, false)
    }

    private fun open(intent: Intent) = try { startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: ActivityNotFoundException) { say(R.string.no_app) }

    /** Deleted or moved since it arrived. */
    private fun gone(uri: Uri) = runCatching { contentResolver.query(uri, null, null, null, null)?.use { it.count == 0 } ?: true }.getOrDefault(true)

    private fun open(file: Saved) {
        val uri = Uri.parse(file.uri)
        if (gone(uri)) return say(R.string.gone)
        open(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri)))
    }

    private fun share(files: List<Saved>) {
        val uris = ArrayList(files.map { Uri.parse(it.uri) }.filterNot(::gone))
        if (uris.isEmpty()) return say(R.string.gone)
        val type = uris.map { contentResolver.getType(it) }.distinct().singleOrNull() ?: "*/*"
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = type
        intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        open(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }

    private fun permissions() = buildList {
        if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_SCAN) }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val language = language()
        applyOverrideConfiguration(language)
        Locale.setDefault(language.locales[0])          // for the dates
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        val actions = Actions(
            pick = { try { pick.launch(arrayOf("*/*")) } catch (_: ActivityNotFoundException) { say(R.string.no_app) } },
            allowBluetooth = { ask.launch(permissions()) }, open = ::open, share = ::share, say = ::say,
        )
        setContent { HopTheme { Screen(actions) } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { Hop.watch() } }
        if (savedInstanceState == null) {
            shared(intent)
            if (permissions().isNotEmpty()) ask.launch(permissions())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shared(intent)
    }

    override fun onResume() {
        super.onResume()
        Hop.permissionsChanged()
        if (Hop.peers.all.isNotEmpty()) HopService.update(this)
    }
}
