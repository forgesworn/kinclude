package app.kinclude.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.kinclude.AppGraph
import app.kinclude.core.Backup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Long enough to resist guessing by someone who has the file. */
const val MIN_PASSPHRASE = 10

private val Secret = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password)

/**
 * Saves this phone as a file the person keeps somewhere else (a computer,
 * cloud storage, another phone), locked with a passphrase only they know.
 */
@Composable
fun BackupDialog(graph: AppGraph, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var first by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sealed by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val text = sealed
        if (uri == null || text == null) { busy = false; return@rememberLauncherForActivityResult }
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }
            }.onSuccess { graph.backedUp(); onDismiss() }
                .onFailure { error = "The file could not be written: ${it.message}"; busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Back up this phone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Saves who you are, your rooms and your family links to one file, locked with a passphrase. " +
                    "If this phone is lost or reset, that file and passphrase bring it all back on a new one.")
                Text("Keep the file somewhere other than this phone. Nobody can open it without the passphrase, and nobody can recover the passphrase for you.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(first, { first = it }, Modifier.fillMaxWidth(), label = { Text("Passphrase") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = Secret,
                    supportingText = { Text("At least $MIN_PASSPHRASE characters. A few words you will remember works well.") })
                OutlinedTextField(again, { again = it }, Modifier.fillMaxWidth(), label = { Text("Same passphrase again") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = Secret)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({
                error = when {
                    first.length < MIN_PASSPHRASE -> "Use at least $MIN_PASSPHRASE characters."
                    first != again -> "The two passphrases are not the same."
                    else -> null
                }
                if (error == null) {
                    busy = true
                    scope.launch {
                        runCatching { graph.backup(first.toCharArray()) }
                            .onSuccess {
                                sealed = it
                                val day = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
                                save.launch("kinclude-backup-$day.kinclude")
                            }
                            .onFailure { error = it.message ?: "The backup could not be made."; busy = false }
                    }
                }
            }, enabled = !busy) { Text(if (busy) "Locking…" else "Save backup file") }
        },
        dismissButton = { TextButton(onDismiss, enabled = !busy) { Text("Not now") } },
    )
}

/** On a new phone: pick a backup file, give its passphrase, and carry on as before. */
@Composable
fun RestoreButton(graph: AppGraph) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var file by remember { mutableStateOf<String?>(null) }
    var passphrase by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)!!.use { String(it.readBytes()) } } }
                .onSuccess { file = it; passphrase = ""; error = null }
                .onFailure { error = "That file could not be read." }
        }
    }
    OutlinedButton({ pick.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth().height(52.dp)) { Text("Restore from a backup") }
    if (file == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (file != null) AlertDialog(
        onDismissRequest = { if (!busy) file = null },
        title = { Text("Restore from a backup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Use the passphrase you chose when you made this backup. Use it on one phone at a time: set the old phone aside if you still have it.")
                OutlinedTextField(passphrase, { passphrase = it }, Modifier.fillMaxWidth(), label = { Text("Passphrase") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = Secret)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({
                busy = true; error = null
                scope.launch {
                    runCatching { graph.restore(file!!, passphrase.toCharArray()) }
                        .onSuccess { file = null }
                        .onFailure {
                            error = when (it) { is Backup.WrongPassphrase, is Backup.NotABackup -> it.message; else -> "That did not work: ${it.message}" }
                        }
                    busy = false
                }
            }, enabled = !busy && passphrase.isNotEmpty()) { Text(if (busy) "Opening…" else "Restore") }
        },
        dismissButton = { TextButton({ file = null }, enabled = !busy) { Text("Cancel") } },
    )
}
