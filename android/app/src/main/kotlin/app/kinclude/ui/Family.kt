package app.kinclude.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.kinclude.AppGraph
import app.kinclude.core.Contact
import app.kinclude.core.Household
import app.kinclude.core.Npub
import app.kinclude.core.PairingOffer
import app.kinclude.core.Tier
import kotlinx.coroutines.launch

@Composable
fun FamilyTab(graph: AppGraph, h: Household) {
    val views = fromGraph(graph) { h.views() } ?: emptyMap()
    val names = { pk: String -> nameOf(h, views.values, pk) }
    // The household's data is not Compose state: read the tick so a pairing or a tier
    // change shows at once, and hand the data down so the sections redraw with it.
    val tick by graph.tick.collectAsStateWithLifecycle()
    val data = remember(tick) { h.data }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (data.child) ChildFamily(graph, h, data, names) else GuardianFamily(graph, h, data, names)
        if (!data.child) People(graph, h, data.contacts)
        ThisPhone(graph, h)
    }
}

@Composable
private fun Section(title: String) {
    Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun GuardianFamily(graph: AppGraph, h: Household, data: app.kinclude.core.HouseholdData, names: (String) -> String) {
    // A code already shown stays open: locking the screen or leaving the tab must not drop it.
    var pairing by remember { mutableStateOf(graph.pairingOffer != null) }
    Section("Children")
    if (data.children.isEmpty()) Text("Pair with your child's phone, together, in person. Nobody can reach a child's phone any other way.",
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    data.children.forEach { c ->
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(c.name ?: names(c.pk), 40.dp)
                Text(c.name ?: names(c.pk), Modifier.weight(1f).padding(start = 12.dp), fontWeight = FontWeight.SemiBold)
                h.tierOf(c.pk)?.let { AssistChip({}, { Text(it.title) }) }
            }
            h.tierOf(c.pk)?.let { TierMove(graph, h, c.pk, it, forChild = false) }
        }
    }
    Button({ pairing = true }, Modifier.fillMaxWidth()) { Text("Pair with a child's phone") }
    if (data.children.isNotEmpty()) Text("Already paired with another parent? Pair again; the child keeps the oversight you agreed.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (pairing) PairDialog(graph, h) { pairing = false }
}

@Composable
private fun ChildFamily(graph: AppGraph, h: Household, data: app.kinclude.core.HouseholdData, names: (String) -> String) {
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Section("Family")
    if (data.guardians.isEmpty()) Text("Not paired with anyone yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    data.guardians.forEach { g ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(g.name ?: names(g.pk), 40.dp)
            Column(Modifier.padding(start = 12.dp)) {
                Text(g.name ?: names(g.pk), fontWeight = FontWeight.SemiBold)
                Text("guardian", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    h.tierOf(h.me)?.let { tier ->
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Your oversight", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                AssistChip({}, { Text(tier.title) })
            }
            Text(tier.helpForChild, style = MaterialTheme.typography.bodySmall)
            TierMove(graph, h, h.me, tier, forChild = true)
        }
    }
    Panel {
        Text("Pair with a parent or carer", fontWeight = FontWeight.SemiBold)
        Text("On their phone, they choose Pair with a child's phone. Point this phone's camera at the code, or paste it.", style = MaterialTheme.typography.bodySmall)
        var scanning by remember { mutableStateOf(false) }
        if (scanning) QrScanner({ it.startsWith("kinclude-pair:") }, { scanned -> scanning = false; code = scanned })
        else OutlinedButton({ scanning = true }) { Text("Scan the code") }
        OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("kinclude-pair:…") }, minLines = 2)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button({
            busy = true; error = null
            scope.launch {
                runCatching { h.acceptPairing(code) }.onSuccess { code = "" }.onFailure { error = it.message ?: "That did not work." }
                busy = false; graph.changed()
            }
        }, enabled = code.isNotBlank() && !busy) { Text(if (busy) "Pairing…" else "Pair") }
    }
}

@Composable
private fun TierMove(graph: AppGraph, h: Household, child: String, current: Tier, forChild: Boolean) {
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val waiting = h.tiers.pending(child).any { it.signer == h.me }
    if (waiting) { Text("Waiting for the other side to agree.", style = MaterialTheme.typography.bodySmall); return }
    Column {
        OutlinedButton({ open = true }) { Text("Ask to move") }
        DropdownMenu(open, { open = false }) {
            Tier.entries.filter { it != current }.forEach { t ->
                DropdownMenuItem(
                    text = { Column { Text(t.title, fontWeight = FontWeight.SemiBold); Text(if (forChild) t.helpForChild else t.help, style = MaterialTheme.typography.bodySmall) } },
                    onClick = { open = false; scope.launch { h.proposeTier(child, t); graph.changed() } },
                )
            }
        }
    }
}

@Composable
private fun PairDialog(graph: AppGraph, h: Household, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var tier by remember { mutableStateOf(Tier.FIRST_MESSAGES) }
    // The offer lives in the graph, not here: it outlasts this dialog being rebuilt, and ends
    // only when the child's phone answers or the parent cancels.
    var offer by remember { mutableStateOf(graph.pairingOffer) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cancel = { graph.pairingOffer?.cancel?.invoke(); graph.pairingOffer = null; close() }
    LaunchedEffect(offer) {
        val o = offer ?: return@LaunchedEffect
        runCatching { o.paired.await() }.onSuccess { if (graph.pairingOffer === o) graph.pairingOffer = null; graph.changed(); close() }
    }
    AlertDialog(
        // Tapping outside must not throw away a code the child may be typing in.
        onDismissRequest = { if (offer == null) close() },
        title = { Text(if (offer == null) "Pair with a child's phone" else "On the child's phone") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val o = offer
                if (o == null) {
                    OutlinedTextField(name, { name = it.take(40) }, label = { Text("Child's name") }, singleLine = true)
                    Text("Where you start together", style = MaterialTheme.typography.labelLarge)
                    Tier.entries.forEach { t ->
                        Row(Modifier.fillMaxWidth().selectable(tier == t, onClick = { tier = t }, role = Role.RadioButton), verticalAlignment = Alignment.Top) {
                            RadioButton(tier == t, null)
                            Column(Modifier.padding(start = 8.dp)) { Text(t.title, fontWeight = FontWeight.SemiBold); Text(t.help, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                } else {
                    Text("Choose Family, then Pair, and paste this code. Do it together, in person.")
                    val bitmap = remember(o.code) { qr(o.code) }
                    Box(Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color.White, RoundedCornerShape(12.dp)).padding(12.dp), contentAlignment = Alignment.Center) {
                        Image(bitmap.asImageBitmap(), "Pairing code", Modifier.size(220.dp))
                    }
                    Text(o.code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ clipboard.setText(AnnotatedString(o.code)) }) { Text("Copy") }
                        OutlinedButton({
                            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, o.code), "Share pairing code"))
                        }) { Text("Share") }
                    }
                    Text("Waiting for the child's phone…", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            if (offer == null) TextButton({
                graph.pairingOffer?.cancel?.invoke()
                offer = h.offerPairing(tier, name.trim().ifEmpty { null }).also { graph.pairingOffer = it }
            }) { Text("Show code") }
        },
        dismissButton = { TextButton(cancel) { Text("Cancel") } },
    )
}

@Composable
private fun People(graph: AppGraph, h: Household, contacts: List<Contact>) {
    var key by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var kin by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    Section("People you know")
    Text("Only people here can invite you, and only they can be invited by you. With My Signet this list will be the kin and kith you have met.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    // From the tick's copy of the household, not h.data: a list read here would not redraw on Add,
    // since only the form below reads the state that Add changes.
    contacts.forEach { c ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(c.name ?: c.pk.take(2), 36.dp)
            Text(c.name ?: Npub.encode(c.pk).take(16) + "…", Modifier.weight(1f).padding(start = 12.dp))
            AssistChip({}, { Text(if (c.kin) "Kin" else "Kith") })
            TextButton({ h.setContacts(h.data.contacts.filter { it.pk != c.pk }); graph.changed() }) { Text("Remove") }
        }
    }
    Panel {
        OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("Their key (npub1…)") }, singleLine = true)
        OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(kin, { kin = true }, { Text("Kin") })
            FilterChip(!kin, { kin = false }, { Text("Kith") })
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button({
            val pk = Npub.decode(key)
            if (pk == null) error = "That is not a person's key." else {
                h.setContacts(h.data.contacts.filter { it.pk != pk } + Contact(pk, name.trim().ifEmpty { null }, kin))
                key = ""; name = ""; error = null; graph.changed()
            }
        }, enabled = key.isNotBlank()) { Text("Add") }
    }
}

/** Server addresses and logins are typed exactly: a keyboard that "corrects" udp to UDP breaks them. */
private val Addresses = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)

@Composable
private fun ThisPhone(graph: AppGraph, h: Household) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var relays by remember { mutableStateOf(graph.relays.joinToString("\n")) }
    var ice by remember { mutableStateOf(graph.iceServers.joinToString("\n")) }
    var iceRefused by remember { mutableStateOf<String?>(null) }
    var forget by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<String?>(null) }
    val forgetScope = rememberCoroutineScope()
    var backup by remember { mutableStateOf(false) }
    val npub = Npub.encode(h.me)
    Section("This phone")
    Panel {
        Text("${h.data.name}${if (h.data.child) " · child's phone" else ""}", fontWeight = FontWeight.SemiBold)
        Text(npub, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ clipboard.setText(AnnotatedString(npub)) }) { Text("Copy my key") }
            OutlinedButton({
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, npub), "Share my key"))
            }) { Text("Share") }
        }
    }
    Panel {
        Text("Backup", fontWeight = FontWeight.SemiBold)
        Text(if (graph.needsBackup()) "Not backed up since your newest room. If this phone is lost or reset, what is not in a backup is gone."
            else "Backed up. Make a new backup after you join or make a room.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ backup = true }) { Text("Back up this phone") }
    }
    if (backup) BackupDialog(graph) { backup = false }
    Panel {
        Text("Relays", fontWeight = FontWeight.SemiBold)
        OutlinedTextField(relays, { relays = it }, Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodySmall, keyboardOptions = Addresses)
        Text("Call servers", fontWeight = FontWeight.SemiBold)
        Text("Calls connect reliably only through a call server: your own, or one family or friends share. Kinclude has none of its own.",
            style = MaterialTheme.typography.bodySmall)
        CallServerPairing(graph)
        Text(if (graph.choosesCallServers) "Or type in a TURN server: each on its own line, with its username and password after the address. Without any call server you can still join calls others start."
            else "On a child's phone only stun: lines can be typed here. A call server sees this phone's internet address, so only one a parent or carer runs is used, shared in a room.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(ice, { ice = it }, Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodySmall, keyboardOptions = Addresses)
        var relayOnly by remember { mutableStateOf(graph.relayOnly) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Always relay calls")
                Text("Calls go through your TURN server, so the person you call never sees this phone's internet address. Calls fail without a working TURN server.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(relayOnly, { relayOnly = it; graph.relayOnly = it })
        }
        iceRefused?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton({
            graph.relays = relays.split(Regex("\\s+")).filter { it.startsWith("ws") }
            iceRefused = graph.saveIceServers(ice.split('\n'))
            ice = graph.iceServers.joinToString("\n")
        }) { Text("Save (applies next time Kinclude starts)") }
    }
    OutlinedButton({ forget = true }, Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Forget this phone") }
    if (forget) AlertDialog(
        onDismissRequest = { if (forgetting != "asking") { forget = false; forgetting = null } },
        title = { Text("Forget this phone?") },
        text = { Text(when (forgetting) {
            "asking" -> "Telling your call server this phone is going…"
            "unreached" -> "Your call server could not be reached, so it may still list this phone until you remove it there. Your rooms and key are deleted from this phone. Only a backup can bring them back."
            else -> "Your rooms and key are deleted from this phone. Only a backup can bring them back."
        }) },
        confirmButton = { TextButton({
            if (forgetting == "unreached") { forget = false; forgetting = null; graph.forget() }
            else { forgetting = "asking"; forgetScope.launch {
                if (graph.tellCallServerForgotten()) { forget = false; forgetting = null; graph.forget() } else forgetting = "unreached"
            } }
        }, enabled = forgetting != "asking") { Text(if (forgetting == "unreached") "Forget anyway" else "Forget") } },
        dismissButton = { TextButton({ forget = false; forgetting = null }, enabled = forgetting != "asking") { Text("Cancel") } },
    )
}


/** Pairing with a family's own call server (Spry on a node), from a link its owner made. */
@Composable
private fun CallServerPairing(graph: AppGraph) {
    val scope = rememberCoroutineScope()
    val pair = graph.spryPairing
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    if (pair != null) {
        val host = java.net.URI(pair.endpoint).host
        if (graph.spryDropped) Text("$host no longer knows this phone, so calls do not go through it. Unpair, then pair again with a new link from the node.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        else Text("Paired with $host. Calls in rooms you made go through it, for everyone in them. In other rooms it carries your own calls, and you can share it from the room's people list.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton({
            busy = true; problem = null
            scope.launch {
                try { graph.unpairCallServer() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { problem = "$host did not confirm, so this phone is still paired and its access still stands. Try again when the node can be reached." }
                busy = false
            }
        }, enabled = !busy) { Text("Unpair") }
    } else if (!graph.choosesCallServers) {
        // A child's phone does not pair with a call server; it can only unpair one it already has.
    } else {
        OutlinedTextField(link, { link = it; problem = null }, Modifier.fillMaxWidth(), label = { Text("Pairing link from your node") },
            textStyle = MaterialTheme.typography.bodySmall, keyboardOptions = Addresses, singleLine = true)
        OutlinedButton({
            busy = true
            scope.launch {
                problem = try { graph.pairCallServer(link); link = ""; null }
                    catch (e: IllegalArgumentException) { e.message }
                    catch (e: app.kinclude.core.SpryException) { if (e.status == 401 || e.status == 403) "That link has been used or has expired, or the node has all 16 of its pairings. Make a new link on your node." else e.message }
                busy = false
            }
        }, enabled = !busy && link.isNotBlank()) { Text("Pair") }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}
