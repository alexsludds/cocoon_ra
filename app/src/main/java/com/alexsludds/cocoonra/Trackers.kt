package com.alexsludds.cocoonra

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.UUID

// ---- Save trackers: a self-contained HTML page (like the Hobbit Save Tracker) plus the save file it should read.
data class Tracker(val id: String, val name: String, val page: String, val save: String, val gameId: Int, val gameTitle: String)

fun loadTrackers(prefs: SharedPreferences): List<Tracker> = try {
    val a = JSONArray(prefs.getString("trackers", "[]"))
    (0 until a.length()).map { a.getJSONObject(it) }.map {
        Tracker(it.getString("id"), it.getString("name"), it.getString("page"), it.getString("save"), it.optInt("game"), it.optString("gameTitle"))
    }
} catch (e: Exception) { emptyList() }

fun saveTrackers(prefs: SharedPreferences, list: List<Tracker>) = prefs.edit().putString("trackers", JSONArray(list.map {
    JSONObject().put("id", it.id).put("name", it.name).put("page", it.page).put("save", it.save).put("game", it.gameId).put("gameTitle", it.gameTitle)
}).toString()).apply()

fun Context.fileName(uri: String): String = (if (uri.isEmpty()) null else try {
    contentResolver.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
} catch (e: Exception) { null }) ?: Uri.parse(uri).lastPathSegment?.substringAfterLast('/') ?: ""

/** Last-modified + size of the save, so we notice when the emulator or Syncthing rewrites it. */
fun Context.stamp(uri: String): String = try {
    contentResolver.query(Uri.parse(uri), arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED, OpenableColumns.SIZE), null, null, null)
        ?.use { if (it.moveToFirst()) "${it.getLong(0)}:${it.getLong(1)}" else "" } ?: ""
} catch (e: Exception) { "?" }

// The page is served from this made-up https origin (so localStorage/IndexedDB work); /__save streams the save file.
const val TRACKER_HOST = "appassets.androidplatform.net"

// Hands the save to the page: through window.onTrackerSave(file) if the page defines it, otherwise by putting it in
// the page's first file box and firing "change", exactly as if you had picked the file yourself.
const val FEED_JS = """(async () => {
  const say = s => { try { CocoonRA.report(s); } catch (e) {} };
  try {
    const r = await fetch('/__save?t=' + Date.now(), { cache: 'no-store' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const f = new File([await r.blob()], __NAME__, { lastModified: Date.now() });
    if (typeof window.onTrackerSave === 'function') { await window.onTrackerSave(f); return say('ok'); }
    const inp = document.querySelector('input[type=file]');
    if (!inp) return say('noinput');
    const dt = new DataTransfer(); dt.items.add(f); inp.files = dt.files;
    inp.dispatchEvent(new Event('change', { bubbles: true }));
    say('ok');
  } catch (e) { say('err:' + e.message); }
})();"""

@Composable
fun TrackerList(trackers: List<Tracker>, onBack: () -> Unit, onOpen: (Tracker) -> Unit, onEdit: (Tracker) -> Unit, onAdd: () -> Unit) {
    val p = LocalP.current
    val ctx = LocalContext.current
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.AutoMirrored.Filled.ArrowBack, onBack); Spacer(Modifier.width(12.dp))
                Text("Save trackers", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Pill("Add", true, onAdd)
            }
        }
        if (trackers.isEmpty()) item {
            Text("A save tracker is a web page that reads a save file and shows your progress, like the Hobbit Save Tracker. " +
                "Add one by picking its .html file and the save it should read. It refreshes by itself whenever the save changes.",
                color = p.sub, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().card().padding(16.dp))
        }
        items(trackers, key = { it.id }) { t ->
            Row(Modifier.fillMaxWidth().card(18.dp).clickable { onOpen(t) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(ctx.fileName(t.save), t.gameTitle.takeIf { t.gameId != 0 && it.isNotEmpty() }).joinToString(" · "),
                        color = p.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Pill("Edit", false) { onEdit(t) }
            }
        }
    }
}

@Composable
fun TrackerEdit(t: Tracker, game: Game?, onSave: (Tracker) -> Unit, onDelete: () -> Unit, onBack: () -> Unit) {
    val p = LocalP.current
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(t.name) }
    var page by remember { mutableStateOf(t.page) }
    var save by remember { mutableStateOf(t.save) }
    var link by remember { mutableStateOf(if (t.id.isEmpty()) game != null else t.gameId != 0) }
    fun keep(u: Uri) = runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    val pickPage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) { keep(u); page = u.toString(); if (name.isBlank()) name = ctx.fileName(page).substringBeforeLast('.') }
    }
    val pickSave = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) { keep(u); save = u.toString() } }
    // Keep an existing link; a new link goes to the game you're playing now.
    val linkId = if (t.gameId != 0) t.gameId else game?.id ?: 0
    val linkTitle = if (t.gameId != 0) t.gameTitle else game?.title ?: ""

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.AutoMirrored.Filled.ArrowBack, onBack); Spacer(Modifier.width(12.dp))
                Text(if (t.id.isEmpty()) "Add tracker" else "Edit tracker", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
        }
        item {
            Column(Modifier.fillMaxWidth().card().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FilePick("Tracker page (.html)", ctx.fileName(page)) { pickPage.launch(arrayOf("*/*")) }
                FilePick("Save file it reads", ctx.fileName(save)) { pickSave.launch(arrayOf("*/*")) }
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (linkId != 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Show on $linkTitle", fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("Adds a button for this tracker under the game while you're playing it.", color = p.sub, fontSize = 12.sp)
                    }
                    Switch(link, { link = it })
                } else Text("Tip: open this screen while you're playing the game to link the tracker to it.", color = p.sub, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("Save", page.isNotEmpty() && save.isNotEmpty()) {
                        if (page.isNotEmpty() && save.isNotEmpty()) onSave(Tracker(t.id.ifEmpty { UUID.randomUUID().toString() },
                            name.ifBlank { "Tracker" }, page, save, if (link) linkId else 0, if (link) linkTitle else ""))
                    }
                    if (t.id.isNotEmpty()) Pill("Delete", false, onDelete)
                }
            }
        }
    }
}

@Composable
fun FilePick(label: String, file: String, onClick: () -> Unit) {
    val p = LocalP.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = p.sub, fontSize = 12.sp)
            Text(file.ifEmpty { "Not chosen" }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Pill(if (file.isEmpty()) "Choose" else "Change", file.isEmpty(), onClick)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TrackerView(t: Tracker, onBack: () -> Unit) {
    val p = LocalP.current
    val ctx = LocalContext.current
    val saveName = remember(t.save) { ctx.fileName(t.save).ifEmpty { "save" } }
    var status by remember { mutableStateOf("Loading…") }
    var web by remember { mutableStateOf<WebView?>(null) }
    var loads by remember { mutableIntStateOf(0) }
    fun feed() { web?.evaluateJavascript(FEED_JS.replace("__NAME__", JSONObject.quote(saveName)), null) }

    // Load the save once the page is up, then re-load it whenever the file changes (checked every 3 s).
    LaunchedEffect(loads) {
        if (loads == 0) return@LaunchedEffect
        var last = withContext(Dispatchers.IO) { ctx.stamp(t.save) }
        feed()
        while (true) {
            delay(3_000)
            val now = withContext(Dispatchers.IO) { ctx.stamp(t.save) }
            if (now != last) { delay(1_500); last = withContext(Dispatchers.IO) { ctx.stamp(t.save) }; feed() } // let the write finish
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(Icons.AutoMirrored.Filled.ArrowBack, onBack); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t.name, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, color = p.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp)); IconTile(Icons.Default.Refresh) { feed() }
        }
        AndroidView(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)), onRelease = { it.destroy() }, factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                val view = this
                addJavascriptInterface(object {
                    @JavascriptInterface fun report(s: String) = view.post {
                        status = when {
                            s == "ok" -> "$saveName · updated ${DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date())}"
                            s == "noinput" -> "This page has no file box to load the save into"
                            else -> "Couldn't load the save: ${s.removePrefix("err:")}"
                        }
                    }
                }, "CocoonRA")
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                        if (r.url.host != TRACKER_HOST) return null
                        val (uri, mime) = when (r.url.path) {
                            "/", "/index.html" -> t.page to "text/html"
                            "/__save" -> t.save to "application/octet-stream"
                            else -> return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                        }
                        return try {
                            WebResourceResponse(mime, "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), c.contentResolver.openInputStream(Uri.parse(uri)))
                        } catch (e: Exception) {
                            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "Couldn't open ${c.fileName(uri)}: ${e.message}".byteInputStream())
                        }
                    }
                    override fun onPageFinished(v: WebView, url: String) { loads++ }
                }
                // The page's own "choose file" button just reloads the tracker's save.
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                        cb.onReceiveValue(null); feed(); return true
                    }
                }
                web = this
                loadUrl("https://$TRACKER_HOST/index.html")
            }
        })
    }
}
