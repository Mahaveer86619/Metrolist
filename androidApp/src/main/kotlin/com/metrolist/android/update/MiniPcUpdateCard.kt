package com.metrolist.android.update

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.metrolist.shared.ui.update.GitHubMarkdown
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** "Mini PC update" card for the Updates screen. Hidden unless the build has an update service configured and a newer release exists. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MiniPcUpdateCard() {
    if (!MiniPcUpdate.enabled) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by MiniPcUpdate.status.collectAsState()
    val error by MiniPcUpdate.error.collectAsState()
    val download by MiniPcUpdate.downloadProgress.collectAsState()
    var installing by remember { mutableStateOf(false) }
    var awaitingPermission by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            val s = MiniPcUpdate.refresh()
            delay(if (s?.running == true) 3_000L else 60_000L)
        }
    }

    fun install() {
        scope.launch {
            installing = true
            MiniPcUpdate.downloadAndInstall(context)
            installing = false
        }
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (awaitingPermission && AppUpdateManager.canInstallPackages(context)) install()
            awaitingPermission = false
        }

    val s = status
    if (s == null || !s.visible) {
        if (s == null && error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
        return
    }

    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Mini PC update", style = MaterialTheme.typography.titleMedium)
            Text(
                "${s.latestName ?: s.latestTag} (${s.latestTag})",
                style = MaterialTheme.typography.titleSmall,
            )
            if (s.notes.isNotBlank()) {
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) { GitHubMarkdown(s.notes) }
            }
            if (s.running) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Text("Mini PC is working: ${s.jobPhase.orEmpty()}", style = MaterialTheme.typography.bodySmall)
            }
            download?.let {
                LinearWavyProgressIndicator(progress = { it / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Downloading… $it%", style = MaterialTheme.typography.bodySmall)
            }
            if (s.failed && !s.ready) {
                Text("The last build failed.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                val detail = s.jobReport ?: s.jobLogTail.joinToString("\n")
                if (detail.isNotBlank()) {
                    Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                        Text(detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (s.ready && !s.running) {
                s.buildReport?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 6) }
                Button(
                    enabled = !installing,
                    onClick = {
                        if (AppUpdateManager.canInstallPackages(context)) {
                            install()
                        } else {
                            awaitingPermission = true
                            permissionLauncher.launch(
                                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()),
                            )
                        }
                    },
                ) { Text(if (installing) "Installing…" else "Install") }
            } else {
                Button(
                    enabled = !s.running,
                    onClick = { scope.launch { MiniPcUpdate.startUpdate() } },
                ) { Text(if (s.running) "Updating…" else if (s.failed) "Retry" else "Update") }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
