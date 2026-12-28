package com.persistor

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun AppLogScreen(type: AppLogType, onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var entries by remember(type) { mutableStateOf(emptyList<AppLogEntry>()) }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingSave by remember { mutableStateOf<Pair<String, String>?>(null) }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val pending = pendingSave
        pendingSave = null
        if (uri != null && pending != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                    writer.write(pending.second)
                } ?: error(context.getString(R.string.log_file_open_failed))
                Toast.makeText(context, context.getString(R.string.log_saved), Toast.LENGTH_SHORT).show()
            } catch (failure: Exception) {
                Toast.makeText(
                    context,
                    context.getString(R.string.log_save_failed, failure.message.orEmpty()),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    fun reload() {
        entries = AppLogStore.list(context, type)
    }

    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(context.getString(type.titleRes), text))
        Toast.makeText(context, context.getString(R.string.log_copied), Toast.LENGTH_SHORT).show()
    }

    fun save(name: String, text: String) {
        pendingSave = name to text
        saveLauncher.launch(name)
    }

    LaunchedEffect(type) { reload() }

    Column(Modifier.fillMaxSize().background(colors.surface).padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PButton(onClick = onBack) { Text(stringResource(R.string.back), color = colors.onSurface) }
            PButton(onClick = { copy(entries.joinToString("\n") { it.content }) }, enabled = entries.isNotEmpty()) {
                Text(stringResource(R.string.ui_copy), color = colors.onSurface)
            }
            PButton(
                onClick = {
                    save(
                        "${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())}.txt",
                        entries.joinToString("\n") { it.content },
                    )
                },
                enabled = entries.isNotEmpty(),
            ) { Text(stringResource(R.string.log_save_all), color = colors.onSurface) }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(type.titleRes),
                color = colors.onSurface,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            PButton(onClick = { confirmClear = true }, enabled = entries.isNotEmpty()) {
                Text(stringResource(R.string.clear), color = colors.onSurface)
            }
        }

        if (entries.isEmpty()) {
            Text(stringResource(R.string.log_empty), color = colors.onSurface, modifier = Modifier.padding(top = 12.dp))
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(entries, key = { it.file.absolutePath }) { entry ->
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp).framed().padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            dateFormat.format(Date(entry.createdAt)),
                            color = colors.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            entry.content,
                            color = colors.onSurface,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.height(180.dp).verticalScroll(rememberScrollState()),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PButton(onClick = { copy(entry.content) }) {
                                Text(stringResource(R.string.ui_copy), color = colors.onSurface)
                            }
                            PButton(onClick = { save(AppLogStore.outputFileName(entry.file), entry.content) }) {
                                Text(stringResource(R.string.log_save), color = colors.onSurface)
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = colors.surface,
            titleContentColor = colors.onSurface,
            textContentColor = colors.onSurface,
            title = { Text(stringResource(R.string.log_clear_title), color = colors.onSurface) },
            text = {
                Text(
                    stringResource(R.string.log_clear_confirmation, stringResource(type.titleRes)),
                    color = colors.onSurface,
                )
            },
            confirmButton = {
                PButton(onClick = {
                    confirmClear = false
                    try {
                        AppLogStore.deleteAll(context, type)
                        reload()
                    } catch (failure: Exception) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.log_clear_failed, failure.message.orEmpty()),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }) { Text(stringResource(R.string.clear), color = colors.onSurface) }
            },
            dismissButton = {
                PButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.cancel), color = colors.onSurface)
                }
            },
        )
    }
}
