package eu.kanade.tachiyomi.ui.reader.translator

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

/**
 * The chat pane hosted in ReaderActivity's compose overlay, anchored to the
 * bottom. Half = bottom half of the screen (the activity shrinks the viewer
 * to the top half, so the page is not covered), Full = whole screen.
 *
 * The pane is ALWAYS composed, even when Closed (height fraction 0): removing
 * it would detach the WebView. Resizing only re-measures the same WebView, so
 * login state, the conversation, and a streaming reply survive every resize.
 * No animation, per Ashraf's design rule.
 *
 * Labels are hardcoded English for now; they should move to i18n-kmk (KMR)
 * with the wiring diff (see report-reader.md).
 */
@Composable
fun TranslatorPane(
    controller: ReaderTranslatorController,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    var showProfiles by remember { mutableStateOf(false) }
    var showModes by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    var showAddProfile by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(state.paneMode.heightFraction)
            .imePadding()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // Header row 1: profile, mode, size cycle. Thumb-reachable at the
        // top edge of the pane; the reader bottom bar is covered while open.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                TextButton(onClick = { showProfiles = true }) {
                    Text(state.profile.name)
                }
                DropdownMenu(expanded = showProfiles, onDismissRequest = { showProfiles = false }) {
                    state.profiles.forEach { profile ->
                        DropdownMenuItem(
                            text = { Text(profile.name) },
                            onClick = {
                                showProfiles = false
                                controller.selectProfile(profile)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Add custom chatbot…") },
                        onClick = {
                            showProfiles = false
                            showAddProfile = true
                        },
                    )
                }
            }
            Box {
                TextButton(onClick = { showModes = true }) {
                    Text(state.mode.name)
                }
                DropdownMenu(expanded = showModes, onDismissRequest = { showModes = false }) {
                    TranslateMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(mode.name) },
                            onClick = {
                                showModes = false
                                controller.setMode(mode)
                            },
                        )
                    }
                }
            }
            TextButton(onClick = controller::onTranslateButton) { Text("Translate") }
            Box(modifier = Modifier.weight(1f))
            TextButton(onClick = controller::cyclePaneMode) {
                Text(
                    when (state.paneMode) {
                        PaneMode.Closed -> "Half"
                        PaneMode.Half -> "Full"
                        PaneMode.Full -> "Close"
                    },
                )
            }
        }

        // Header row 2: plain progress text + page actions.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.progressText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
                maxLines = 2,
            )
            TextButton(onClick = controller::toggleOriginalTranslation) {
                Text(if (state.showingTranslation) "Original" else "Translation")
            }
            TextButton(onClick = { showPrompt = true }) { Text("Prompt") }
            TextButton(onClick = { showLog = true }) { Text("Log") }
        }
        if (state.currentState !is PageTranslationState.Idle &&
            state.currentState !is PageTranslationState.Done
        ) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
            )
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = controller::useVisibleReply) { Text("Use visible reply") }
            if (state.hasPopup) {
                TextButton(onClick = { controller.webViewHolder.closeTopPopup() }) {
                    Text("Close popup")
                }
            }
        }

        // The chatbot itself. Same container view every recomposition; the
        // holder swaps main/popup WebViews inside it.
        AndroidView(
            factory = { controller.webViewHolder.container },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }

    if (showPrompt) {
        PromptDialog(
            initial = state.prompt,
            onDismiss = { showPrompt = false },
            onSave = {
                controller.setPrompt(it)
                showPrompt = false
            },
        )
    }
    if (showLog) {
        LogDialog(log = state.log, onDismiss = { showLog = false })
    }
    if (showAddProfile) {
        AddProfileDialog(
            onDismiss = { showAddProfile = false },
            onAdd = { name, url ->
                controller.addCustomProfile(name, url)
                showAddProfile = false
            },
        )
    }
}

/**
 * Thin progress strip shown over the reader while the pane is closed and work
 * is running, so Ahead progress is visible without opening the chat.
 */
@Composable
fun TranslatorProgressChip(
    controller: ReaderTranslatorController,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    val busy = state.queuedCount > 0 || when (state.currentState) {
        PageTranslationState.Queued,
        PageTranslationState.LoadingImage,
        PageTranslationState.Extracting,
        PageTranslationState.Sending,
        PageTranslationState.WaitingReply,
        PageTranslationState.Rendering,
        -> true
        else -> false
    }
    if (state.paneMode != PaneMode.Closed || !busy) return
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        shape = MaterialTheme.shapes.small,
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text(state.progressText, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
            )
        }
    }
}

@Composable
private fun PromptDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Prompt (sent with every request)") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LogDialog(log: List<String>, onDismiss: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Translator log") },
        text = {
            Text(
                text = if (log.isEmpty()) "No entries yet." else log.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    scope.launch {
                        val text = log.joinToString("\n")
                        val clipEntry = ClipData.newPlainText("Translator log", text).toClipEntry()
                        clipboard.setClipEntry(clipEntry)
                    }
                },
            ) { Text("Copy") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun AddProfileDialog(
    onDismiss: () -> Unit,
    onAdd: (name: String, url: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add custom chatbot") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Chat URL") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Generic input/send/reply detection is used. If it cannot " +
                        "drive the site, use Translate + \"Use visible reply\".",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank() && url.startsWith("http")) onAdd(name, url) },
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
