package ai.datix.xload

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

const val WEBSITE = "https://datixai.com"
const val SOURCE = "https://github.com/datixai/xload-android"
private val URL_RE = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

class MainActivity : ComponentActivity() {
    private val pendingUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Manager.init(this)
        if (Build.VERSION.SDK_INT >= 33) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handle(intent)
        if (Manager.hasWork()) Manager.ensureService()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = Color(0xFF78B4FF))
                                        else lightColorScheme(primary = Color(0xFF1E407C))) {
                XloadScreen(pendingUrl)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        val text = when (i?.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> i.dataString
            else -> null
        } ?: return
        URL_RE.find(text)?.let { pendingUrl.value = it.value }
    }
}

fun openWeb(ctx: android.content.Context, url: String) {
    try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XloadScreen(pendingUrl: androidx.compose.runtime.MutableState<String?>) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var addUrl by remember { mutableStateOf("") }
    var details by remember { mutableStateOf<DownloadItem?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<DownloadItem?>(null) }

    LaunchedEffect(Unit) {
        while (true) { delay(500); tick++ }          // live refresh, twice a second
    }
    LaunchedEffect(pendingUrl.value) {
        pendingUrl.value?.let { addUrl = it; showAdd = true; pendingUrl.value = null }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Xload", fontWeight = FontWeight.Bold)
                        val act = remember(tick) { Manager.active() }
                        Text(if (act.isEmpty()) "Free download manager"
                             else "${act.size} active, ${humanSize(Manager.totalSpeed().toLong())}/s",
                             fontSize = 12.sp)
                    }
                },
                actions = {
                    TextButton(onClick = { Manager.resumeAll() }) { Text("Resume all") }
                    TextButton(onClick = { Manager.pauseAll() }) { Text("Pause all") }
                    TextButton(onClick = { showSettings = true }) { Text("Settings") }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = {
                val clip = (ctx.getSystemService(ClipboardManager::class.java))?.primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
                addUrl = URL_RE.find(text)?.value ?: ""
                showAdd = true
            }) { Icon(Icons.Filled.Add, contentDescription = "Add download") }
        }
    ) { pad ->
        val list = remember(tick) { synchronized(Manager.items) { Manager.items.toList() } }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (list.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No downloads yet", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text("Tap + to add a link, or use Share > Xload from your browser.")
                    }
                }
            }
            items(list, key = { it.id }) { d ->
                DownloadCard(d, tick,
                    onToggle = { if (d.running) Manager.pause(d) else Manager.start(d) },
                    onDetails = { details = d },
                    onDelete = { confirmDelete = d },
                    onOpen = {
                        d.uri?.let {
                            try {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(it), d.mime)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            } catch (_: Exception) {}
                        }
                    })
            }
            item { CreditLink() }
        }
    }

    if (showAdd) AddDialog(addUrl, onDismiss = { showAdd = false }) { url, name, conns, now ->
        Manager.add(url, name, now, conns)
        showAdd = false
    }
    details?.let { DetailsDialog(it, tick) { details = null } }
    if (showSettings) SettingsDialog { showSettings = false }
    confirmDelete?.let { d ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Remove download") },
            text = { Text(if (d.status == COMPLETE) "Remove ${d.fileName} from the list?"
                          else "Remove ${d.fileName}? The unfinished file is deleted.") },
            confirmButton = {
                TextButton(onClick = { Manager.remove(d, false); confirmDelete = null }) { Text("Remove") }
            },
            dismissButton = {
                if (d.status == COMPLETE) {
                    TextButton(onClick = { Manager.remove(d, true); confirmDelete = null }) { Text("Remove and delete file") }
                } else {
                    TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
                }
            }
        )
    }
}

@Composable
fun CreditLink() {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Developed by Datix AI", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable { openWeb(ctx, WEBSITE) }.padding(8.dp))
        Text("Free and open source. No ads, no pop-ups, no tracking.", fontSize = 12.sp)
    }
}

@Composable
fun DownloadCard(d: DownloadItem, tick: Int, onToggle: () -> Unit, onDetails: () -> Unit,
                 onDelete: () -> Unit, onOpen: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(d.fileName, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val sizeText = when {
                d.status == COMPLETE -> humanSize(d.size)
                d.size > 0 -> "${humanSize(d.downloaded)} / ${humanSize(d.size)}"
                else -> humanSize(d.downloaded)
            }
            Text("$sizeText   ${String.format("%.1f", d.progress)}%", fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = { (d.progress / 100).toFloat() }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            val conns = d.segments.count { it.active }
            val line = if (d.running) "${humanSize(d.speed.toLong())}/s   ${humanTime(d.eta)} left   $conns connections"
                       else d.status + if (d.error.isNotEmpty()) ": ${d.error}" else ""
            Text(line, fontSize = 13.sp,
                color = if (d.status == ERROR) Color(0xFFC53030) else MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (d.status == COMPLETE) {
                    TextButton(onClick = onOpen) { Text("Open") }
                } else {
                    TextButton(onClick = onToggle) { Text(if (d.running) "Pause" else "Resume") }
                }
                TextButton(onClick = onDetails) { Text("Details") }
                TextButton(onClick = onDelete) { Text("Remove") }
            }
        }
    }
}

@Composable
fun AddDialog(initialUrl: String, onDismiss: () -> Unit, onAdd: (String, String?, Int, Boolean) -> Unit) {
    var url by remember { mutableStateOf(initialUrl) }
    var name by remember { mutableStateOf("") }
    var conns by remember { mutableIntStateOf(Manager.connections) }
    val valid = URL_RE.matches(url.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add download") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(url, { url = it }, label = { Text("Link (http or https)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it }, label = { Text("File name (optional)") },
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("Connections: $conns")
                Slider(value = conns.toFloat(), onValueChange = { conns = it.toInt() }, valueRange = 1f..16f, steps = 14)
                Text("Saved to Downloads/Xload", fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onAdd(url.trim(), name.ifBlank { null }, conns, true) }) { Text("Start") }
        },
        dismissButton = {
            Row {
                TextButton(enabled = valid, onClick = { onAdd(url.trim(), name.ifBlank { null }, conns, false) }) { Text("Later") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

@Composable
fun DetailsDialog(d: DownloadItem, tick: Int, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(d.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Stat("Status", d.status + if (d.error.isNotEmpty()) ": ${d.error}" else "")
                Stat("File size", humanSize(d.size))
                Stat("Downloaded", "${humanSize(if (d.status == COMPLETE) d.size else d.downloaded)} (${String.format("%.1f", d.progress)}%)")
                Stat("Speed", if (d.running) "${humanSize(d.speed.toLong())}/s" else "")
                Stat("Time left", if (d.running) humanTime(d.eta) else "")
                Stat("Resume support", if (d.resumable) "Yes" else if (d.size >= 0) "No" else "Checking")
                Stat("Link", d.url)
                Spacer(Modifier.height(10.dp))
                Text("Connections", fontWeight = FontWeight.Bold)
                val segs = synchronized(d.lock) { d.segments.sortedBy { it.start }.map {
                    Triple(it.connNo, "${humanSize(it.pos - it.start)} of ${if (it.end >= 0) humanSize(it.end - it.start + 1) else "?"}",
                        if (it.done) "Complete" else if (it.active) it.state else it.state)
                } }
                segs.take(40).forEach { (n, got, state) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(if (n > 0) "#$n" else "-", Modifier.width(36.dp), fontSize = 13.sp)
                        Text(got, Modifier.weight(1f), fontSize = 13.sp)
                        Text(state, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            if (d.status != COMPLETE) TextButton(onClick = { Manager.restart(d); onDismiss() }) { Text("Restart from zero") }
        }
    )
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, Modifier.width(120.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun SettingsDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var conns by remember { mutableIntStateOf(Manager.connections) }
    var maxActive by remember { mutableIntStateOf(Manager.maxActive) }
    var limit by remember { mutableStateOf(Manager.speedLimitKb.toString()) }
    var wifi by remember { mutableStateOf(Manager.wifiOnly) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Connections per download: $conns")
                Slider(conns.toFloat(), { conns = it.toInt() }, valueRange = 1f..16f, steps = 14)
                Text("Downloads at the same time: $maxActive")
                Slider(maxActive.toFloat(), { maxActive = it.toInt() }, valueRange = 1f..6f, steps = 4)
                OutlinedTextField(limit, { limit = it.filter { c -> c.isDigit() } },
                    label = { Text("Speed limit KB/s (0 = none)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(wifi, { wifi = it })
                    Text("Download only on Wi-Fi")
                }
                Spacer(Modifier.height(12.dp))
                Text("Xload ${BuildConfigCompat.versionName(ctx)}", fontWeight = FontWeight.Bold)
                Text("Developed by Datix AI", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { openWeb(ctx, WEBSITE) }.padding(vertical = 6.dp))
                Text("Source code on GitHub", color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { openWeb(ctx, SOURCE) }.padding(vertical = 6.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                Manager.connections = conns
                Manager.maxActive = maxActive
                Manager.speedLimitKb = limit.toIntOrNull() ?: 0
                Manager.wifiOnly = wifi
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

object BuildConfigCompat {
    fun versionName(ctx: android.content.Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }
}
