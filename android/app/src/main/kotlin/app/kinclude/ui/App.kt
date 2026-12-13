package app.kinclude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kinclude.AppGraph
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.aspectRatio

/** Where the app is. A phone app with a handful of screens needs no more. */
sealed interface Screen {
    data class Home(val tab: Tab = Tab.CHATS) : Screen
    data class Chat(val roomId: String) : Screen
    data class Call(val roomId: String) : Screen
    data class KithMoot(val roomId: String) : Screen
}

enum class Tab { CHATS, CALLS, FAMILY }

@Composable
fun KincludeApp(graph: AppGraph) {
    val household by graph.household.collectAsStateWithLifecycle()
    val starting by graph.starting.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            starting -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            household == null -> Setup(graph)
            else -> Navigator(graph)
        }
    }
}

@Composable
private fun Navigator(graph: AppGraph) {
    var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home())) }
    val go: (Screen) -> Unit = { stack = stack + it }
    val back: () -> Unit = { if (stack.size > 1) stack = stack.dropLast(1) }
    val home: (Tab) -> Unit = { tab -> stack = listOf(Screen.Home(tab)) }
    BackHandler(enabled = stack.size > 1) { back() }
    // A tapped notification: straight to the chat, or to its call.
    val opening by graph.opening.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(opening) {
        val (roomId, call) = opening ?: return@LaunchedEffect
        stack = listOf(Screen.Home(), Screen.Chat(roomId)) + if (call) listOf(Screen.Call(roomId)) else emptyList()
        graph.opened()
    }
    when (val s = stack.last()) {
        is Screen.Home -> HomeScreen(graph, s.tab, onTab = home, open = go)
        is Screen.Chat -> ChatScreen(graph, s.roomId, back = back, call = { go(Screen.Call(s.roomId)) })
        is Screen.Call -> CallScreen(graph, s.roomId, back = back)
        is Screen.KithMoot -> KithMootChatScreen(graph, s.roomId, back = back, call = { go(Screen.Call(s.roomId)) })
    }
}

/** First run: whose phone this is, and a name. */
@Composable
private fun Setup(graph: AppGraph) {
    var child by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Kinclude", fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 34.sp)
        Text("Family messaging with no way in from outside. Everyone in it is someone you both chose.", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(8.dp))
        Text("Whose phone is this?", style = MaterialTheme.typography.titleMedium)
        Choice(!child, "Mine: I'm a parent, carer or relative", "You can invite people you know and pair with a child's phone.") { child = false }
        Choice(child, "A child's phone", "Pairs with a parent or carer, in person. Nobody can find it from outside.") { child = true }
        OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Name shown to your family") }, singleLine = true)
        val context = androidx.compose.ui.platform.LocalContext.current
        val signers = remember { app.kinclude.data.installedSigners(context) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        var error by remember { mutableStateOf<String?>(null) }
        if (signers.isNotEmpty()) {
            for (s in signers) Button(
                {
                    error = null
                    scope.launch { runCatching { graph.setUpWithSigner(child, name, s.packageName) }.onFailure { error = it.message } }
                },
                Modifier.fillMaxWidth().height(52.dp), enabled = name.isNotBlank(),
            ) { Text("Sign in with ${s.label}") }
            Text(if (child) "The child's key stays with ${signers.first().label}. Kinclude asks only for signatures, and ${signers.first().label} may put some to a parent."
                else "Your key stays in ${signers.first().label}. Kinclude asks it each time it needs to sign or open something.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        OtherDeviceSigner(graph, name, child)
        Text("Or, just trying it out:", style = MaterialTheme.typography.labelLarge)
        Text(
            if (child) "A key kept on this phone for the child, sealed by Android's keystore. A family should use My Signet, so the child's key is never on the phone."
            else "A key kept on this phone, sealed by Android's keystore. A family should use My Signet, so the key is never on the phone.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val setupError by graph.setupError.collectAsStateWithLifecycle()
        setupError?.let { Text("That did not work: $it", color = MaterialTheme.colorScheme.error) }
        androidx.compose.material3.OutlinedButton({ graph.setUp(child, name) }, Modifier.fillMaxWidth().height(52.dp), enabled = name.isNotBlank()) {
            Text("Keep a key on this phone")
        }
        Spacer(Modifier.height(8.dp))
        Text("Had Kinclude on another phone?", style = MaterialTheme.typography.titleMedium)
        RestoreButton(graph)
    }
}

/**
 * Sign in with a signer on another device (NIP-46): paste or scan its bunker link, or show a
 * code for it to scan. My Signet on another phone, a Heartwood, or any bunker. Showing a code
 * can be stepped back from, to paste or scan instead.
 */
@Composable
private fun OtherDeviceSigner(graph: AppGraph, name: String, child: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf<app.kinclude.core.NostrConnect?>(null) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    fun connect() {
        error = null; busy = true
        scope.launch { runCatching { graph.setUpWithBunker(child, name, link) }.onFailure { error = it.message }; busy = false }
    }
    if (!open) {
        androidx.compose.material3.OutlinedButton({ open = true }, Modifier.fillMaxWidth().height(52.dp)) { Text("Use a signer on another device") }
        return
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("A signer on another device", fontWeight = FontWeight.SemiBold)
            Text("My Signet on another phone, a Heartwood, or another bunker. Your key stays there; it is asked when Kinclude joins a room, invites someone or signs in to your family's relay, so keep it where it can reach the internet.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val c = code
            if (c == null) {
                OutlinedTextField(link, { link = it.trim(); error = null }, Modifier.fillMaxWidth(), label = { Text("Its link (bunker://…)") }, singleLine = true, enabled = !busy)
                if (scanning) {
                    QrScanner({ true }, { scanned ->
                        scanning = false
                        link = scanned.trim()
                        if (link.startsWith("bunker://") && name.isNotBlank()) connect()
                        else if (!link.startsWith("bunker://")) error = "That code is not a signer link. Its link starts with bunker://."
                    })
                    androidx.compose.material3.OutlinedButton({ scanning = false }, Modifier.fillMaxWidth()) { Text("Stop scanning") }
                } else {
                    androidx.compose.material3.OutlinedButton({ error = null; scanning = true }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Scan its code") }
                }
                Button({ connect() }, Modifier.fillMaxWidth(), enabled = !busy && name.isNotBlank() && link.isNotBlank()) { Text(if (busy) "Waiting for your signer…" else "Connect") }
                androidx.compose.material3.TextButton({
                    error = null; scanning = false
                    val made = graph.nostrConnectCode()
                    code = made; busy = true
                    waiting = scope.launch {
                        try {
                            runCatching { graph.setUpWithNostrConnect(child, name, made) }.onFailure { if (it !is kotlinx.coroutines.CancellationException) error = it.message }
                        } finally { busy = false; code = null; waiting = null }
                    }
                }, enabled = !busy && name.isNotBlank()) { Text("Or show a code for it to scan") }
            } else {
                val uri = remember(c) { c.uri(perms = if (child) app.kinclude.core.NIP46_CHILD_PERMISSIONS else app.kinclude.core.NIP46_PERMISSIONS) }
                val bitmap = remember(uri) { qr(uri).asImageBitmap() }
                androidx.compose.foundation.Image(bitmap, "Code for your signer", Modifier.fillMaxWidth().aspectRatio(1f))
                Text("Scan this with your signer, or copy it there. Waiting for it to answer…", style = MaterialTheme.typography.bodySmall)
                androidx.compose.material3.OutlinedButton({ clipboard.setText(androidx.compose.ui.text.AnnotatedString(uri)) }, Modifier.fillMaxWidth()) { Text("Copy code") }
                androidx.compose.material3.TextButton({ waiting?.cancel() }, Modifier.fillMaxWidth()) { Text("Back: paste or scan its link instead") }
            }
            error?.let { Text("That did not work: $it", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun Choice(selected: Boolean, title: String, detail: String, onClick: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().selectable(selected, onClick = onClick, role = Role.RadioButton),
        shape = MaterialTheme.shapes.large,
        color = if (selected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
        tonalElevation = if (selected) 2.dp else 0.dp,
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            RadioButton(selected, onClick = null)
            Column(Modifier.padding(start = 12.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
