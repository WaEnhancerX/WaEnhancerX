package com.waenhancer.ui.screens.settings

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waenhancer.ui.components.WaexModalBottomSheet
import com.waenhancer.ui.components.WaexSheetTitle
import com.waenhancer.ui.components.WaexTopBar
import com.waenhancer.ui.designsystem.WaexTheme
import com.waenhancer.ui.navigation.LocalWaexNavController
import com.waenhancer.utils.HookedAppInfo
import com.waenhancer.utils.TargetAppManager
import com.waenhancer.utils.TargetPrefsTransfer
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Backs up and restores the `shared_prefs` of a target WhatsApp-based app with root. Every declared
 * target shares the same preference files, so a backup from one WhatsApp (appearance, chats, data
 * usage, auto-download, …) can be dropped into another, or into a fresh reinstall, instead of
 * reconfiguring everything by hand.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TargetPrefsBackupScreen() {
    val context = LocalContext.current
    val navController = LocalWaexNavController.current
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius
    val spacing = WaexTheme.spacing
    val scope = rememberCoroutineScope()

    val detectedApps by TargetAppManager.detectedApps.collectAsState()
    val installed = detectedApps.filter { it.isInstalled }

    var busyMessage by remember { mutableStateOf<String?>(null) }
    var showExportSheet by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<TargetPrefsTransfer.ExportResult?>(null) }
    var importPreview by remember { mutableStateOf<TargetPrefsTransfer.ImportPreview?>(null) }

    // Read fresh target state on entry; drop any stray staged files on exit.
    LaunchedEffect(Unit) { TargetAppManager.refresh(context) }
    DisposableEffect(Unit) { onDispose { TargetPrefsTransfer.cleanup(context) } }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    // Save the finished archive to a user-chosen location, named after the source package.
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val export = pendingExport
        pendingExport = null
        if (uri == null || export == null) {
            TargetPrefsTransfer.cleanup(context)
            return@rememberLauncherForActivityResult
        }
        busyMessage = "Saving backup…"
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { TargetPrefsTransfer.writeTo(context, export.archive, uri) }.exceptionOrNull()
            }
            TargetPrefsTransfer.cleanup(context)
            busyMessage = null
            toast(if (error == null) "Saved ${export.fileCount} settings files" else "Could not save: ${error.message}")
        }
    }

    fun runExport(app: HookedAppInfo) {
        showExportSheet = false
        busyMessage = "Reading ${app.appName} settings…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { TargetPrefsTransfer.export(context, app.packageName, app.versionName) }
            }
            busyMessage = null
            result.onSuccess { export ->
                pendingExport = export
                saveLauncher.launch(TargetPrefsTransfer.suggestedFileName(export.packageName))
            }.onFailure { toast(it.message ?: "Export failed") }
        }
    }

    fun runRestore(target: HookedAppInfo) {
        val preview = importPreview ?: return
        importPreview = null
        busyMessage = "Restoring into ${target.appName}…"
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                TargetPrefsTransfer.restore(context, preview.stageDir, target.packageName)
            }
            TargetPrefsTransfer.cleanup(context)
            busyMessage = null
            toast(
                if (error == null) "Restored ${preview.fileNames.size} settings files into ${target.appName}. Reopen it to see them."
                else "Restore failed: $error"
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busyMessage = "Reading backup…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { TargetPrefsTransfer.stageImport(context, uri) }
            }
            busyMessage = null
            result.onSuccess { importPreview = it }
                .onFailure { toast(it.message ?: "Could not read this backup") }
        }
    }

    Scaffold(
        topBar = {
            WaexTopBar(
                title = "Backup app settings",
                onBackClick = { if (busyMessage == null) navController.popBack() }
            )
        },
        containerColor = colors.background
    ) { insets ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets),
            contentPadding = PaddingValues(horizontal = spacing.pageMargin, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                InfoCard {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.Info, contentDescription = null, tint = colors.primary, modifier = Modifier.size(24.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Move your settings between WhatsApps",
                                style = typography.bodyMd,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface
                            )
                            Text(
                                text = "Every WhatsApp build keeps the same kind of preferences, so a backup taken from one " +
                                    "app can be restored into another clone or into a fresh reinstall — no need to set them up again.",
                                style = typography.labelSm,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // What a backup does and does not carry, so the user knows before exporting.
            item {
                InfoCard {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("WHAT'S IN A BACKUP")
                        IncludeRow(included = true, text = "Appearance and theme")
                        IncludeRow(included = true, text = "Chat and conversation settings")
                        IncludeRow(included = true, text = "Notifications")
                        IncludeRow(included = true, text = "Data usage and auto-download")
                        IncludeRow(included = true, text = "Calls, media and status settings")
                        Spacer(Modifier.height(2.dp))
                        IncludeRow(included = false, text = "Privacy settings (last seen, read receipts, profile photo…)")
                        IncludeRow(included = false, text = "Account and registration (phone number, identity, keys)")
                        IncludeRow(included = false, text = "Chat backup, restore and migration settings")
                        Text(
                            text = "These are account-specific or tied to your number, so they are never copied to another app.",
                            style = typography.labelSm,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            item {
                InfoCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionLabel("EXPORT")
                        Text(
                            text = "Pick an installed WhatsApp and save its portable preferences to a backup file named after its package.",
                            style = typography.labelSm,
                            color = colors.onSurfaceVariant
                        )
                        Button(
                            onClick = { showExportSheet = true },
                            enabled = busyMessage == null,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.primary, contentColor = colors.onPrimary),
                            shape = radius.buttonShape,
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                            Text("  Export settings", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            item {
                InfoCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionLabel("IMPORT")
                        Text(
                            text = "Choose a backup file, then pick which installed WhatsApp to restore it into. The app is " +
                                "force-stopped first so it reloads the restored settings on next launch.",
                            style = typography.labelSm,
                            color = colors.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            enabled = busyMessage == null,
                            shape = radius.buttonShape,
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                        ) {
                            Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(20.dp))
                            Text("  Import settings", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            busyMessage?.let { message ->
                item { BusyRow(message) }
            }
        }
    }

    // ─── EXPORT: pick the source app ─────────────────────────────────────────
    if (showExportSheet) {
        TargetPickerSheet(
            title = "Export settings from",
            subtitle = "All preferences of the chosen app are saved to a backup file.",
            apps = installed,
            onPick = ::runExport,
            onDismiss = { showExportSheet = false }
        )
    }

    // ─── IMPORT: pick the destination app ────────────────────────────────────
    importPreview?.let { preview ->
        val created = remember(preview.createdAtEpochMs) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(preview.createdAtEpochMs))
        }
        val subtitle = buildString {
            append("From ${preview.sourcePackage}")
            preview.sourceVersionName?.takeIf { it.isNotBlank() }?.let { append(" · v${it.removePrefix("v")}") }
            append(" · ${preview.fileNames.size} files · $created")
        }
        TargetPickerSheet(
            title = "Restore settings into",
            subtitle = subtitle,
            apps = installed,
            onPick = ::runRestore,
            onDismiss = { importPreview = null; TargetPrefsTransfer.cleanup(context) }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TargetPickerSheet(
    title: String,
    subtitle: String,
    apps: List<HookedAppInfo>,
    onPick: (HookedAppInfo) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    WaexModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            WaexSheetTitle(text = title, modifier = Modifier.padding(top = 4.dp))
            Text(text = subtitle, style = typography.bodySm, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
            if (apps.isEmpty()) {
                Text(
                    text = "No WhatsApp app is installed on this device.",
                    style = typography.bodyMd,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                apps.forEach { app -> TargetOptionRow(app = app, onClick = { onPick(app) }) }
            }
        }
    }
}

@Composable
private fun TargetOptionRow(app: HookedAppInfo, onClick: () -> Unit) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    Surface(
        shape = WaexTheme.radius.mdShape,
        color = colors.surfaceDim,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = app.appName, style = typography.bodyMd, fontWeight = FontWeight.Bold, color = colors.onSurface)
            Text(
                text = app.packageName + if (app.versionName.isNotBlank()) "  ·  v${app.versionName.removePrefix("v")}" else "",
                style = typography.labelSm,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun InfoCard(
    borderColor: Color = WaexTheme.colors.outlineVariant,
    content: @Composable () -> Unit
) {
    Surface(
        shape = WaexTheme.radius.mdShape,
        color = WaexTheme.colors.surfaceDim,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun IncludeRow(included: Boolean, text: String) {
    val colors = WaexTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(
            imageVector = if (included) Icons.Rounded.CheckCircle else Icons.Rounded.Cancel,
            contentDescription = if (included) "Included" else "Not included",
            tint = if (included) colors.success else colors.error,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = text,
            style = WaexTheme.typography.labelSm,
            color = colors.onSurface
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = WaexTheme.typography.labelSm,
        color = WaexTheme.colors.primary,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp
    )
}
