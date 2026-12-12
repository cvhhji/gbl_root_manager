package com.gbl.canoe.hawi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import com.gbl.canoe.hawi.R
import com.gbl.canoe.hawi.BuildConfig
import com.gbl.canoe.hawi.core.*
import java.io.File
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen(state: UiState, staged: File?, vm: AppViewModel, onExit: () -> Unit) {
    ManagerTheme(state.appearance, state.accent) {
        val view = LocalView.current
        val dark = managerDark(state.appearance)
        SideEffect {
            (view.context as? android.app.Activity)?.window?.let { window ->
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
        }
        val tabs = listOf(
            Triple(Screen.MAIN, R.string.tab_manage, Icons.Rounded.SpaceDashboard),
            Triple(Screen.ENTRIES, R.string.tab_entries, Icons.Rounded.FolderOpen),
            Triple(Screen.LOGS, R.string.log_title, Icons.Rounded.ReceiptLong),
            Triple(Screen.SETTINGS, R.string.settings, Icons.Rounded.Settings),
        )
        BackHandler(enabled = state.busy || state.screen != Screen.MAIN) { vm.back() }
        Scaffold(
            topBar = {
                TopAppBar(title = {
                    Text(stringResource(tabs.first { it.first == state.screen }.second), style = MaterialTheme.typography.headlineMedium)
                }, actions = {
                    IconButton(onClick = { vm.refresh() }, enabled = !state.busy) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.refresh_status))
                    }
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
            },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    tabs.forEach { (screen, label, icon) ->
                        NavigationBarItem(selected = state.screen == screen, onClick = { vm.navigate(screen) },
                            enabled = !state.busy, icon = { Icon(icon, null) }, label = { Text(stringResource(label)) },
                            colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer))
                    }
                }
            },
            floatingActionButton = {
                if (state.screen == Screen.ENTRIES && state.phase == Phase.READY && state.entries.isNotEmpty()) {
                    FloatingActionButton(onClick = vm::requestAddEntry, containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                        Icon(Icons.Rounded.Add, stringResource(R.string.add_title))
                    }
                }
            },
        ) { padding ->
            val modifier = Modifier.fillMaxSize().padding(padding)
            when (state.screen) {
                Screen.MAIN -> ManagementScreen(state, vm, modifier)
                Screen.ENTRIES -> EntriesScreen(state, vm, modifier)
                Screen.SETTINGS -> SettingsScreen(state, vm, modifier, onExit)
                Screen.LOGS -> LogsScreen(state, vm, modifier)
            }
        }
        state.prompt?.let { prompt ->
            AlertDialog(onDismissRequest = vm::dismissPrompt, title = { Text(prompt.title) }, text = { Text(prompt.body) },
                confirmButton = { TextButton(onClick = { vm.confirmPrompt() }) { Text(prompt.confirm) } },
                dismissButton = { prompt.dismiss?.let { TextButton(onClick = { vm.dismissPrompt() }) { Text(it) } } })
        }
        if (staged != null) AddEntryDialog(vm)
        state.editing?.let { EditEntryDialog(it, vm) }
    }
}

@Composable
private fun Panel(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.20f))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
private fun OptionGroup(title: String, icon: ImageVector? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.26f))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                icon?.let { Icon(it, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary) }
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, success: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1.3f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End,
            color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun optionChipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.primary,
)

@Composable
private fun ToggleRow(title: String, detail: String, checked: Boolean, enabled: Boolean, action: (Boolean) -> Unit) {
    Surface(onClick = { action(!checked) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        color = if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.035f).compositeOver(MaterialTheme.colorScheme.surfaceContainerLow) else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.42f) else MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.6f))
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked, action, enabled = enabled)
        }
    }
}

@Composable
private fun ManagementScreen(state: UiState, vm: AppViewModel, modifier: Modifier) {
    val ready = state.rootGranted && state.phase == Phase.READY
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.20f))) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(painterResource(R.drawable.ic_gbl_mark), null, Modifier.size(42.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text("GBL Manager", style = MaterialTheme.typography.titleLarge)
                            Text(Platform.values().firstOrNull { it.repo == state.platform }?.displayName ?: stringResource(R.string.platform_pending), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(if (state.rootGranted) "ROOT" else "—", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    StatusRow(stringResource(R.string.device_model), state.info["model"] ?: "—")
                    StatusRow(stringResource(R.string.chip_and_slot), listOfNotNull(state.info["soc"], Slot.label(state.info["slot"])).joinToString(" · "))
                    Text(state.info["firmware"].orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            if (state.busy || state.phase == Phase.LOADING) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 10.dp))
            Text(state.message, style = MaterialTheme.typography.bodyMedium, color = if (state.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.phase == Phase.NO_ROOT || state.phase == Phase.ERROR) TextButton(onClick = { vm.refresh() }) { Text(stringResource(R.string.retry_root)) }
        }
        if (ready) {
            item {
                val sectionKey = "section-${state.platform}"
                var section by rememberSaveable(sectionKey) { mutableStateOf(if (state.info["boot.efi"] == "1" && state.info["menu"] == "1") "manage" else "install") }
                val sections = listOf("install" to R.string.nav_install, "manage" to R.string.maintenance_title, "images" to R.string.nav_images)
                val activeSection = sections.firstOrNull { it.first == section }?.first ?: "images"
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        sections.forEach { (key, label) ->
                            FilterChip(selected = activeSection == key, onClick = { section = key }, modifier = Modifier.weight(1f),
                                colors = optionChipColors(), enabled = !state.busy,
                                label = { Text(stringResource(label), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                        }
                    }
                    ComponentsPanel(state)
                    when (activeSection) {
                        "install" -> DeploymentPanel(state, vm)
                        "images" -> {
                            ImagePatchPanel(state, vm)
                            CustomImagePatchPanel(state, vm)
                        }
                        else -> MaintenancePanel(state, vm)
                    }
                }
            }
        }
        if (state.stages.isNotEmpty()) item {
            Panel(stringResource(R.string.operation_progress), Icons.Rounded.Checklist) {
                state.stages.forEach { stage ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (stage.state == StageState.RUNNING) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Icon(when (stage.state) { StageState.DONE -> Icons.Rounded.CheckCircle; StageState.RESTORED -> Icons.Rounded.Undo; else -> Icons.Rounded.ErrorOutline }, null, Modifier.size(18.dp), tint = if (stage.state == StageState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        Text(stage.title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                TextButton(onClick = vm::openLogs) { Text(stringResource(R.string.view_patch_log)) }
            }
        }
    }
}

@Composable
private fun ComponentsPanel(state: UiState) {
    val hawi = state.platform == "gbl_root_hawi"
    Panel(stringResource(R.string.installed_components), Icons.Rounded.Verified) {
        StatusRow("boot.efi", stringResource(if (state.info["boot.efi"] == "1") R.string.file_present else R.string.not_installed), state.info["boot.efi"] == "1")
        StatusRow(stringResource(if (hawi) R.string.bds_location_hawi else R.string.bds_location_canoe), stringResource(if (state.info["menu"] == "1") R.string.file_present else R.string.not_installed), state.info["menu"] == "1")
        StatusRow(stringResource(R.string.menu_config), stringResource(if (state.info["settings.fat"] == "1") R.string.file_present else R.string.not_installed), state.info["settings.fat"] == "1")
        if (hawi) StatusRow("UefiSecApp", stringResource(when (state.info["entry"]) {
            "bds" -> R.string.entry_state_bds
            "legacy" -> R.string.entry_state_legacy
            "none" -> R.string.entry_state_none
            else -> R.string.entry_state_unknown
        }))
    }
}

@Composable
private fun PatchOptions(state: UiState, firstStage: Boolean, vendorBoot: Boolean, onFirstStage: (Boolean) -> Unit, onVendorBoot: (Boolean) -> Unit) {
    ToggleRow(stringResource(R.string.patch_first_stage), stringResource(R.string.first_stage_hint), firstStage, !state.busy, onFirstStage)
    ToggleRow(stringResource(R.string.patch_vendor_boot), stringResource(if (state.info["vendor_boot_supported"] == "1") R.string.vendor_hint else R.string.vendor_unsupported), vendorBoot, !state.busy && state.info["vendor_boot_supported"] == "1", onVendorBoot)
}

@Composable
private fun MaintenancePanel(state: UiState, vm: AppViewModel) {
    val hawi = state.platform == "gbl_root_hawi"
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Panel(stringResource(R.string.maintenance_title), Icons.Rounded.Tune) {
            ActionRow(stringResource(R.string.components_title), stringResource(R.string.components_hint), Icons.Rounded.SystemUpdateAlt, !state.busy && state.info["boot.efi"] == "1") { vm.requestUpdateComponents() }
            if (hawi) ActionRow(stringResource(R.string.stage_entry), stringResource(R.string.entry_short), Icons.Rounded.Login, !state.busy && state.info["menu"] == "1") { vm.requestRepairEntry() }
        }
        OptionGroup(stringResource(R.string.ota_title), Icons.Rounded.SwapHoriz) {
                Text(stringResource(if (hawi) R.string.ota_short_hawi else R.string.ota_short_canoe), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatusRow(stringResource(R.string.target_slot), Slot.fromSuffix(state.info["slot"])?.other?.label ?: "—")
                Text(stringResource(R.string.ota_patch_options), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                PatchOptions(state, state.firstStage, state.vendorBoot, vm::setFirstStage, vm::setVendorBoot)
                Button(onClick = vm::requestOtaUpdate, enabled = !state.busy && state.info["boot.efi"] == "1", modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.ota_run))
                }
        }
    }
}

@Composable
private fun ImagePatchPanel(state: UiState, vm: AppViewModel) {
    Panel(stringResource(R.string.partition_tools), Icons.Rounded.BuildCircle) {
        Text(stringResource(R.string.image_patch_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OptionGroup(stringResource(R.string.image_target_group), Icons.Rounded.SwapHoriz) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(!state.patchOther, { vm.setPatchOther(false) }, label = { Text(stringResource(R.string.current_slot, Slot.label(state.info["slot"]))) }, colors = optionChipColors(), enabled = !state.busy)
                FilterChip(state.patchOther, { vm.setPatchOther(true) }, label = { Text(stringResource(R.string.other_slot, Slot.fromSuffix(state.info["slot"])?.other?.label ?: "—")) }, colors = optionChipColors(), enabled = !state.busy)
            }
        }
        OptionGroup(stringResource(R.string.image_options_group), Icons.Rounded.SaveAlt) {
            PatchOptions(state, state.imageFirstStage, state.imageVendorBoot, vm::setImageFirstStage, vm::setImageVendorBoot)
            ToggleRow(stringResource(R.string.preview_only), stringResource(R.string.preview_hint), state.preview, !state.busy, vm::setPreview)
            Button(onClick = vm::requestPatchPartitions, enabled = !state.busy && (state.imageFirstStage || state.imageVendorBoot), modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                Text(stringResource(if (state.preview) R.string.generate_images else R.string.patch_title))
            }
        }
    }
}

@Composable
private fun CustomImagePatchPanel(state: UiState, vm: AppViewModel) {
    Panel(stringResource(R.string.custom_images_title), Icons.Rounded.FileOpen) {
        Text(stringResource(R.string.custom_images_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OptionGroup(stringResource(R.string.patch_first_stage), Icons.Rounded.BuildCircle) {
            CustomImageSource(state.customInitLabel, !state.busy, { vm.pickCustomImage(true) }, { vm.clearCustomImage(true) })
        }
        OptionGroup(stringResource(R.string.patch_vendor_boot), Icons.Rounded.BuildCircle) {
            val supported = state.info["vendor_boot_supported"] == "1"
            if (!supported) Text(stringResource(R.string.vendor_unsupported), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            CustomImageSource(state.customVendorLabel, !state.busy && supported, { vm.pickCustomImage(false) }, { vm.clearCustomImage(false) })
        }
        val selected = state.customFirstStage || state.customVendorBoot
        val inputsReady = (!state.customFirstStage || state.customInitLabel != null) && (!state.customVendorBoot || state.customVendorLabel != null)
        Button(onClick = vm::requestPatchImages, enabled = !state.busy && selected && inputsReady, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
            Text(stringResource(R.string.patch_and_save))
        }
    }
}

@Composable
private fun CustomImageSource(label: String?, enabled: Boolean, onImport: () -> Unit, onClear: () -> Unit) {
    Text(label ?: stringResource(R.string.no_image_selected), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = onImport, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Text(stringResource(R.string.import_image))
        }
        if (label != null) TextButton(onClick = onClear, enabled = enabled) { Text(stringResource(R.string.clear_selected_image)) }
    }
}

@Composable
private fun InstallStep(number: Int, title: String, detail: String) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(26.dp).clip(RoundedCornerShape(9.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                Text(number.toString(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ActionRow(title: String, detail: String, icon: ImageVector, enabled: Boolean, action: () -> Unit) {
    Surface(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DeploymentPanel(state: UiState, vm: AppViewModel) {
    val deploy = state.deploy ?: DeployUi()
    val hawi = state.platform == "gbl_root_hawi"
    var advanced by remember { mutableStateOf(false) }
    val ready = !state.busy && deploy.currentLabel != null && deploy.slotVulnerable != null && (deploy.slotVulnerable == true || deploy.vulnVerified == true)
    Panel(stringResource(R.string.full_install_title), Icons.Rounded.RocketLaunch) {
        Text(stringResource(R.string.install_intro), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OptionGroup(stringResource(if (hawi) R.string.deploy_section_android_esp else R.string.deploy_section_current), Icons.Rounded.FolderOpen) {
            StatusRow(stringResource(R.string.selected_source), deploy.currentLabel ?: stringResource(R.string.deploy_status_none))
            Text(stringResource(R.string.loader_output), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            OutlinedButton(onClick = { vm.usePartitionCurrent() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.read_partition)) }
            OutlinedButton(onClick = vm::pickDeployCurrentAbl, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.import_image)) }
        TextButton(onClick = { advanced = !advanced }, enabled = !state.busy) { Text(stringResource(R.string.more_sources)) }
        if (advanced) {
            ActionRow(stringResource(R.string.deploy_pick_patched), stringResource(R.string.keep_loader_hint), Icons.Rounded.Folder, !state.busy, vm::pickDeployPatchedEfi)
            if (!hawi) {
                Text(deploy.vulnLabel ?: stringResource(if (deploy.slotVulnerable == true) R.string.deploy_slot_vuln else R.string.deploy_slot_clean), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.downloadVulnAbl() }, enabled = !state.busy && deploy.slotVulnerable == false, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.deploy_cloud)) }
                    OutlinedButton(onClick = vm::pickDeployVulnAbl, enabled = !state.busy && deploy.slotVulnerable == false, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.import_abl)) }
                }
            }
        }
        }
        OptionGroup(stringResource(R.string.install_targets_group), Icons.Rounded.InstallMobile) {
            InstallStep(2, stringResource(if (hawi) R.string.bds_location_hawi else R.string.bds_location_canoe), stringResource(if (hawi) R.string.menu_destination_hawi else R.string.menu_destination_canoe))
            InstallStep(3, if (hawi) "UefiSecApp · ${Slot.label(state.info["slot"])}" else stringResource(R.string.boot_entry_canoe), stringResource(if (hawi) R.string.entry_install_hawi else R.string.entry_install_canoe))
        }
        OptionGroup(stringResource(R.string.install_patch_options), Icons.Rounded.BuildCircle) {
            PatchOptions(state, state.firstStage, state.vendorBoot, vm::setFirstStage, vm::setVendorBoot)
        }
        Button(onClick = vm::requestDeploy, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = RoundedCornerShape(16.dp)) {
            Icon(Icons.Rounded.InstallMobile, null, Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.full_install_run))
        }
        if (deploy.done) Text(stringResource(if (!hawi && deploy.efispClean) R.string.fresh_canoe_done else R.string.deploy_reboot_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun EntriesScreen(state: UiState, vm: AppViewModel, modifier: Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(state.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.phase != Phase.READY || state.entries.isEmpty()) {
            Panel(stringResource(R.string.tab_entries), Icons.Rounded.FolderOpen) {
                Text(stringResource(R.string.entries_import_hint), style = MaterialTheme.typography.bodyMedium)
                Button(onClick = vm::requestImportEntries, enabled = !state.busy && state.rootGranted && state.info["boot.efi"] == "1") { Text(stringResource(R.string.entries_import)) }
            }
        } else EntryList(state, vm)
    }
}

@Composable
private fun SettingsScreen(state: UiState, vm: AppViewModel, modifier: Modifier, onExit: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val platform = Platform.values().firstOrNull { it.repo == state.platform }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Panel(stringResource(R.string.app_language), Icons.Rounded.Translate) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("zh" to R.string.language_zh, "en" to R.string.language_en).forEach { (key, label) ->
                    FilterChip(state.language == key, { vm.setLanguage(key) }, label = { Text(stringResource(label)) },
                        enabled = !state.busy && state.phase != Phase.LOADING, colors = optionChipColors())
                }
            }
        } }
        item { Panel(stringResource(R.string.appearance_title), Icons.Rounded.Palette) {
            OptionGroup(stringResource(R.string.appearance_mode_group)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("system" to R.string.theme_system, "light" to R.string.theme_light, "dark" to R.string.theme_dark).forEach { (key, label) ->
                    FilterChip(state.appearance == key, { vm.setAppearance(key) }, label = { Text(stringResource(label)) }, colors = optionChipColors())
                }
            }
            }
            OptionGroup(stringResource(R.string.accent_group)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf("blue" to Color(0xFF007AFF), "green" to Color(0xFF0E9F6E), "violet" to Color(0xFF6C5CE7), "amber" to Color(0xFFD97706)).forEach { (key, color) ->
                    FilledIconButton(onClick = { vm.setAccent(key) }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = color), modifier = Modifier.size(42.dp)) {
                        Icon(if (state.accent == key) Icons.Rounded.Check else Icons.Rounded.Circle, stringResource(when (key) { "green" -> R.string.accent_green; "violet" -> R.string.accent_violet; "amber" -> R.string.accent_amber; else -> R.string.accent_blue }), Modifier.size(if (state.accent == key) 24.dp else 10.dp), tint = Color.White)
                    }
                }
            }
            }
        } }
        item { Panel(stringResource(R.string.backup_settings), Icons.Rounded.Backup) {
            ToggleRow(stringResource(R.string.backup_images), stringResource(R.string.backup_images_hint), state.backupImages, !state.busy, vm::setBackupImages)
        } }
        item { Panel(stringResource(R.string.about_app), Icons.Rounded.Info) {
            StatusRow(stringResource(R.string.app_version), BuildConfig.VERSION_NAME)
            StatusRow(stringResource(R.string.app_author), "zaomi")
            SelectionContainer { Text("com.gbl.canoe.hawi", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            platform?.let {
                OutlinedButton(onClick = { uriHandler.openUri("https://github.com/cvhhji/${it.repo}") }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Code, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.view_source_github, it.displayName))
                }
            }
            OutlinedButton(onClick = onExit, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.exit_app)) }
        } }
    }
}

@Composable
private fun LogsScreen(state: UiState, vm: AppViewModel, modifier: Modifier) {
    val list = rememberLazyListState()
    LaunchedEffect(state.log.size) {
        if (state.log.isNotEmpty() && list.firstVisibleItemIndex >= state.log.size - 18) list.animateScrollToItem(state.log.lastIndex)
    }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Panel(stringResource(R.string.log_title), Icons.Rounded.ReceiptLong) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::requestLogExport) { Icon(Icons.Rounded.IosShare, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.export_log)) }
            OutlinedButton(onClick = vm::clearLog, enabled = !state.busy) { Text(stringResource(R.string.logs_clear)) }
        }
        Text(Platform.values().firstOrNull { it.repo == state.platform }?.displayName.orEmpty(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (state.log.isEmpty()) Centered(stringResource(R.string.logs_empty))
        else Surface(Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize().padding(16.dp), state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(state.log) { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            }
        }
    }
}

@Composable
private fun Centered(text: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { Text(text) }
}

@Composable
private fun ColumnScope.EntryList(state: UiState, vm: AppViewModel) {
    val listState = rememberLazyListState()
    val density = LocalDensity.current






    var draggingId by remember { mutableLongStateOf(-1L) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    fun slotHeight(): Float {
        val info = listState.layoutInfo.visibleItemsInfo
        if (info.isEmpty()) return with(density) { 78.dp.toPx() }
        return info.sumOf { it.size }.toFloat() / info.size +
            with(density) { 6.dp.toPx() }
    }

    Panel(stringResource(R.string.tab_entries), Icons.Rounded.FolderOpen) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { vm.save() }, enabled = !state.busy) {
            Text(stringResource(R.string.btn_save))
        }
        Text(stringResource(R.string.hint_drag),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall)
    }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth().weight(1f),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(state.entries, key = { _, e -> e.id }) { i, e ->
            val isDragging = e.id == draggingId
            Card(
                Modifier.fillMaxWidth()
                    .zIndex(if (isDragging) 1f else 0f)
                    .animateItem()
                    .graphicsLayer {
                        translationY = if (isDragging) dragOffset else 0f
                        scaleX = if (isDragging) 1.03f else 1f
                        scaleY = if (isDragging) 1.03f else 1f
                        alpha = if (isDragging) 0.95f else 1f
                        shadowElevation = if (isDragging) 24f else 0f
                    },
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, if (isDragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                colors = CardDefaults.cardColors(
                    containerColor = if (isDragging)
                        MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Row(Modifier.padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {





                    Icon(Icons.Filled.DragHandle,
                        stringResource(R.string.drag_handle),
                        Modifier
                            .pointerInput(e.id) {
                                detectDragGestures(
                                    onDragStart = {
                                        draggingId = e.id
                                        dragOffset = 0f
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val h = slotHeight()
                                        while (h > 0f && abs(dragOffset) >= h) {
                                            val from = vm.indexOfEntry(draggingId)
                                            if (from < 0) break
                                            val to = if (dragOffset > 0f) from + 1 else from - 1
                                            if (to !in state.entries.indices) {
                                                break
                                            }
                                            vm.moveEntry(from, to)
                                            dragOffset -= if (to > from) h else -h
                                        }
                                    },
                                    onDragEnd = { draggingId = -1L; dragOffset = 0f },
                                    onDragCancel = { draggingId = -1L; dragOffset = 0f },
                                )
                            }
                            .padding(8.dp))

                    Column(Modifier.weight(1f)
                        .clickable(enabled = !state.busy) { vm.startEdit(i) }) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(e.name, style = MaterialTheme.typography.titleMedium)
                            if (e.isSystem) {
                                AssistChip(onClick = {}, label = {
                                    Text(stringResource(R.string.entry_system),
                                        style = MaterialTheme.typography.labelSmall)
                                })
                            }
                        }
                        Text(
                            "${e.address.orEmpty()}${e.path}" +
                                (if (e.args.isNotBlank()) " ${e.args}" else ""),
                            style = MaterialTheme.typography.bodySmall)
                        if (e.stagedFile != null) Text(stringResource(R.string.staged_pending),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }

                    if (!e.isSystem) {
                        IconButton(onClick = { vm.removeEntry(i) }, enabled = !state.busy) {
                            Icon(Icons.Filled.Delete, stringResource(R.string.delete))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddEntryDialog(vm: AppViewModel) {
    var name by remember { mutableStateOf("") }
    var file by remember { mutableStateOf("") }
    var args by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { vm.cancelAdd() },
        title = { Text(stringResource(R.string.add_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.add_hint),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true)
                OutlinedTextField(value = file, onValueChange = { file = it },
                    label = { Text(stringResource(R.string.field_file)) },
                    singleLine = true)
                OutlinedTextField(value = args, onValueChange = { args = it },
                    label = { Text(stringResource(R.string.field_args)) },
                    singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.onAddDialog(name, file, args) }) {
                Text(stringResource(R.string.btn_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelAdd() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

@Composable
private fun EditEntryDialog(e: BootEntry, vm: AppViewModel) {
    var name by remember(e.id) { mutableStateOf(e.name) }
    var file by remember(e.id) { mutableStateOf(e.fileName) }
    var args by remember(e.id) { mutableStateOf(e.args) }
    AlertDialog(
        onDismissRequest = { vm.cancelEdit() },
        title = { Text(stringResource(R.string.edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (e.isSystem) {
                    Text(stringResource(R.string.edit_hint_system_name),
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true)
                if (!e.isSystem) {
                    OutlinedTextField(value = file, onValueChange = { file = it },
                        label = { Text(stringResource(R.string.field_file)) },
                        singleLine = true)
                    OutlinedTextField(value = args, onValueChange = { args = it },
                        label = { Text(stringResource(R.string.field_args)) },
                        singleLine = true)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.onEditDialog(name, file, args) }) {
                Text(stringResource(R.string.btn_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelEdit() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}
