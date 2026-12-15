package app.kinclude.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kinclude.AppGraph
import app.kinclude.core.Household
import app.kinclude.core.KithMootMessage
import kotlinx.coroutines.launch

/** "Dad's bot", for a bot that proved whose it is. */
fun botOf(owner: String?, names: (String) -> String): String? = owner?.let { "${names(it)}'s bot" }

/**
 * A plain KithMoot room, such as a game's chat: messages and who is here.
 * Kinclude's rules do not run here, so the screen says whose room it is.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KithMootChatScreen(graph: AppGraph, roomId: String, back: () -> Unit, call: () -> Unit) {
    val household by graph.household.collectAsStateWithLifecycle()
    val h = household ?: return
    val room = h.kithmoot[roomId] ?: run { back(); return }
    val v = fromGraph(graph, roomId) { room.view() } ?: return
    val names = { pk: String -> if (pk == h.me) "You" else v.people.firstOrNull { it.participant == pk }?.name ?: v.messages.lastOrNull { it.from == pk }?.name ?: nameOf(h, emptyList(), pk) }
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var leaving by remember { mutableStateOf(false) }
    val left by graph.roomsLeft.collectAsStateWithLifecycle()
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
                    Column {
                        Text(v.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (v.people.isEmpty()) "KithMoot room" else "KithMoot room · " + list(v.people.map { p -> names(p.participant) + if (p.agent) " (bot)" else "" }),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    if (v.reading && roomId !in left && graph.canStartCall(room)) {
                        IconButton({ startCall(true) }) { Icon(Icons.Filled.Videocam, "Video call") }
                        IconButton({ startCall(false) }) { Icon(Icons.Filled.Call, "Voice call") }
                    }
                    TextButton({ leaving = true }) { Text("Leave") }
                },
            )
        },
        bottomBar = {
            if (v.reading) Composer(text, { text = it }) {
                val t = text.trim()
                if (t.isNotEmpty()) scope.launch { runCatching { room.send(t) }; text = ""; graph.changed() }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text("This is a KithMoot room, not one of your family rooms: anyone with its link can join, and Kinclude's approvals and oversight do not apply here.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (v.reading && roomId !in left) LiveCallCard(graph, room, names, startCall)
            // Call servers shared here are chosen as in a family room: nothing is used before the person says so.
            if (v.reading && roomId !in left) Column(Modifier.padding(horizontal = 16.dp)) { SharedCallServers(graph, room, names) }
            when {
                v.refused -> Text("The room did not let this phone in.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                !v.reading -> Text("Waiting for the room to let this phone in…", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val state = rememberLazyListState()
            LaunchedEffect(v.messages.size) { if (v.messages.isNotEmpty()) state.animateScrollToItem(v.messages.size - 1) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(v.messages, key = { it.id }) { m -> PlainBubble(m, m.from == h.me, names) }
            }
        }
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Leave ${v.name}?") },
        text = { Text("This phone forgets the room. You can join again with its link.") },
        confirmButton = { TextButton({ scope.launch { if (graph.leaveRoom(roomId) { h.leaveKithMoot(roomId) }) { leaving = false; back() } } }) { Text("Leave") } },
        dismissButton = { TextButton({ leaving = false }) { Text("Stay") } },
    )
}

@Composable
private fun PlainBubble(m: KithMootMessage, mine: Boolean, names: (String) -> String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(shape = RoundedCornerShape(16.dp), color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 300.dp)) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (!mine) Text(listOfNotNull(m.name ?: names(m.from), botOf(m.ownedBy, names)).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                Text(m.text, style = MaterialTheme.typography.bodyLarge)
                Text(clockOf(m.sentAt), Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Paste a KithMoot room's link to join it. */
@Composable
fun JoinKithMootDialog(graph: AppGraph, h: Household, onDone: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var joining by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text("Join a KithMoot room") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Paste the room's link, for example a game's chat. It is not a family room: anyone with the link can be in it.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(link, { link = it; problem = null }, label = { Text("https://kithmoot.app/j/#…") }, singleLine = true)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton({
                joining = true
                scope.launch {
                    runCatching { h.joinKithMoot(link) }
                        .onSuccess { graph.changed(); onDone(it.roomId) }
                        .onFailure { problem = it.message ?: "That link did not open a room."; joining = false }
                }
            }, enabled = link.isNotBlank() && !joining) { Text(if (joining) "Joining…" else "Join") }
        },
        dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
    )
}
