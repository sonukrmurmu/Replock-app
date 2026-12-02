package com.replock.app.ui.sensitive

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.replock.app.RepLockApplication
import com.replock.app.service.SensitiveAppDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class SensitiveRow(
    val name: String,
    val packageName: String,
    val icon: ImageBitmap,
    val autoDetected: Boolean
)

/**
 * "Sensitive Apps (Auto-Pause)": banking / UPI apps for which RepLock switches its
 * accessibility service off while they're open (back on 10 minutes after leaving).
 * Auto-detected apps can be switched off; any other app can be switched on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SensitiveAppsScreen(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as RepLockApplication
    val blocked by app.timeBankRepository.blockedPackages.collectAsStateWithLifecycle(initialValue = emptySet())

    var rows by remember { mutableStateOf<List<SensitiveRow>?>(null) }
    var query by remember { mutableStateOf("") }
    // Bumped on every toggle so the switch states re-read SharedPreferences.
    var version by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        rows = withContext(Dispatchers.IO) {
            val upi = runCatching { SensitiveAppDetector.upiHandlers(context) }.getOrDefault(emptySet())
            app.installedAppsProvider.getInstalledApps().map {
                SensitiveRow(
                    name = it.appName,
                    packageName = it.packageName,
                    icon = it.icon.toBitmap(96, 96).asImageBitmap(),
                    autoDetected = SensitiveAppDetector.isAutoDetected(it.packageName, upi)
                )
            }.sortedWith(compareByDescending<SensitiveRow> { it.autoDetected }.thenBy { it.name.lowercase() })
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sensitive Apps (Auto-Pause)") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Text(
                text = "While one of these apps is open, RepLock turns its accessibility service off " +
                    "so banking / UPI apps work. It turns back on 10 minutes after you leave. " +
                    "Blocked apps can't be sensitive.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Spacer(Modifier.padding(4.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search apps") }
            )
            Spacer(Modifier.padding(4.dp))

            val list = rows
            if (list == null) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(Modifier.padding(32.dp))
                }
            } else {
                val manual = remember(version) { SensitiveAppDetector.manualPackages(context) }
                val excluded = remember(version) { SensitiveAppDetector.excludedPackages(context) }
                val filtered = list.filter {
                    query.isBlank() || it.name.contains(query, true) || it.packageName.contains(query, true)
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(filtered, key = { it.packageName }) { row ->
                        val isBlocked = row.packageName in blocked
                        val checked = !isBlocked &&
                            ((row.autoDetected && row.packageName !in excluded) || row.packageName in manual)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Image(bitmap = row.icon, contentDescription = null, modifier = Modifier.size(36.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = when {
                                        isBlocked -> "In Block List (Protected)"
                                        row.autoDetected -> "Auto-detected"
                                        else -> row.packageName
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = checked,
                                enabled = !isBlocked,
                                onCheckedChange = { on ->
                                    SensitiveAppDetector.setSensitive(context, row.packageName, on, row.autoDetected)
                                    version++
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
