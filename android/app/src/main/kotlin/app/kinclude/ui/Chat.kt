package app.kinclude.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kinclude.AppGraph
import app.kinclude.Place
import app.kinclude.placeIn
import app.kinclude.core.Household
import app.kinclude.core.KincludeRoom
import app.kinclude.core.MemberRole
import app.kinclude.core.Role
import app.kinclude.core.RoomView
import app.kinclude.core.Tier
import app.kinclude.core.mayRemove
import kotlinx.coroutines.launch

private sealed interface Line {
    val at: Long
    data class Message(val id: String, val from: String, val name: String?, val text: String, override val at: Long, val emergency: Boolean, val bot: String? = null) : Line
    data class Note(val text: String, override val at: Long, val alert: Boolean = false) : Line
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(graph: AppGraph, roomId: String, back: () -> Unit, call: () -> Unit) {
    val household by graph.household.collectAsStateWithLifecycle()
    val h = household ?: return
    val room = h.rooms[roomId] ?: run { back(); return }
    val data = fromGraph(graph, roomId) { room.view() to h.views().values.toList() } ?: return
    val (v, all) = data
    val names = { pk: String -> if (pk == h.me) "You" else nameOf(h, all, pk) }
    val scope = rememberCoroutineScope()
    var people by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }

    // A guardian who chose to read keeps reading while the room is open:
    // each new message is receipted before it is shown, never after.
    LaunchedEffect(reading, v.unrevealed) { if (reading && v.unrevealed > 0) runCatching { room.reveal() } }
    LaunchedEffect(v.messages.lastOrNull()?.id) { v.messages.lastOrNull()?.let { graph.markRead(roomId, it.sentAt) } }
    // No notifications for the room on screen, and only while the app is in front: a chat left open behind the home screen still notifies.
    androidx.lifecycle.compose.LifecycleResumeEffect(roomId) {
        graph.notifier.visibleRoom = roomId
        onPauseOrDispose { if (graph.notifier.visibleRoom == roomId) graph.notifier.visibleRoom = null }
    }

    val left by graph.roomsLeft.collectAsStateWithLifecycle()
    // Leaving waits on the room's creator to remove you; until its signed state says so, a leave
    // sent from this phone closes the room here.
    val closedHere by graph.roomsClosedHere.collectAsStateWithLifecycle()
    val place = placeIn(v.removed, v.role == MemberRole.GUARDIAN, roomId in closedHere)
    val here = place == Place.IN
    val startCall = rememberCall(graph, room, onStarted = call)
    // While the room is on screen, with Kinclude in front, this phone is here, as a KithMoot phone sees it.
    androidx.lifecycle.compose.LifecycleResumeEffect(roomId) {
        val release = graph.callFor(room)?.open()
        onPauseOrDispose { release?.invoke() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    Row(Modifier.clickable { people = true }, verticalAlignment = Alignment.CenterVertically) {
                        Avatar(v.name, 36.dp)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(v.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(list(v.state?.members?.filter { here || it.pk != h.me }?.map { names(it.pk) } ?: emptyList()), style = MaterialTheme.typography.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    if (v.reading && here) {
                        // Calls start only from a phone with its own call (TURN) server: without one too many
                        // never connect. Anyone can still join a call someone else started.
                        if (roomId !in left && graph.canStartCall(room)) {
                            IconButton({ startCall(true) }) { Icon(Icons.Filled.Videocam, "Video call") }
                            IconButton({ startCall(false) }) { Icon(Icons.Filled.Call, "Voice call") }
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (v.reading && here) Composer(text, { text = it }) {
                val t = text.trim()
                if (t.isNotEmpty()) scope.launch { runCatching { room.send(t) }; text = ""; graph.changed() }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OversightLines(h, v, names) { people = true }
            // A call is on and this phone is not in it: say so where it can be joined. The roster shows
            // calls from either app; the room's history covers a phone that has not heard the roster yet.
            if (v.reading && roomId !in left) LiveCallCard(graph, room, names, startCall) {
                v.call?.takeIf { c -> c.on.none { it.participant == h.me } }?.let { c -> c.on.map { it.participant }.distinct() to c.on.any { it.video } }
            }
            v.stateProblem?.let { Notice("This room changed in a way this phone could not check: $it. It is showing the last state it could check.") }
            if (v.gatedFor.isNotEmpty() && v.unrevealed > 0 && !reading) {
                val child = v.gatedFor.first()
                ActionCard(
                    "${names(child)} is at ${v.tierOf[child]?.title ?: Tier.GROWING_UP.title}. If you read this conversation, ${names(child)} will see that you did. ${v.unrevealed} message${if (v.unrevealed == 1) "" else "s"} not yet read.",
                    "Read, and show that I did",
                ) { reading = true }
            }
            if (v.openable.isNotEmpty()) EmergencyCard(v.openable.first(), names) { reason ->
                scope.launch { runCatching { room.openInEmergency(v.openable.first(), reason) }; graph.changed() }
            }
            if (!v.reading && here && v.openable.isEmpty()) Text(
                if (v.role == MemberRole.GUARDIAN) "You are listed here as a guardian, and cannot read this room at the moment."
                else "Waiting to be let in. Everyone the room needed has to agree first.",
                Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (place) {
                Place.REMOVED -> Notice("You are no longer in this room.")
                Place.LEFT_HERE -> Notice("You have left this room. The others will see you go once the person who made it is next online.")
                Place.IN -> {}
            }
            if (here) for (p in v.proposals) if (room.approvalsToSign(p.invitee).isNotEmpty()) ActionCard(
                "${names(p.by)} would like to invite ${p.name ?: names(p.invitee)}.", "Approve",
            ) { scope.launch { room.approve(p.invitee); graph.changed() } }
            Timeline(timeline(v, h, names), h.me, names, Modifier.weight(1f))
        }
    }
    if (people) PeopleSheet(graph, h, room, v, here, names) { people = false }
}

private fun timeline(v: RoomView, h: Household, names: (String) -> String): List<Line> {
    val out = ArrayList<Line>()
    v.messages.forEach { out += Line.Message(it.id, it.from, it.name, it.text, it.sentAt, it.viaEmergency, botOf(it.ownedBy, names)) }
    // The latest receipt from each guardian, as WhatsApp shows "seen".
    v.receipts.groupBy { it.guardian to it.child }.values.map { r -> r.maxBy { it.at } }
        .forEach { out += Line.Note("${names(it.guardian)} read this conversation · ${clockOf(it.at)}", it.at) }
    // Calls are history too; a guardian who has not read in the open sees them with the rest.
    if (v.unrevealed == 0) v.callLog.forEach {
        out += Line.Note("${names(it.participant)} ${if (it.join) "joined the ${if (it.video) "video" else "voice"} call" else "left the call"} · ${clockOf(it.at)}", it.at)
    }
    v.emergencies.forEach {
        out += Line.Note("${names(it.signer)} opened ${if (it.notice.child == h.me) "your" else names(it.notice.child) + "'s"} messages in an emergency · ${clockOf(it.at)}" +
            (it.notice.reason?.let { r -> "\n\"$r\"" } ?: ""), it.at, alert = true)
    }
    return out.sortedBy { it.at }
}

@Composable
private fun Timeline(lines: List<Line>, me: String, names: (String) -> String, modifier: Modifier) {
    val state = rememberLazyListState()
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) state.animateScrollToItem(lines.size - 1) }
    LazyColumn(modifier.fillMaxWidth(), state = state, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(lines, key = { l -> when (l) { is Line.Message -> l.id; is Line.Note -> l.text + l.at } }) { l ->
            when (l) {
                is Line.Message -> Bubble(l, mine = l.from == me, name = l.name ?: names(l.from))
                is Line.Note -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Surface(shape = RoundedCornerShape(8.dp),
                        color = if (l.alert) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant) {
                        Text(l.text, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center,
                            color = if (l.alert) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun Bubble(m: Line.Message, mine: Boolean, name: String) {
    val dark = MaterialTheme.colorScheme.background == Brand.Room
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = if (mine) 16.dp else 4.dp, bottomEnd = if (mine) 4.dp else 16.dp),
            color = if (mine) (if (dark) Brand.MineDark else Brand.Mine) else MaterialTheme.colorScheme.surfaceVariant,
            border = if (m.emergency) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error) else null,
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (!mine) Text(listOfNotNull(name, m.bot).joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                Text(m.text, style = MaterialTheme.typography.bodyLarge)
                Text(clockOf(m.at), Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun Composer(text: String, onText: (String) -> Unit, send: () -> Unit) {
    Row(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextField(
            text, onText, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 5,
            shape = RoundedCornerShape(24.dp),
            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        )
        IconButton(send, Modifier.padding(start = 6.dp).size(48.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(24.dp))) {
            Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = MaterialTheme.colorScheme.onPrimary)
        }
    }
}

/** The line under the top bar that says who can read this room, for each child in it. */
@Composable
private fun OversightLines(h: Household, v: RoomView, names: (String) -> String, onTap: () -> Unit) {
    for (b in v.banners) {
        val tier = b.tier ?: Tier.FIRST_MESSAGES
        val child = if (b.child == h.me) "your" else names(b.child) + "'s"
        val who = { pks: List<String> -> list(pks.map(names)) }
        val (text, colour) = when {
            b.catchingUp -> "This room hasn't caught up with $child new oversight yet. Until it does, the people shown can still see it." to MaterialTheme.colorScheme.errorContainer
            b.reading.isNotEmpty() && tier == Tier.GROWING_UP -> "${who(b.reading)} can read $child messages here, and everyone sees when they have. · ${tier.title}" to Brand.LeafSoft
            b.reading.isNotEmpty() -> "${who(b.reading)} can see this chat. · ${tier.title}" to Brand.LeafSoft
            b.notReading.isNotEmpty() -> "${who(b.notReading)} can't see this chat. · ${tier.title}" to MaterialTheme.colorScheme.surfaceVariant
            // A guardian who is in the room as themselves reads it like everyone else here:
            // still say so, so the line is always there.
            b.inOwnRight.isNotEmpty() -> {
                val one = b.inOwnRight.size == 1 && b.inOwnRight.single() != h.me
                "${who(b.inOwnRight)} ${if (one) "is" else "are"} in this chat, and ${if (one) "reads" else "read"} it like everyone here. · ${tier.title}" to MaterialTheme.colorScheme.surfaceVariant
            }
            else -> continue
        }
        Surface(Modifier.fillMaxWidth().clickable(onClick = onTap), color = colour) {
            Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                color = if (colour == Brand.LeafSoft) Brand.Leaf else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Notice(text: String) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.errorContainer) {
        Text(text, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
    }
}

@Composable
internal fun ActionCard(text: String, action: String, onAction: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text)
            Button(onAction) { Text(action) }
        }
    }
}

@Composable
private fun EmergencyCard(child: String, names: (String) -> String, open: (String?) -> Unit) {
    var reason by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("${names(child)}'s messages are theirs. In an emergency you can open them, and ${names(child)} is told straight away. Everyone in the room sees that you did.")
            OutlinedTextField(reason, { reason = it.take(280) }, Modifier.fillMaxWidth(), label = { Text("What should ${names(child)} be told?") })
            OutlinedButton({ confirm = true }, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Open in an emergency") }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Open ${names(child)}'s messages?") },
        text = { Text("${names(child)} will be told straight away, and so will everyone in this room.") },
        confirmButton = { TextButton({ confirm = false; open(reason.trim().ifEmpty { null }) }) { Text("Open them") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
    )
}

/** Who is in the room, adding people, leaving. */
@Composable
private fun PeopleSheet(graph: AppGraph, h: Household, room: KincludeRoom, v: RoomView, here: Boolean, names: (String) -> String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val s = v.state
    val inRoom = s?.members?.map { it.pk }?.toSet() ?: emptySet()
    AlertDialog(
        onDismissRequest = close,
        title = { Text(v.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                s?.members?.forEach { m ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(names(m.pk), 32.dp)
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(names(m.pk), fontWeight = FontWeight.SemiBold)
                            Text(when (m.role) {
                                MemberRole.GUARDIAN -> if (m.pk in s.readers) "guardian, can read" else "guardian, cannot read"
                                MemberRole.CHILD -> "child · ${v.tierOf[m.pk]?.title ?: ""}"
                                MemberRole.ADULT -> ""
                            }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val creator = v.creator
                        if (m.pk != h.me && creator != null && mayRemove(s, h.me, m.pk, creator)) TextButton({ scope.launch { room.remove(m.pk); close() } }) { Text("Remove") }
                    }
                }
                // Approved and invited, not here yet: someone who uses the KithMoot app can come in by its link.
                val context = androidx.compose.ui.platform.LocalContext.current
                v.proposals.filter { it.invited && it.role == Role.ADULT }.forEach { p ->
                    val link by androidx.compose.runtime.produceState<String?>(null, p.invitee) { value = room.kithMootLinkFor(p.invitee, graph.relays) }
                    link?.let { l ->
                        HorizontalDivider()
                        Text("${p.name ?: names(p.invitee)} is approved and invited. If they use the KithMoot app rather than Kinclude, send them this room's KithMoot link. It lets in only them.",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton({
                            context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                                .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, l), "Send the KithMoot link"))
                        }, Modifier.fillMaxWidth()) { Text("Send ${p.name ?: names(p.invitee)} a KithMoot link") }
                    }
                }
                if (graph.callsAllowed(room.roomId) && graph.spryPairing != null && !room.madeHere && v.reading && (graph.choosesCallServers || graph.sharesCallServer(room.roomId))) {
                    HorizontalDivider()
                    ShareCallServer(graph, room)
                }
                if (v.reading && here) SharedCallServers(graph, room, names)
                if (here && v.role == MemberRole.ADULT) {
                    HorizontalDivider()
                    Text("Invite", style = MaterialTheme.typography.titleSmall)
                    Text("Everyone already here has to agree, and a child's guardian with them.", style = MaterialTheme.typography.bodySmall)
                    h.data.children.filter { it.pk !in inRoom }.forEach { c ->
                        OutlinedButton({ scope.launch { runCatching { h.addChild(room, c.pk) }; graph.changed(); close() } }, Modifier.fillMaxWidth()) { Text("Add ${c.name ?: names(c.pk)}") }
                    }
                    h.data.contacts.filter { it.pk !in inRoom }.forEach { c ->
                        OutlinedButton({ scope.launch { room.propose(c.pk, Role.ADULT, c.name); graph.changed(); close() } }, Modifier.fillMaxWidth()) { Text("Invite ${c.name ?: names(c.pk)}") }
                    }
                    if (h.data.children.isEmpty() && h.data.contacts.isEmpty()) Text("Pair with a child, or add people you know, in the Family tab first.", style = MaterialTheme.typography.bodySmall)
                }
                if (here && v.creator != h.me && v.role != null && v.role != MemberRole.GUARDIAN) {
                    Spacer(Modifier.size(4.dp))
                    TextButton({ scope.launch { if (runCatching { graph.leaveRoom(room.roomId, memberSince = v.state?.member(h.me)?.at ?: 0) { room.remove(h.me) } }.getOrDefault(false)) close() } }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Leave this room") }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Done") } },
    )
}

/** Ask for the microphone (and camera), join the room's call, then go to the call screen. */
@Composable
fun rememberCall(graph: AppGraph, room: app.kinclude.core.CallRoom, onStarted: () -> Unit): (Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    var wantVideo by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) scope.launch {
            val call = graph.callFor(room) ?: return@launch
            // The call screen opens only for a call that was joined: a failure is said here instead.
            try { call.join(wantVideo && granted[Manifest.permission.CAMERA] == true); onStarted() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { problem = e.message?.takeIf { e is app.kinclude.core.CallException || e is IllegalStateException } ?: "The call could not be joined. Try again." }
        }
    }
    problem?.let { said ->
        AlertDialog(onDismissRequest = { problem = null }, confirmButton = { TextButton({ problem = null }) { Text("OK") } },
            title = { Text("The call did not start") }, text = { Text(said) })
    }
    return start@{ video ->
        if (!graph.callsAllowed(room.roomId)) return@start
        wantVideo = video
        launcher.launch(if (video) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA) else arrayOf(Manifest.permission.RECORD_AUDIO))
    }
}


/** "Sam is on a voice call. Join": the room's live call, from the roster, when this phone is not on it;
 *  [history] answers when the roster shows none. */
@Composable
internal fun LiveCallCard(graph: AppGraph, room: app.kinclude.core.CallRoom, names: (String) -> String, startCall: (Boolean) -> Unit,
                          history: () -> Pair<List<String>, Boolean>? = { null }) {
    val live = fromGraph(graph, room.roomId, "live-call") {
        val call = graph.callFor(room) ?: return@fromGraph null
        if (call.status != app.kinclude.core.RoomCall.Status.IDLE) null
        else call.onCall().takeIf { it.isNotEmpty() }?.let { on -> on.map { it.participant }.distinct() to on.any { it.video } }
    }
    val (people, video) = live ?: history() ?: return
    ActionCard("${list(people.map(names))} ${if (people.size == 1) "is" else "are"} on a ${if (video) "video" else "voice"} call.", "Join") { startCall(video) }
}

/** "Share my call server here": everyone in the room then calls through it. */
@Composable
internal fun ShareCallServer(graph: AppGraph, room: app.kinclude.core.CallRoom) {
    val scope = rememberCoroutineScope()
    var on by remember(room.roomId) { mutableStateOf(graph.sharesCallServer(room.roomId)) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Share my call server here", fontWeight = FontWeight.SemiBold)
            Text("Everyone in this room can then call through it. Turning it off ends their access within five minutes once your call server confirms it.",
                style = MaterialTheme.typography.bodySmall)
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                ?: fromGraph(graph, room.roomId, "removal-owed") { graph.callFor(room)?.spry?.removalOwed() == true }?.takeIf { it }?.let {
                    Text(app.kinclude.core.SPRY_REMOVAL_OWED, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
        }
        androidx.compose.material3.Switch(on, { next ->
            busy = true; problem = null
            scope.launch {
                // Off is off on this phone at once; whether the others' access is ending is the node's to confirm.
                val confirmed = try { graph.setShareCallServer(room, next) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { false }
                if (!confirmed) problem = "Sharing is off on this phone, but your call server did not confirm. The others may still be able to call through it until it does. Kinclude will ask it again."
                on = graph.sharesCallServer(room.roomId); busy = false
            }
        }, enabled = !busy && (on || graph.choosesCallServers))
    }
}

/**
 * Call servers shared in this room. Whoever runs one sees this phone's
 * internet address whenever a call here goes through it. The rule for using
 * one is [AppGraph.mayUseCallServer]; this says what it decided, and lets the
 * person choose where the choice is theirs.
 */
@Composable
internal fun SharedCallServers(graph: AppGraph, room: app.kinclude.core.CallRoom, names: (String) -> String) {
    if (!graph.callsAllowed(room.roomId)) return
    val offered = fromGraph(graph, room.roomId, "shared-call-servers") { graph.callFor(room)?.spry?.offered() ?: emptyList() } ?: return
    if (offered.isEmpty()) return
    HorizontalDivider()
    for (o in offered) {
        val host = o.host
        val who = host?.let(names)
        // An adult chooses every server once, named or not; a child can only stop using a guardian's, and take that back.
        val canChoose = graph.choosesCallServers || (host != null && graph.mayUseCallServerIfNotDeclined(host))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (who != null) "A call server shared by $who" else "A call server is shared here", fontWeight = FontWeight.SemiBold)
                Text(when {
                    o.usable && who == null -> "Your calls here can go through ${o.where}. Nobody in the room can be named as sharing it, and whoever runs it can see this phone's internet address when they do."
                    o.usable -> "Your calls here can go through ${o.where}. Whoever runs it can see this phone's internet address when they do."
                    !canChoose -> "This phone does not use ${o.where}. A child's phone uses only a call server one of their parents or carers shares."
                    who == null -> "If you use ${o.where}, your calls can go through it, here and wherever else it is shared. Nobody in the room can be named as sharing it, and whoever runs it can see this phone's internet address when they do."
                    else -> "If you use ${o.where}, your calls can go through it, here and in other rooms, and whoever runs it can see this phone's internet address when they do."
                }, style = MaterialTheme.typography.bodySmall)
            }
            if (canChoose) androidx.compose.material3.Switch(o.usable, { use -> graph.setUseCallServer(o.choice, use) })
        }
    }
}
