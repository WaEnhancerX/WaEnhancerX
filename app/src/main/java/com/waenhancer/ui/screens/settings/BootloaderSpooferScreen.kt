package com.waenhancer.ui.screens.settings

import com.waenhancer.ui.components.WaexSheetHorizontalMargin
import com.waenhancer.app.R
import com.waenhancer.utils.UiText

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waenhancer.licensing.features.BootloaderSpooferFeature
import com.waenhancer.ui.components.StitchSwitch
import com.waenhancer.ui.components.WaexTopBar
import com.waenhancer.ui.components.WaexModalBottomSheet
import com.waenhancer.ui.designsystem.WaexTheme
import com.waenhancer.ui.components.WaexCircularProgressIndicator
import com.waenhancer.ui.components.NetworkErrorCenter
import com.waenhancer.ui.navigation.LocalWaexNavController
import com.waenhancer.ui.navigation.LocalWaexPreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.shape.CircleShape
import com.waenhancer.ui.designsystem.WaexIcons
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Composable
fun BootloaderSpooferScreen() {
    val context = LocalContext.current
    val nav = LocalWaexNavController.current
    val prefs = LocalWaexPreferenceManager.current
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(prefs.getBoolean(BootloaderSpooferFeature.ENABLED, true)) }
    var custom by remember { mutableStateOf(prefs.getBoolean(BootloaderSpooferFeature.CUSTOM_ENABLED, false)) }
    var customReady by remember { mutableStateOf(BootloaderSpooferFeature.getCustomKeyboxXml(context).isNotBlank()) }
    var updated by remember { mutableStateOf(BootloaderSpooferFeature.getLastUpdated(context)) }
    var syncError by remember { mutableStateOf(BootloaderSpooferFeature.getLastError(context)) }
    var syncing by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<BootloaderSpooferFeature.VerificationReport?>(null) }
    var showReport by remember { mutableStateOf(false) }
    // Cache: track which source the report was generated for and when.
    // Key: "custom" or "managed"; value: epoch-millis of last successful verify.
    var reportSource by remember { mutableStateOf("") }
    var reportCachedAt by remember { mutableStateOf(0L) }
    val cacheValidMs = 60 * 60 * 1_000L // 1 hour
    var bootProbe by remember { mutableStateOf<BootloaderSpooferFeature.BootProbe?>(null) }
    var showBoot by remember { mutableStateOf(false) }
    var showModules by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    fun isReportCacheValid(forCustom: Boolean): Boolean {
        val expectedSource = if (forCustom) "custom" else "managed"
        return reportSource == expectedSource &&
                System.currentTimeMillis() - reportCachedAt < cacheValidMs &&
                report != null
    }

    fun runVerify(forCustom: Boolean, autoOpen: Boolean = true) {
        if (isReportCacheValid(forCustom)) {
            if (autoOpen) showReport = true
            return
        }
        verifying = true
        if (autoOpen) showReport = true
        scope.launch {
            var selectedXml = withContext(Dispatchers.IO) {
                if (forCustom) BootloaderSpooferFeature.getCustomKeyboxXml(context)
                else BootloaderSpooferFeature.getManagedKeyboxXml(context)
            }
            if (!forCustom && selectedXml.isBlank()) {
                val syncResult = withContext(Dispatchers.IO) {
                    try {
                        BootloaderSpooferFeature.syncDefaultKeybox(context)
                    } catch (e: Exception) {
                        null
                    }
                }
                if (syncResult != null) {
                    updated = syncResult
                    selectedXml = withContext(Dispatchers.IO) {
                        BootloaderSpooferFeature.getManagedKeyboxXml(context)
                    }
                }
            }
            report = withContext(Dispatchers.Default) {
                BootloaderSpooferFeature.verify(context, selectedXml, !forCustom)
            }
            reportSource = if (forCustom) "custom" else "managed"
            reportCachedAt = System.currentTimeMillis()
            verifying = false
        }
    }

    fun refreshManagedKeybox() {
        syncing = true
        syncError = ""
        BootloaderSpooferFeature.syncDefaultKeyboxAsync(context) { success, detail ->
            syncing = false
            if (success) {
                updated = detail
                syncError = ""
                Toast.makeText(
                    context,
                    UiText.get(R.string.waex_ui_managed_keybox_updated, "Managed keybox updated"),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                syncError = UiText.get(
                    R.string.waex_ui_managed_keybox_unavailable,
                    "Managed keybox unavailable"
                )
                if (NetworkErrorCenter.isNetworkError(detail)) {
                    NetworkErrorCenter.show(detail, retry = ::refreshManagedKeybox)
                } else {
                    Toast.makeText(
                        context,
                        UiText.get(R.string.waex_ui_refresh_failed_1_s, "Refresh failed: %1\$s", detail),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        if (BootloaderSpooferFeature.getManagedKeyboxXml(context).isBlank()) {
            refreshManagedKeybox()
        }
    }

    LaunchedEffect(Unit) {
        bootProbe = withContext(Dispatchers.IO) { BootloaderSpooferFeature.readDeviceBootState(context) }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val xml = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error(UiText.get(R.string.waex_ui_could_not_read_the_selected_file, "Could not read the selected file"))
                    require(xml.length <= 2_000_000) { UiText.get(R.string.waex_ui_keybox_file_is_too_large, "Keybox file is too large") }
                    BootloaderSpooferFeature.parse(xml)
                    BootloaderSpooferFeature.saveCustomKeyboxXml(context, xml)
                }
            }.onSuccess {
                customReady = true
                custom = true
                prefs.putBoolean(BootloaderSpooferFeature.CUSTOM_ENABLED, true)
                // Invalidate cache so next verify runs fresh for the new custom keybox.
                reportSource = ""
                Toast.makeText(context, UiText.get(R.string.waex_ui_custom_keybox_imported, "Custom keybox imported"), Toast.LENGTH_SHORT).show()
            }.onFailure { Toast.makeText(context, UiText.get(R.string.waex_ui_invalid_keybox_1_s, "Invalid keybox: %1\$s", it.message), Toast.LENGTH_LONG).show() }
        }
    }

    Scaffold(
        topBar = {
            WaexTopBar(
                UiText.get(R.string.feat_bootloader_spoofer_title, "Keybox & Bootloader"),
                onBackClick = { nav.popBack() },
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                imageVector = WaexIcons.MoreVert,
                                contentDescription = UiText.get(R.string.waex_ui_module_combinations, "Module combinations")
                            )
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(UiText.get(R.string.waex_ui_module_combos_entry, "Recommended module combinations")) },
                                leadingIcon = { Icon(WaexIcons.Extension, contentDescription = null) },
                                onClick = { menuOpen = false; showModules = true }
                            )
                        }
                    }
                }
            )
        },
        containerColor = colors.background
    ) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = WaexTheme.spacing.pageMargin, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            val managedReady = updated.isNotBlank()
            val statusColor = when {
                syncing -> colors.primary
                custom && customReady -> colors.success
                !custom && managedReady -> colors.success
                syncError.isNotBlank() -> colors.error
                else -> colors.warning
            }
            val statusTitle = when {
                syncing -> UiText.get(R.string.waex_ui_refreshing_managed_keybox, "Refreshing managed keybox")
                custom && customReady -> UiText.get(R.string.waex_ui_custom_keybox_ready, "Custom keybox ready")
                !custom && managedReady -> UiText.get(R.string.waex_ui_managed_keybox_ready, "Managed keybox ready")
                syncError.isNotBlank() -> UiText.get(R.string.waex_ui_managed_keybox_unavailable, "Managed keybox unavailable")
                else -> UiText.get(R.string.waex_ui_keybox_setup_required, "Keybox setup required")
            }
            val statusDescription = when {
                syncing -> UiText.get(R.string.waex_ui_downloading_and_validating_the_certifi, "Downloading and validating the certificate chain…")
                syncError.isNotBlank() && !managedReady -> syncError
                enabled -> UiText.get(R.string.waex_ui_active_after_whatsapp_is_restarted, "Active after WhatsApp is restarted")
                else -> UiText.get(R.string.waex_ui_enable_the_feature_when_your_source_is, "Enable the feature when your source is ready")
            }

            Surface(
                shape = radius.cardShape,
                color = colors.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (syncing) {
                        WaexCircularProgressIndicator(
                            Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = statusColor
                        )
                    } else {
                        Icon(
                            imageVector = when {
                                statusColor == colors.success -> WaexIcons.Check
                                statusColor == colors.error -> WaexIcons.Clear
                                else -> WaexIcons.Info
                            },
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            statusTitle,
                            style = typography.titleMd,
                            color = colors.onSurface
                        )
                        Text(
                            statusDescription,
                            style = typography.bodyMd,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            BootloaderStatusCard(probe = bootProbe, onClick = { showBoot = true })

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    sentenceCase(UiText.get(R.string.waex_ui_device_attestation, "Device attestation")),
                    style = typography.labelLg,
                    color = colors.primary
                )
                Surface(
                    shape = radius.cardShape,
                    color = colors.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SettingRow(
                        UiText.get(R.string.waex_ui_enable_bootloader_spoofer, "Enable keybox"),
                        UiText.get(R.string.waex_ui_spoof_the_locked_and_verified_boot_sta, "Apply a keybox so WhatsApp integrity checks see a verified device"),
                        enabled,
                        modifier = Modifier.padding(14.dp)
                    ) {
                        enabled = it
                        prefs.putBoolean(BootloaderSpooferFeature.ENABLED, it)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    sentenceCase(UiText.get(R.string.waex_ui_keybox_source, "Keybox source")),
                    style = typography.labelLg,
                    color = colors.primary
                )
                KeyboxSourceOption(
                    title = UiText.get(R.string.waex_ui_waex_managed_keybox, "WAEX managed keybox"),
                    description = if (managedReady) {
                        UiText.get(
                            R.string.waex_ui_validated_and_stored_privately_updated,
                            "Validated and stored privately\nUpdated: %1\$s",
                            formatUpdated(updated)
                        )
                    } else {
                        UiText.get(R.string.waex_ui_no_validated_managed_keybox_is_cached, "No validated managed keybox is cached yet")
                    },
                    selected = !custom,
                    onClick = {
                        custom = false
                        prefs.putBoolean(BootloaderSpooferFeature.CUSTOM_ENABLED, false)
                        reportSource = ""
                        if (managedReady) runVerify(forCustom = false, autoOpen = false)
                    }
                )
                KeyboxSourceOption(
                    title = UiText.get(R.string.waex_ui_custom_keybox, "Custom keybox"),
                    description = if (customReady) {
                        UiText.get(R.string.waex_ui_stored_privately_on_this_device, "Stored privately on this device")
                    } else {
                        UiText.get(R.string.waex_ui_import_a_keybox_xml_before_enabling, "Import a keybox.xml before enabling")
                    },
                    selected = custom,
                    onClick = {
                        custom = true
                        prefs.putBoolean(BootloaderSpooferFeature.CUSTOM_ENABLED, true)
                        reportSource = ""
                        if (customReady) runVerify(forCustom = true, autoOpen = false)
                    }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (custom) {
                    OutlinedButton(
                        onClick = { importer.launch("*/*") },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (customReady) UiText.get(R.string.waex_ui_replace_custom_keybox_xml, "Replace custom keybox.xml")
                            else UiText.get(R.string.waex_ui_import_custom_keybox_xml, "Import custom keybox.xml")
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = ::refreshManagedKeybox,
                        enabled = !syncing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (syncing) UiText.get(R.string.waex_ui_refreshing, "Refreshing…")
                            else UiText.get(R.string.waex_ui_refresh_managed_keybox, "Refresh managed keybox")
                        )
                    }
                }
                Button(
                    onClick = { runVerify(forCustom = custom) },
                    enabled = !verifying && (if (custom) customReady else managedReady),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (verifying) {
                        WaexCircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(UiText.get(R.string.waex_ui_verifying_keybox, "Verifying keybox…"))
                    } else {
                        Text(UiText.get(R.string.waex_ui_verify_selected_keybox, "Verify selected keybox"))
                    }
                }
            }

            Surface(
                shape = radius.cardShape,
                color = colors.primaryContainer,
                contentColor = colors.primary,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = WaexIcons.Info,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        UiText.get(R.string.waex_ui_restart_whatsapp_after_changing_the_ke, "Restart WhatsApp after changing the keybox source or enabling this feature."),
                        style = typography.bodyMd,
                        color = colors.onSurface
                    )
                }
            }
        }
    }
    if (showReport) VerificationSheet(
        report = report,
        isLoading = verifying,
        onDismiss = { showReport = false; if (!verifying) report = null }
    )
    if (showBoot) BootloaderSheet(
        probe = bootProbe,
        onDismiss = { showBoot = false }
    )
    if (showModules) ModuleCombinationsSheet(
        onDismiss = { showModules = false }
    )
}

@Composable
private fun BootloaderStatusCard(
    probe: BootloaderSpooferFeature.BootProbe?,
    onClick: () -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius

    val clean = probe?.isClean == true
    val known = probe != null && (probe.deviceLocked != null || probe.verifiedBootState != null)
    val accent = when {
        probe == null -> colors.onSurfaceVariant
        clean -> colors.success
        known -> colors.warning
        else -> colors.onSurfaceVariant
    }
    val statusText = when {
        probe == null -> "…"
        clean -> UiText.get(R.string.waex_ui_boot_locked_verified, "Locked & verified")
        known -> UiText.get(R.string.waex_ui_boot_unlocked, "Unlocked / not verified")
        else -> UiText.get(R.string.waex_ui_boot_status_unknown, "Status unknown")
    }

    Surface(
        shape = radius.cardShape,
        color = colors.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (probe != null && known && !clean) WaexIcons.Warning else WaexIcons.Security,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    UiText.get(R.string.waex_ui_bootloader_status, "Bootloader status"),
                    style = typography.titleMd,
                    color = colors.onSurface
                )
                Text(statusText, style = typography.bodyMd, color = accent)
            }
            Icon(
                imageVector = WaexIcons.ChevronRight,
                contentDescription = UiText.get(R.string.waex_ui_tap_for_attestation_report, "Tap for the full attestation report"),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BootloaderSheet(
    probe: BootloaderSpooferFeature.BootProbe?,
    onDismiss: () -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius

    val clean = probe?.isClean == true
    val known = probe != null && (probe.deviceLocked != null || probe.verifiedBootState != null)
    val accent = when {
        probe == null -> colors.onSurfaceVariant
        clean -> colors.success
        known -> colors.warning
        else -> colors.onSurfaceVariant
    }

    WaexModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WaexSheetHorizontalMargin)
                .padding(bottom = 28.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    UiText.get(R.string.waex_ui_bootloader_and_attestation, "Bootloader & attestation"),
                    style = typography.headlineMd,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceDim)
                        .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = WaexIcons.Clear,
                        contentDescription = UiText.get(R.string.waex_ui_close, "Close"),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            val verdict = when {
                probe == null -> UiText.get(R.string.waex_ui_boot_status_unknown, "Status unknown")
                clean -> UiText.get(R.string.waex_ui_boot_locked_verified, "Locked & verified")
                known -> UiText.get(R.string.waex_ui_boot_unlocked, "Unlocked / not verified")
                else -> UiText.get(R.string.waex_ui_boot_status_unknown, "Status unknown")
            }
            Surface(
                shape = radius.cardShape,
                color = accent.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (clean) WaexIcons.Success else WaexIcons.Security,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(
                        verdict,
                        style = typography.titleMd,
                        fontWeight = FontWeight.Bold,
                        color = accent
                    )
                }
            }

            if (probe == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    WaexCircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp, color = colors.primary)
                }
            } else {
                Text(
                    UiText.get(R.string.waex_ui_boot_state, "BOOT STATE"),
                    style = typography.labelLg,
                    color = colors.primary
                )
                Surface(
                    shape = radius.cardShape,
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        InfoRow(
                            UiText.get(R.string.waex_ui_device_locked, "Device locked"),
                            when (probe.deviceLocked) {
                                true -> UiText.get(R.string.waex_ui_yes, "Yes")
                                false -> UiText.get(R.string.waex_ui_no, "No")
                                else -> "—"
                            },
                            valueColor = when (probe.deviceLocked) {
                                true -> colors.success
                                false -> colors.warning
                                else -> colors.onSurfaceVariant
                            }
                        )
                        InfoRow(
                            UiText.get(R.string.waex_ui_verified_boot, "Verified boot"),
                            verifiedBootLabel(probe.verifiedBootState),
                            valueColor = when (probe.verifiedBootState) {
                                0 -> colors.success
                                1 -> colors.warning
                                2, 3 -> colors.error
                                else -> colors.onSurfaceVariant
                            }
                        )
                        if (probe.attested) {
                            InfoRow(
                                UiText.get(R.string.waex_ui_security_level, "Security level"),
                                securityLevelLabel(probe.securityLevel)
                            )
                            probe.attestationVersion?.let {
                                InfoRow(UiText.get(R.string.waex_ui_attestation_version, "Attestation version"), it.toString())
                            }
                        }
                        InfoRow(
                            UiText.get(R.string.waex_ui_read_via, "Read via"),
                            if (probe.attested) UiText.get(R.string.waex_ui_source_hardware, "Hardware key attestation")
                            else UiText.get(R.string.waex_ui_source_properties, "System properties")
                        )
                        if (probe.verifiedBootHash.isNotBlank()) {
                            InfoRow(
                                UiText.get(R.string.waex_ui_verified_boot_hash, "Verified boot hash"),
                                probe.verifiedBootHash,
                                mono = true
                            )
                        }
                    }
                }

                Text(
                    UiText.get(R.string.waex_ui_certificate_chain, "CERTIFICATE CHAIN"),
                    style = typography.labelLg,
                    color = colors.primary
                )
                if (probe.chain.isEmpty()) {
                    Text(
                        UiText.get(R.string.waex_ui_no_attestation_chain, "This device did not return a hardware attestation chain. The status above was read from system properties."),
                        style = typography.bodyMd,
                        color = colors.onSurfaceVariant
                    )
                } else {
                    probe.chain.forEachIndexed { index, cert ->
                        CertCard(cert, index, probe.chain.size)
                    }
                }
            }

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = radius.fullShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary
                )
            ) {
                Text(UiText.get(R.string.waex_ui_done, "Done"), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModuleCombinationsSheet(onDismiss: () -> Unit) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius

    val recommended = listOf(
        Triple(
            UiText.get(R.string.waex_ui_combo_magisk_device, "Magisk — Device integrity"),
            listOf("Magisk", "Zygisk", "Play Integrity Fix"),
            UiText.get(R.string.waex_ui_benefit_basic_device, "Basic + Device integrity")
        ),
        Triple(
            UiText.get(R.string.waex_ui_combo_magisk_strong, "Magisk — Strong integrity"),
            listOf("Magisk", "Zygisk", "Play Integrity Fix", "Tricky Store"),
            UiText.get(R.string.waex_ui_benefit_strong, "Basic + Device + Strong integrity (hardware attestation)")
        ),
        Triple(
            UiText.get(R.string.waex_ui_combo_ksu_strong, "KernelSU — Strong integrity"),
            listOf("KernelSU", "Zygisk Next / ReZygisk", "Play Integrity Fix", "Tricky Store"),
            UiText.get(R.string.waex_ui_benefit_strong, "Basic + Device + Strong integrity (hardware attestation)")
        ),
        Triple(
            UiText.get(R.string.waex_ui_combo_apatch_strong, "APatch — Strong integrity"),
            listOf("APatch", "Zygisk Next / ReZygisk", "Play Integrity Fix", "Tricky Store"),
            UiText.get(R.string.waex_ui_benefit_strong, "Basic + Device + Strong integrity (hardware attestation)")
        )
    )

    val avoid = listOf(
        UiText.get(R.string.waex_ui_avoid_pif_usnf, "Play Integrity Fix + Universal SafetyNet Fix — they hook the same paths and clash. USNF is obsolete; use Play Integrity Fix alone."),
        UiText.get(R.string.waex_ui_avoid_two_zygisk, "Magisk Zygisk + Zygisk Next together — two Zygisk implementations conflict. Enable only one."),
        UiText.get(R.string.waex_ui_avoid_two_root, "Two root providers (e.g. Magisk + KernelSU) — unsupported and causes bootloops."),
        UiText.get(R.string.waex_ui_avoid_bad_keybox, "Tricky Store with an invalid or revoked keybox — Strong integrity fails. Use a valid keybox or leave it off."),
        UiText.get(R.string.waex_ui_avoid_multi_fingerprint, "More than one fingerprint spoofer — fingerprints collide and Device integrity fails.")
    )

    WaexModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WaexSheetHorizontalMargin)
                .padding(bottom = 28.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    UiText.get(R.string.waex_ui_module_combinations, "Module combinations"),
                    style = typography.headlineMd,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceDim)
                        .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = WaexIcons.Clear,
                        contentDescription = UiText.get(R.string.waex_ui_close, "Close"),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            Text(
                UiText.get(R.string.waex_ui_module_combos_intro, "Pick one root provider and one Zygisk provider, then add the integrity tools. These are the known-good setups — mixing anything outside them breaks integrity."),
                style = typography.bodyMd,
                color = colors.onSurfaceVariant
            )

            Text(
                UiText.get(R.string.waex_ui_combo_recommended, "RECOMMENDED SETUPS"),
                style = typography.labelLg,
                color = colors.success
            )
            recommended.forEach { (title, modules, benefit) ->
                ComboCard(title, modules, benefit)
            }

            Surface(
                shape = radius.cardShape,
                color = colors.primaryContainer,
                contentColor = colors.primary,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(WaexIcons.Info, contentDescription = null, modifier = Modifier.size(20.dp))
                    Text(
                        UiText.get(R.string.waex_ui_combo_whatsapp_note, "WAEX's own keybox already covers WhatsApp in its own process. Tricky Store is only needed if you also want system-wide hardware attestation for other apps."),
                        style = typography.bodyMd,
                        color = colors.onSurface
                    )
                }
            }

            Text(
                UiText.get(R.string.waex_ui_combo_avoid, "DO NOT COMBINE"),
                style = typography.labelLg,
                color = colors.error
            )
            Surface(
                shape = radius.cardShape,
                color = colors.surfaceContainerLow,
                border = BorderStroke(1.dp, colors.error.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    avoid.forEach { reason ->
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = WaexIcons.Clear,
                                contentDescription = null,
                                tint = colors.error,
                                modifier = Modifier
                                    .size(18.dp)
                                    .padding(top = 1.dp)
                            )
                            Text(reason, style = typography.bodyMd, color = colors.onSurface, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            Text(
                UiText.get(R.string.waex_ui_combo_disclaimer, "These are third-party Magisk / KernelSU / APatch modules. Install them at your own discretion."),
                style = typography.labelSm,
                color = colors.onSurfaceVariant.copy(alpha = 0.8f)
            )

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = radius.fullShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary
                )
            ) {
                Text(UiText.get(R.string.waex_ui_done, "Done"), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun ComboCard(title: String, modules: List<String>, benefit: String) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius

    Surface(
        shape = radius.cardShape,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.success.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = typography.titleMd, fontWeight = FontWeight.Bold, color = colors.onSurface)
            Text(
                modules.joinToString("   +   "),
                style = typography.bodyMd,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "${UiText.get(R.string.waex_ui_combo_gives, "Gives")}:",
                    style = typography.labelSm,
                    color = colors.onSurfaceVariant
                )
                Text(benefit, style = typography.labelSm, color = colors.success, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, valueColor: Color? = null, mono: Boolean = false) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            label,
            style = typography.bodyMd,
            color = colors.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            value,
            style = if (mono) typography.labelSm else typography.bodyMd,
            fontFamily = if (mono) FontFamily.Monospace else null,
            fontWeight = FontWeight.SemiBold,
            color = valueColor ?: colors.onSurface,
            modifier = Modifier.weight(1.4f)
        )
    }
}

@Composable
private fun CertCard(cert: BootloaderSpooferFeature.CertInfo, index: Int, total: Int) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius
    val role = when {
        index == 0 -> UiText.get(R.string.waex_ui_cert_leaf, "Leaf (your device key)")
        index == total - 1 -> UiText.get(R.string.waex_ui_cert_root, "Root")
        else -> UiText.get(R.string.waex_ui_cert_intermediate, "Intermediate")
    }

    Surface(
        shape = radius.cardShape,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "#${index + 1}  $role",
                    style = typography.bodyMd,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Text(cert.keyAlgorithm, style = typography.labelSm, fontWeight = FontWeight.Bold, color = colors.primary)
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.3f), thickness = 0.5.dp)
            InfoRow(UiText.get(R.string.waex_ui_cert_subject, "Subject"), cert.subject, mono = true)
            InfoRow(UiText.get(R.string.waex_ui_cert_issuer, "Issuer"), cert.issuer, mono = true)
            InfoRow(UiText.get(R.string.waex_ui_cert_serial, "Serial"), cert.serial, mono = true)
            InfoRow(UiText.get(R.string.waex_ui_cert_valid, "Valid"), "${cert.notBefore} → ${cert.notAfter}")
            InfoRow("SHA-256", cert.sha256, mono = true)
        }
    }
}

@Composable
private fun verifiedBootLabel(state: Int?): String = when (state) {
    0 -> UiText.get(R.string.waex_ui_vb_verified, "Verified")
    1 -> UiText.get(R.string.waex_ui_vb_self_signed, "Self-signed")
    2 -> UiText.get(R.string.waex_ui_vb_unverified, "Unverified")
    3 -> UiText.get(R.string.waex_ui_vb_failed, "Failed")
    else -> "—"
}

@Composable
private fun securityLevelLabel(level: Int?): String = when (level) {
    0 -> UiText.get(R.string.waex_ui_sec_software, "Software")
    1 -> UiText.get(R.string.waex_ui_sec_tee, "Trusted environment (TEE)")
    2 -> UiText.get(R.string.waex_ui_sec_strongbox, "StrongBox")
    else -> "—"
}

private fun sentenceCase(value: String): String {
    val normalized = value.lowercase(Locale.getDefault())
    return normalized.replaceFirstChar { character ->
        if (character.isLowerCase()) character.titlecase(Locale.getDefault()) else character.toString()
    }
}

private fun formatUpdated(value: String): String {
    if (value.isBlank()) return ""
    return runCatching {
        val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val cleanValue = value.replace(Regex("\\.\\d+Z$|Z$"), "")
        val formatter = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.getDefault())
        formatter.format(parser.parse(cleanValue) ?: Date())
    }.getOrElse {
        value.replace("T", " ")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VerificationSheet(
    report: BootloaderSpooferFeature.VerificationReport?,
    isLoading: Boolean,
    onDismiss: () -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius
    val scoreColor = when {
        isLoading || report == null -> colors.onSurfaceVariant
        report.totalScore >= 85 -> colors.success
        report.totalScore >= 60 -> colors.warning
        else -> colors.error
    }

    WaexModalBottomSheet(
        onDismissRequest = onDismiss
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WaexSheetHorizontalMargin)
                .padding(bottom = 28.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header Row: Title & Close Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        UiText.get(R.string.waex_ui_keybox_verification, "Keybox Verification"),
                        style = typography.headlineMd,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                    Text(
                        if (isLoading) UiText.get(R.string.waex_ui_verifying_keybox, "Verifying keybox…")
                        else report?.source ?: "",
                        style = typography.labelSm,
                        color = colors.onSurfaceVariant
                    )
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceDim)
                        .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = WaexIcons.Clear,
                        contentDescription = UiText.get(R.string.waex_ui_close, "Close"),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Score Banner
            Surface(
                shape = radius.cardShape,
                color = scoreColor.copy(alpha = 0.08f),
                border = BorderStroke(1.dp, scoreColor.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            WaexCircularProgressIndicator(
                                modifier = Modifier.size(36.dp),
                                strokeWidth = 3.dp,
                                color = colors.primary
                            )
                            Text(
                                UiText.get(R.string.waex_ui_verifying_keybox, "Verifying keybox…"),
                                style = typography.bodyMd,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    "${report?.totalScore ?: 0}",
                                    style = typography.headlineMd,
                                    fontWeight = FontWeight.Bold,
                                    color = scoreColor,
                                    fontSize = 28.sp
                                )
                                Text(
                                    " / 100",
                                    style = typography.bodyMd,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 4.dp, start = 2.dp)
                                )
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(scoreColor.copy(alpha = 0.15f))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                sentenceCase(
                                    if (report?.recommended == true) UiText.get(R.string.waex_ui_recommended, "Recommended")
                                    else UiText.get(R.string.waex_ui_needs_attention, "Needs attention")
                                ),
                                style = typography.labelSm,
                                fontWeight = FontWeight.Bold,
                                color = scoreColor,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }

            if (!isLoading) {
                if (report != null && report.error.isNotBlank()) {
                    AuditCard(UiText.get(R.string.waex_ui_parse_error, "Parse error"), 0, 0, listOf(report.error to false))
                } else if (report != null) {
                    AuditCard(
                        UiText.get(R.string.waex_ui_spoofer_runtime, "Spoofer Runtime"),
                        report.runtimeScore,
                        10,
                        listOf(
                            UiText.get(R.string.waex_ui_feature_enabled, "Feature enabled") to report.featureEnabled,
                            UiText.get(R.string.waex_ui_whatsapp_hook_active, "WhatsApp hook active") to report.hookActive
                        )
                    )

                    AuditCard(
                        UiText.get(R.string.waex_ui_ec_attestation_chain, "EC Attestation Chain"),
                        report.ecScore,
                        40,
                        listOf(
                            UiText.get(R.string.waex_ui_certificates_parsed, "Certificates parsed") to report.ecPresent,
                            UiText.get(R.string.waex_ui_trust_chain_verified, "Trust chain verified") to report.ecChainValid,
                            UiText.get(R.string.waex_ui_private_key_matches, "Private key matches") to report.ecKeyMatches,
                            UiText.get(R.string.waex_ui_certificate_is_current, "Certificate is current") to !report.ecExpired
                        )
                    )

                    if (report.rsaNotInKeybox) {
                        AuditCard(
                            UiText.get(R.string.waex_ui_rsa_attestation_chain, "RSA Attestation Chain"),
                            report.rsaScore,
                            20,
                            listOf(
                                UiText.get(R.string.waex_ui_ec_only_keybox, "EC-only keybox") to true,
                                UiText.get(R.string.waex_ui_rsa_not_applicable, "RSA not applicable") to true
                            )
                        )
                    } else {
                        AuditCard(
                            UiText.get(R.string.waex_ui_rsa_attestation_chain, "RSA Attestation Chain"),
                            report.rsaScore,
                            20,
                            listOf(
                                UiText.get(R.string.waex_ui_certificates_parsed, "Certificates parsed") to report.rsaPresent,
                                UiText.get(R.string.waex_ui_trust_chain_verified, "Trust chain verified") to report.rsaChainValid,
                                UiText.get(R.string.waex_ui_private_key_matches, "Private key matches") to report.rsaKeyMatches,
                                UiText.get(R.string.waex_ui_certificate_is_current, "Certificate is current") to !report.rsaExpired
                            )
                        )
                    }

                    AuditCard(
                        UiText.get(R.string.waex_ui_integrity_estimate, "Integrity Estimate"),
                        report.integrityScore,
                        30,
                        listOf(
                            UiText.get(R.string.waex_ui_basic_integrity_supported, "Basic integrity supported") to report.basicIntegrity,
                            UiText.get(R.string.waex_ui_device_integrity_supported, "Device integrity supported") to report.deviceIntegrity,
                            UiText.get(R.string.waex_ui_strong_integrity_supported, "Strong integrity supported") to report.strongIntegritySupported
                        )
                    )
                }

                Text(
                    UiText.get(R.string.waex_ui_this_is_a_local_configuration_audit_no, "This is a local configuration audit, not a live Google Play Integrity verdict."),
                    style = typography.labelSm,
                    color = colors.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }

            Button(
                onClick = onDismiss,
                enabled = !isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = radius.fullShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary
                )
            ) {
                Text(UiText.get(R.string.waex_ui_done, "Done"), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun AuditCard(title: String, score: Int, maximum: Int, checks: List<Pair<String, Boolean>>) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius

    Surface(
        shape = radius.cardShape,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    title,
                    style = typography.bodyMd,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "$score / $maximum",
                    style = typography.labelSm,
                    fontWeight = FontWeight.Bold,
                    color = colors.primary
                )
            }

            HorizontalDivider(
                color = colors.outlineVariant.copy(alpha = 0.3f),
                thickness = 0.5.dp
            )

            checks.forEach { (label, passed) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(if (passed) colors.successContainer else colors.errorContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (passed) WaexIcons.Check else WaexIcons.Clear,
                            contentDescription = null,
                            tint = if (passed) colors.onSuccessContainer else colors.onErrorContainer,
                            modifier = Modifier.size(11.dp)
                        )
                    }
                    Text(
                        label,
                        style = typography.bodyMd,
                        color = if (passed) colors.onSurface else colors.onSurfaceVariant,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun KeyboxSourceOption(
    title: String,
    description: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    val radius = WaexTheme.radius
    val interactionModifier = if (enabled) Modifier.clickable(onClick = onClick) else Modifier

    Surface(
        shape = radius.cardShape,
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .then(interactionModifier)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(selectedColor = colors.primary)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    title,
                    style = typography.titleMd,
                    color = if (enabled) colors.onSurface else colors.onSurfaceVariant
                )
                Text(
                    description,
                    style = typography.bodyMd,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SettingRow(
    title: String,
    summary: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onChecked: (Boolean) -> Unit
) {
    val colors = WaexTheme.colors
    val typography = WaexTheme.typography
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.bodyLg, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
            Text(summary, style = typography.bodyMd, color = colors.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        StitchSwitch(checked = checked, onCheckedChange = onChecked)
    }
}
