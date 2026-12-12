package com.gbl.canoe.hawi.core

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gbl.canoe.hawi.R
import com.gbl.canoe.hawi.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File

enum class Phase { LOADING, NO_ROOT, READY, ERROR }

enum class Screen { MAIN, ENTRIES, SETTINGS, LOGS }
enum class StageState { RUNNING, DONE, FAILED, RESTORED }
data class OperationStage(val title: String, val state: StageState)

data class Prompt(val title: String, val body: String, val confirm: String,
                  val dismiss: String? = null,
                  val onConfirm: suspend () -> Unit,
                  val onDismiss: (suspend () -> Unit)? = null)


data class DeployUi(
    val efispClean: Boolean = true,
    val slotVulnerable: Boolean? = null,
    val currentLabel: String? = null,
    val currentIsEfi: Boolean = false,
    val vulnLabel: String? = null,
    val vulnVerified: Boolean? = null,
    val done: Boolean = false,
)

data class UiState(
    val platform: String = "",
    val info: Map<String, String> = emptyMap(),
    val stages: List<OperationStage> = emptyList(),
    val rootGranted: Boolean = false,
    val patchOther: Boolean = false,
    val preview: Boolean = false,
    val appearance: String = "system",
    val accent: String = "blue",
    val exportLog: Boolean = false,
    val error: Boolean = false,
    val firstStage: Boolean = true,
    val vendorBoot: Boolean = false,
    val imageFirstStage: Boolean = true,
    val imageVendorBoot: Boolean = false,
    val customFirstStage: Boolean = false,
    val customVendorBoot: Boolean = false,
    val customInitLabel: String? = null,
    val customVendorLabel: String? = null,
    val backupImages: Boolean = false,
    val phase: Phase = Phase.LOADING,
    val message: String = "",
    val entries: List<BootEntry> = emptyList(),
    val busy: Boolean = false,
    val prompt: Prompt? = null,
    val requestFile: FileRequest? = null,
    val editing: BootEntry? = null,
    val screen: Screen = Screen.MAIN,
    val deploy: DeployUi? = null,
    val log: List<String> = emptyList(),
)

data class FileRequest(val kind: Kind, val mime: String) {
    enum class Kind { ABL_CURRENT, ABL_VULN, PATCHED_EFI, EFI, INIT_BOOT_IMAGE, VENDOR_BOOT_IMAGE }
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val operationGuard = AtomicBoolean(false)
    @Volatile private var operationActive = false
    private var operationFailed = false

    private suspend fun operate(backupImages: Boolean = _ui.value.backupImages, block: suspend () -> Unit) {
        if (!operationGuard.compareAndSet(false, true)) return
        operationActive = true
        operationFailed = false
        update { copy(busy = true, error = false, stages = emptyList(), message = s(R.string.operation_starting)) }
        val lock = try { device.beginOperation(backupImages) } catch (e: Exception) {
            operationActive = false
            operationGuard.set(false)
            fail(e.message ?: s(R.string.payload_invalid))
            return
        }
        if (!lock.ok) { operationActive = false; operationGuard.set(false); fail(lock.message); return }
        try {
            block()
        } catch (e: Exception) {
            operationFailed = true
            fail(e.message ?: s(R.string.payload_invalid))
        } finally {
            withContext(NonCancellable) {
                val exported = try { device.exportOriginalImages() } catch (e: Exception) {
                    Device.Step(false, s(R.string.backup_export_failed), e.message.orEmpty())
                }
                logStep(exported)
                if (!exported.ok) fail(exported.message)
                else if (exported.message.isNotBlank()) {
                    log(exported.message)
                    update { copy(message = message + "\n" + exported.message) }
                }
                val commit = !operationFailed
                val result = try { device.endOperation(commit) } catch (e: Exception) {
                    Device.Step(false, e.message ?: s(R.string.rollback_failed))
                }
                operationActive = false
                operationGuard.set(false)
                if (!result.ok) fail(result.message)
                logStep(result)
                if (!commit) {
                    log(s(if (result.ok) R.string.rollback_done else R.string.rollback_failed))
                    if (result.ok) update { copy(stages = stages.map { if (it.state == StageState.DONE) it.copy(state = StageState.RESTORED) else it }) }
                } else if (result.ok) {
                    log(s(R.string.operation_committed))
                }
                if (!commit || !result.ok) update { copy(deploy = deploy?.copy(done = false)) }
                runCatching { refreshInfo() }.onFailure { log(it.message.orEmpty()) }
                update { copy(busy = false) }
            }

        }
    }

    private val preferences = app.getSharedPreferences("appearance", 0)
    private val _ui = MutableStateFlow(UiState(
        appearance = preferences.getString("mode", "system") ?: "system",
        accent = preferences.getString("accent", "blue") ?: "blue",
        backupImages = preferences.getBoolean("backup_images", false)))
    private var sessionPlatform: Platform? = Platform.values().firstOrNull { it.id == preferences.getString("platform", null) }
    private val logFile = File(app.filesDir, "manager.log")
    val ui: StateFlow<UiState> = _ui

    private val _staged = MutableStateFlow<File?>(null)
    val staged: StateFlow<File?> = _staged

    private lateinit var shell: RootShell
    private lateinit var device: Device
    private lateinit var nativeDir: File
    private var containerBytes: Long = 0
    private var pendingDeletes: List<String> = emptyList()
    private var pendingRenames: List<Pair<String, String>> = emptyList()

    private var sysUpdatePending = false
    private var startupJob: Job? = null
    private var customInitFile: File? = null
    private var customVendorFile: File? = null

    private fun s(id: Int) = getApplication<Application>().getString(id)
    private fun s(id: Int, vararg args: Any) =
        getApplication<Application>().getString(id, *args)

    private fun update(block: UiState.() -> UiState) {
        _ui.update { val next = it.block(); if (operationActive) next.copy(busy = true) else next }
    }

    private fun log(msg: String) {
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        val line = "[$stamp] $msg"
        update { copy(log = (log + line).takeLast(3000)) }
        runCatching {
            synchronized(logFile) {
                if (logFile.length() > 4 * 1024 * 1024) logFile.renameTo(File(logFile.parentFile, "manager.previous.log"))
                logFile.appendText(line + "\n")
            }
        }
    }

    private fun logOutput(output: String) {
        if (output.isBlank()) return
        for (line in output.lines()) {
            if (line.isNotBlank()) log(line)
        }
    }

    private fun logStep(step: Device.Step) = logOutput(step.detail)

    private fun fail(msg: String) {
        operationFailed = true
        log(msg)
        update { copy(phase = if (::device.isInitialized) Phase.READY else Phase.ERROR, error = true, message = msg, busy = false) }
    }

    fun start() {
        if (startupJob?.isActive == true) return
        if (::shell.isInitialized && _ui.value.phase != Phase.LOADING) return
        val app = getApplication<Application>()
        shell = RootShell()
        nativeDir = File(app.filesDir, "bin").apply { mkdirs() }
        nativeDir.listFiles()?.filter {
            (it.name.startsWith("image-init-") || it.name.startsWith("image-vendor-")) && it.name.endsWith(".img")
        }?.forEach { it.delete() }
        startupJob = viewModelScope.launch { boot(app) }
    }

    private suspend fun installAssets(context: Application) = withContext(Dispatchers.IO) {
        val platform = sessionPlatform ?: (Platform.detect(shell) ?: error(s(R.string.unsupported_platform))).also {
            sessionPlatform = it
            preferences.edit().putString("platform", it.id).apply()
        }
        val runtime = Payloads.install(context, shell, platform, nativeDir)
        device = Device(shell, nativeDir, context, platform = platform, runtimeDir = runtime)
        update { copy(platform = platform.repo) }
    }

    private suspend fun boot(context: Application) {
        update { copy(phase = Phase.LOADING, message = s(R.string.checking), error = false) }
        if (!withContext(Dispatchers.IO) { shell.available() }) {
            update { copy(phase = Phase.NO_ROOT, rootGranted = false, message = s(R.string.need_root)) }
            return
        }
        update { copy(rootGranted = true) }
        try {
            if (!::device.isInitialized) installAssets(context)
            refreshInfo()
            containerBytes = device.containerBytes() ?: error(s(R.string.err_efisp_bounds))
            log(s(R.string.session_platform, device.platform.repo, _ui.value.info["slot"].orEmpty()))
            if (_ui.value.info["settings.fat"] == "1") {
                val mount = device.mountContainer(containerBytes)
                logStep(mount)
                if (mount.ok) {
                    val entries = BootEntry.fromLines(device.readEntries().orEmpty())
                    update { copy(entries = entries) }
                } else log(mount.message)
            }
            update { copy(phase = Phase.READY, message = s(R.string.management_ready)) }
            openDeploy(false)

        } catch (e: Exception) { fail(e.message ?: s(R.string.payload_invalid)) }
    }

    private suspend fun refreshInfo() {
        val info = device.inspect()
        val vendorSupported = info["vendor_boot_supported"] == "1"
        update { copy(info = info, vendorBoot = vendorBoot && vendorSupported, imageVendorBoot = imageVendorBoot && vendorSupported,
            customVendorBoot = customVendorBoot && vendorSupported) }
    }

    fun refresh() = viewModelScope.launch {
        if (_ui.value.busy || _ui.value.phase == Phase.LOADING) return@launch
        if (!::device.isInitialized) { boot(getApplication()); return@launch }
        try { refreshInfo() } catch (e: Exception) { fail(e.message.orEmpty()) }
    }

    fun navigate(screen: Screen) {
        if (_ui.value.busy) return
        update { copy(screen = screen) }
    }

    fun setAppearance(mode: String) {
        if (mode !in listOf("system", "light", "dark")) return
        preferences.edit().putString("mode", mode).apply()
        update { copy(appearance = mode) }
    }

    fun setAccent(accent: String) {
        if (accent !in listOf("blue", "green", "violet", "amber")) return
        preferences.edit().putString("accent", accent).apply()
        update { copy(accent = accent) }
    }

    fun requestLogExport() = update { copy(exportLog = true) }

    fun endSession() {
        if (_ui.value.busy) return
        sessionPlatform = null
        preferences.edit().remove("platform").apply()
    }

    fun exportLogs(uri: Uri?) = viewModelScope.launch {
        update { copy(exportLog = false) }
        if (uri == null) return@launch
        try {
            withContext(Dispatchers.IO) {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(logFile.takeIf { it.isFile }?.readText() ?: _ui.value.log.joinToString("\n"))
                } ?: error(s(R.string.export_failed))
            }
            update { copy(message = s(R.string.export_done)) }
        } catch (e: Exception) { log(e.message.orEmpty()) }
    }

    private suspend fun <T> stage(label: String, successful: (T) -> Boolean = { true }, action: suspend () -> T): T {
        val index = _ui.value.stages.size
        update { copy(message = label, stages = stages + OperationStage(label, StageState.RUNNING)) }
        log(label)
        fun finish(state: StageState) = update {
            copy(stages = stages.mapIndexed { i, entry -> if (i == index) entry.copy(state = state) else entry })
        }
        return try {
            action().also { finish(if (successful(it)) StageState.DONE else StageState.FAILED) }
        } catch (e: Exception) {
            finish(StageState.FAILED)
            throw e
        }
    }

    private suspend fun step(title: Int, action: suspend () -> Device.Step): Boolean = step(s(title), action)

    private suspend fun step(label: String, action: suspend () -> Device.Step): Boolean {
        val result = stage(label, { it.ok }) {
            action().also { logStep(it); log(it.message) }
        }
        if (!result.ok) deployFail(result.message)
        return result.ok
    }

    private fun showReady(lines: List<String>, message: String) {
        update {
            copy(phase = Phase.READY, busy = false, message = message,
                 entries = BootEntry.fromLines(lines))
        }

    }

    private suspend fun showReadyOrUpdate(lines: List<String>, message: String) {
        showReady(lines, message)
        val outdated = SystemEfi.values().filter { !systemEfiCurrent(it) }
        val entriesOutdated = systemEntriesOutdated(lines)
        if (outdated.isEmpty() && !entriesOutdated) return

        val parts = outdated.map { s(it.labelRes) } +
            (if (entriesOutdated) listOf(s(R.string.sys_efi_entries)) else emptyList())
        val list = parts.joinToString(", ")
        log(s(R.string.log_sys_update, list))
        update {
            copy(prompt = Prompt(
                title = s(R.string.sys_update_title),
                body = s(R.string.sys_update_msg, list),
                confirm = s(R.string.sys_update_btn),
                dismiss = s(R.string.btn_cancel),
                onConfirm = { runSystemUpdate() },
                onDismiss = { sysUpdatePending = true }))
        }
    }

    private suspend fun systemEfiCurrent(efi: SystemEfi): Boolean =
        systemEfiContentCurrent(efi)

    private suspend fun systemEfiContentCurrent(efi: SystemEfi): Boolean {
        val asset = File(nativeDir, efi.asset)
        if (!asset.exists()) return false
        return when (efi) {
            SystemEfi.BDS -> device.bdsMatches(asset)
            else -> {
                val name = efi.destName ?: return false
                val local = File(nativeDir, "sys_check.efi")
                val got = device.readRootFile("${Device.EFISP_DIR}/$name", local)
                    ?: return false
                withContext(Dispatchers.IO) {
                    try {
                        asset.readBytes().contentEquals(local.readBytes())
                    } catch (e: Exception) {
                        false
                    }
                }
            }
        }
    }

    private suspend fun systemEntriesOutdated(lines: List<String>): Boolean {
        val (d, p) = device.persistAddress() ?: return false
        val address = "$d,$p"
        for (t in SYSTEM_BOOT_ENTRIES) {
            if (!systemTargetExists(t.target)) continue
            val want = t.line(address)
            if (lines.none { it.trim() == want }) return true
        }
        return false
    }

    private suspend fun systemTargetExists(target: String): Boolean =
        when (target) {
            Device.BOOT_PATH -> device.bootEfiExists()
            Device.BOOT_BACKUP_PATH -> device.bootBackupExists()
            else -> true
        }

    private suspend fun runSystemUpdate() = operate { runSystemUpdateBody() }

    private suspend fun runSystemUpdateBody() {
        if (!step(if (device.platform == Platform.HAWI) R.string.stage_qmcs else R.string.stage_bds) {
                device.flashBds(File(nativeDir, SystemEfi.BDS.asset)) }) return
        if (!step(R.string.stage_config) {
                val initialized = device.initializeContainer(containerBytes)
                logStep(initialized)
                if (initialized.ok) syncSystemEntries() else initialized
            }) return
        sysUpdatePending = false
        val lines = device.readEntries().orEmpty()
        update { copy(entries = BootEntry.fromLines(lines), message = s(R.string.sys_update_done)) }
    }

    private suspend fun syncSystemEntries(): Device.Step {
        val (d, p) = device.persistAddress() ?: error(s(R.string.err_no_persist_addr))
        val address = "$d,$p"
        val lines = device.readEntries() ?: error(s(R.string.payload_invalid))
        val entries = BootEntry.fromLines(lines).toMutableList()

        for (t in SYSTEM_BOOT_ENTRIES) {
            if (!systemTargetExists(t.target)) continue
            val want = t.line(address)
            val template = BootEntry.parse(want) ?: continue
            val matches = entries.indices.filter { entries[it].targets(t.target) }
            if (matches.isEmpty()) {
                entries.add(template)
                continue
            }
            val at = matches.first()
            if (entries[at].toLine() != want) {
                entries[at] = template.copy(id = entries[at].id)
            }
            for (i in matches.drop(1).sortedDescending()) {
                entries.removeAt(i)
            }
        }

        val written = device.writeEntries(entries.map { it.toLine() })
        if (!written.ok) return written
        update { copy(entries = entries) }
        return written
    }

    private var deployCurrentFile: File? = null
    private var deployCurrentIsEfi = false
    private var deployPrepared: File? = null
    private var deployVulnFile: File? = null
    private var deployReturn: Screen = Screen.MAIN

    fun openDeploy(fromSettings: Boolean) = viewModelScope.launch {
        if (_ui.value.busy) return@launch
        if (_ui.value.deploy != null) { update { copy(screen = Screen.MAIN) }; return@launch }
        update { copy(screen = Screen.MAIN, busy = true, deploy = DeployUi(), message = s(if (device.platform == Platform.HAWI) R.string.deploy_probing_hawi else R.string.deploy_probing)) }
        try {
            val clean = !device.efispHasMz()
            val input = device.currentAblFile()
            val vulnerable = input?.let { device.probeGbl(it).also(::logStep).ok }
            update { copy(deploy = deploy?.copy(efispClean = clean, slotVulnerable = vulnerable)) }
            if (input != null) {
                acceptCurrentAbl(input, s(R.string.deploy_from_partition))
            }
            if (device.platform == Platform.CANOE && vulnerable == false) {
                device.fetchRepoAbl(bundledOnly = true)?.let { checkVulnAbl(it, s(R.string.deploy_bundled_label)) }
            }
            update { copy(busy = false, message = s(R.string.management_ready)) }
        } catch (e: Exception) { fail(e.message ?: s(R.string.payload_invalid)) }
    }

    fun pickDeployCurrentAbl() = update {
        copy(requestFile = FileRequest(FileRequest.Kind.ABL_CURRENT, "*/*"))
    }

    fun pickDeployPatchedEfi() = update {
        copy(requestFile = FileRequest(FileRequest.Kind.PATCHED_EFI,
            "application/octet-stream"))
    }

    fun pickDeployVulnAbl() {
        if (!::device.isInitialized || device.platform != Platform.CANOE || _ui.value.busy) return
        update { copy(prompt = Prompt(
            title = s(R.string.confirm_model_title),
            body = s(R.string.confirm_model_body),
            confirm = s(R.string.confirm_pick),
            dismiss = s(R.string.btn_cancel),
            onConfirm = {
                update {
                    copy(requestFile = FileRequest(FileRequest.Kind.ABL_VULN, "*/*"))
                }
            })) }
    }

    fun usePartitionCurrent() = viewModelScope.launch {
        val source = device.currentAblFile() ?: return@launch
        acceptCurrentAbl(source, s(R.string.deploy_from_partition))
    }

    fun downloadVulnAbl() = viewModelScope.launch {
        if (!::device.isInitialized || device.platform != Platform.CANOE || _ui.value.busy) return@launch
        update { copy(busy = true, message = s(R.string.busy_download)) }
        val f = device.fetchRepoAbl()
        if (f == null) {
            update { copy(busy = false, message = s(R.string.busy_repo)) }
            return@launch
        }
        checkVulnAbl(f, s(R.string.deploy_repo_label))
    }

    private suspend fun acceptCurrentAbl(f: File, label: String) {
        update { copy(busy = true, message = s(R.string.deploy_checking)) }
        val patched = device.patchAbl(f)
        logOutput(patched.output)
        if (patched.file == null) {
            update { copy(busy = false, message = s(R.string.deploy_err_not_abl)) }
            return
        }
        deployCurrentFile = f
        deployCurrentIsEfi = false
        deployPrepared = patched.file
        update { copy(busy = false, deploy = deploy?.copy(currentLabel = label)) }
    }

    private suspend fun checkVulnAbl(f: File, label: String) {
        update { copy(busy = true, message = s(R.string.deploy_checking)) }
        val probe = device.probeGbl(f)
        logStep(probe)
        deployVulnFile = if (probe.ok) f else null
        update {
            copy(busy = false,
                message = if (probe.ok) s(R.string.deploy_status_vuln)
                          else s(R.string.deploy_status_no_vuln),
                deploy = deploy?.copy(
                    vulnLabel = if (probe.ok) label else null,
                    vulnVerified = probe.ok))
        }
    }

    private suspend fun acceptPatchedEfi(f: File, label: String) {
        val isPe = withContext(Dispatchers.IO) {
            try {
                val head = ByteArray(2)
                val n = f.inputStream().use { it.read(head) }
                n == 2 && head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()
            } catch (e: Exception) {
                false
            }
        }
        if (!isPe) {
            update { copy(message = s(R.string.deploy_err_not_pe)) }
            return
        }
        deployCurrentFile = f
        deployCurrentIsEfi = true
        deployPrepared = null
        update { copy(deploy = deploy?.copy(currentLabel = label)) }
    }

    fun onFilePicked(kind: FileRequest.Kind, uri: Uri?) = viewModelScope.launch {
        update { copy(requestFile = null) }
        if (uri == null || _ui.value.busy) return@launch
        update { copy(busy = true) }
        val name = when (kind) {
            FileRequest.Kind.ABL_CURRENT -> "deploy_current.img"
            FileRequest.Kind.ABL_VULN -> "deploy_vuln.abl"
            FileRequest.Kind.PATCHED_EFI -> "deploy_boot.efi"
            FileRequest.Kind.EFI -> "staged.efi"
            FileRequest.Kind.INIT_BOOT_IMAGE -> "image-init-${java.util.UUID.randomUUID()}.img"
            FileRequest.Kind.VENDOR_BOOT_IMAGE -> "image-vendor-${java.util.UUID.randomUUID()}.img"
        }
        val label = withContext(Dispatchers.IO) { displayName(uri) } ?: name
        val f = try {
            val limit = when (kind) {
                FileRequest.Kind.INIT_BOOT_IMAGE -> 64L * 1024 * 1024
                FileRequest.Kind.VENDOR_BOOT_IMAGE -> 256L * 1024 * 1024
                else -> Long.MAX_VALUE
            }
            copyUri(uri, name, limit)
        } catch (e: Exception) {
            val detail = s(R.string.err_copy_failed, label, e.message ?: "")
            log(detail)
            update { copy(busy = false, error = true, message = detail) }
            return@launch
        }
        try {
            when (kind) {
                FileRequest.Kind.ABL_CURRENT -> acceptCurrentAbl(f, label)
                FileRequest.Kind.ABL_VULN -> checkVulnAbl(f, label)
                FileRequest.Kind.PATCHED_EFI -> acceptPatchedEfi(f, label)
                FileRequest.Kind.EFI -> { _staged.value = f }
                FileRequest.Kind.INIT_BOOT_IMAGE, FileRequest.Kind.VENDOR_BOOT_IMAGE -> {
                    val initImage = kind == FileRequest.Kind.INIT_BOOT_IMAGE
                    val valid = withContext(Dispatchers.IO) {
                        val magic = ByteArray(8)
                        f.inputStream().use { it.read(magic) } == magic.size &&
                            magic.contentEquals((if (initImage) "ANDROID!" else "VNDRBOOT").toByteArray(Charsets.US_ASCII)) &&
                            f.length() >= 4096L && f.length() <= (if (initImage) 64L else 256L) * 1024 * 1024
                    }
                    if (!valid) {
                        f.delete()
                        update { copy(error = true, message = s(R.string.invalid_patch_image, if (initImage) "init_boot" else "vendor_boot")) }
                        return@launch
                    }
                    if (initImage) {
                        customInitFile?.delete()
                        customInitFile = f
                        update { copy(customFirstStage = true, customInitLabel = label, error = false, message = s(R.string.image_imported, label)) }
                    } else {
                        customVendorFile?.delete()
                        customVendorFile = f
                        update { copy(customVendorBoot = true, customVendorLabel = label, error = false, message = s(R.string.image_imported, label)) }
                    }
                }
            }
        } catch (e: Exception) {
            val detail = s(R.string.err_copy_failed, label, e.message.orEmpty())
            log(detail)
            update { copy(error = true, message = detail) }
        } finally {
            update { copy(busy = false) }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        androidx.documentfile.provider.DocumentFile
            .fromSingleUri(getApplication(), uri)?.name
    } catch (e: Exception) {
        null
    }

    private suspend fun copyUri(uri: Uri, name: String, limit: Long = Long.MAX_VALUE): File =
        withContext(Dispatchers.IO) {
            val out = File(nativeDir, name)
            try {
                getApplication<Application>().contentResolver.openInputStream(uri).use { input ->
                    checkNotNull(input) { s(R.string.image_export_failed) }
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copied += count
                            check(copied <= limit) { s(R.string.image_too_large) }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                out
            } catch (e: Exception) {
                out.delete()
                throw e
            }
        }

    fun requestDeploy() {
        val state = _ui.value
        if (state.busy || !state.rootGranted) return
        val paths = s(if (device.platform == Platform.HAWI) R.string.install_path_hawi else R.string.install_path_canoe)
        val patches = listOfNotNull(if (state.firstStage) s(R.string.patch_first_stage) else null, if (state.vendorBoot) s(R.string.patch_vendor_boot) else null).joinToString("、")
        update { copy(prompt = Prompt(s(R.string.full_install_title),
            s(R.string.full_install_confirm, Slot.label(state.info["slot"]), paths, patches.ifEmpty { s(R.string.none_selected) }),
            s(R.string.deploy_install), s(R.string.btn_cancel), onConfirm = { runDeploy() })) }
    }

    private fun deployFail(msg: String) = fail(msg)

    private suspend fun runDeploy() = operate { runDeployBody() }

    private suspend fun runDeployBody() {
        val ui = _ui.value.deploy ?: return
        val current = deployCurrentFile ?: run {
            update { copy(message = s(R.string.deploy_need_current)) }
            return
        }
        if (ui.slotVulnerable == null) {
            update { copy(message = s(if (device.platform == Platform.HAWI) R.string.deploy_probing_hawi else R.string.deploy_probing)) }
            return
        }
        if (ui.slotVulnerable == false &&
            (deployVulnFile == null || ui.vulnVerified != true)) {
            update { copy(message = s(R.string.deploy_need_vuln)) }
            return
        }

        update { copy(message = s(R.string.deploy_busy)) }

        if (!deployCurrentIsEfi) {
            val archived = device.archiveLoaderInput(current)
            logStep(archived)
            if (!archived.ok) { fail(archived.message); return }
        }

        val bootEfi = if (deployCurrentIsEfi) current else {
            val prepared = deployPrepared
            if (prepared != null) prepared else {
                val p = device.patchAbl(current)
                logOutput(p.output)
                p.file
            }
        }
        if (bootEfi == null) { deployFail(s(R.string.deploy_err_patch)); return }


        val options = _ui.value
        val target = device.currentSlot()
        if (options.firstStage && !step(R.string.stage_first) { device.patchPartitions(true, false, target) }) return
        if (options.vendorBoot && !step(R.string.stage_vendor) { device.patchPartitions(false, true, target) }) return
        if (!step(if (device.platform == Platform.HAWI) R.string.stage_qmcs else R.string.stage_bds) {
                device.flashBds(File(nativeDir, SystemEfi.BDS.asset)) }) return
        if (!step(R.string.stage_loader) { device.installBootEfi(bootEfi) }) return
        if (!step(R.string.stage_config) {
                val initialized = device.initializeContainer(containerBytes)
                logStep(initialized)
                if (initialized.ok) syncSystemEntries() else initialized
            }) return
        if (device.platform == Platform.HAWI && !step(R.string.stage_entry) { device.prepareEntry() }) return
        if (device.platform == Platform.CANOE && ui.slotVulnerable == false) {
            val candidate = deployVulnFile!!
            val probe = device.probeGbl(candidate)
            logStep(probe)
            if (!probe.ok) { deployFail(s(R.string.deploy_err_no_vuln)); return }
            if (!step(R.string.stage_abl) { device.flashVulnAbl(candidate) }) return
        }
        if (operationFailed) return
        val lines = device.readEntries().orEmpty()
        update {
            copy(phase = Phase.READY, busy = false, message = s(if (device.platform == Platform.CANOE && ui.efispClean) R.string.fresh_canoe_done else R.string.deploy_done),
                entries = BootEntry.fromLines(lines),
                deploy = deploy?.copy(done = true))
        }

    }

    fun requestAddEntry() = update {
        copy(requestFile = FileRequest(FileRequest.Kind.EFI, "*/*"))
    }

    fun cancelAdd() { _staged.value = null }

    fun onAddDialog(name: String, fileName: String, args: String) =
        viewModelScope.launch {
            val f = _staged.value ?: return@launch
            _staged.value = null
            val safe = sanitizeFileName(fileName) ?: return@launch
            val (d, p) = device.persistAddress() ?: run {
                fail(s(R.string.err_no_persist_addr)); return@launch
            }
            update {
                copy(entries = entries + BootEntry(
                    id = BootEntry.newId(), name = name.trim(),
                    address = "($d,$p)", path = "\\efisp\\$safe",
                    args = args.trim(), stagedFile = f.absolutePath),
                    message = s(R.string.msg_staged))
            }
        }

    private fun sanitizeFileName(fileName: String): String? {
        val safe = fileName.trim()
        if (safe.isBlank()) { log(s(R.string.err_empty)); return null }
        if (!safe.endsWith(".efi", true)) { log(s(R.string.err_not_efi)); return null }
        if (safe.any { it !in 'a'..'z' && it !in 'A'..'Z' && it != '.' && it != '_' }) {
            log(s(R.string.err_name_chars)); return null
        }
        if (safe.startsWith('.') || safe.length <= 4 ||
            safe.substring(0, safe.length - 4).isBlank()) {
            log(s(R.string.err_name_chars)); return null
        }
        return safe
    }

    fun startEdit(index: Int) = update {
        if (index in entries.indices) copy(editing = entries[index]) else this
    }

    fun cancelEdit() = update { copy(editing = null) }

    fun onEditDialog(name: String, fileName: String, args: String) {
        val e = _ui.value.editing ?: return
        val safe = if (e.isSystem) null else sanitizeFileName(fileName)
        val renamed = safe != null && safe != e.fileName &&
            e.stagedFile == null && e.path.startsWith("\\efisp\\", true)
        if (renamed) {
            pendingRenames = pendingRenames + (e.fileName to safe!!)
        }
        update {
            copy(editing = null, entries = entries.map {
                if (it.id != e.id) it else {
                    var entry = it.copy(name = name.trim())

                    if (!it.isSystem) {
                        entry = entry.copy(args = args.trim())
                    }
                    if (safe != null && safe != e.fileName) {
                        entry = entry.copy(path = "\\efisp\\$safe")
                    }
                    entry
                }
            }, message = s(R.string.msg_staged))
        }
    }

    fun moveEntry(from: Int, to: Int) {
        if (from == to) return
        val list = _ui.value.entries.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        update { copy(entries = list, message = s(R.string.msg_order)) }
    }

    fun indexOfEntry(id: Long): Int =
        _ui.value.entries.indexOfFirst { it.id == id }

    fun removeEntry(index: Int) = viewModelScope.launch {
        val list = _ui.value.entries.toMutableList()
        if (index !in list.indices) return@launch
        val e = list.removeAt(index)
        if (e.isSystem) {
            update { copy(message = s(R.string.msg_system_protected)) }
            return@launch
        }
        val name = e.fileName
        val onEfisp = e.path.startsWith("\\efisp\\", true) && e.stagedFile == null
        if (onEfisp) {
            pendingDeletes = pendingDeletes + name
            update { copy(entries = list, message = s(R.string.msg_removed_file)) }
        } else {
            update { copy(entries = list, message = s(R.string.msg_removed_kept)) }
        }
    }

    fun save() = viewModelScope.launch {
        operate {
            if (!step(R.string.stage_config) {
                val list = _ui.value.entries
                val staged = mutableMapOf<String, File>()
                for (entry in list) {
                    val source = entry.stagedFile ?: continue
                    staged[entry.fileName] = File(source)
                }
                for ((name, source) in staged) {
                    if (!device.writeRootFile(source, "${Device.EFISP_DIR}/$name")) return@step Device.Step(false, s(R.string.err_file_write, name))
                }
                for (name in pendingDeletes) {
                    if (!device.removeFile("${Device.EFISP_DIR}/$name")) return@step Device.Step(false, s(R.string.err_file_write, name))
                }
                for ((old, new) in pendingRenames) {
                    if (!device.renameFile("${Device.EFISP_DIR}/$old", "${Device.EFISP_DIR}/$new")) return@step Device.Step(false, s(R.string.err_file_write, new))
                }
                val result = device.writeEntries(list.map { it.toLine() })
                if (!result.ok) return@step result
                pendingDeletes = emptyList()
                pendingRenames = emptyList()
                update { copy(entries = list.map { it.copy(stagedFile = null) }) }
                result
            }) return@operate
            update { copy(message = s(R.string.msg_saved)) }
        }
    }

    fun requestOtaUpdate() {
        val state = _ui.value
        if (state.busy || !state.rootGranted || !::device.isInitialized) return
        val target = Slot.fromSuffix(state.info["slot"])?.other ?: return
        val patches = listOfNotNull(if (state.firstStage) s(R.string.patch_first_stage) else null, if (state.vendorBoot) s(R.string.patch_vendor_boot) else null).joinToString("、")
        update { copy(prompt = Prompt(
            title = s(R.string.ota_title),
            body = s(if (device.platform == Platform.HAWI) R.string.ota_body_hawi else R.string.ota_body_canoe, target.label, patches.ifEmpty { s(R.string.none_selected) }),
            confirm = s(R.string.ota_run),
            dismiss = s(R.string.btn_cancel),
            onConfirm = { runOtaUpdate() })) }
    }

    private suspend fun runOtaUpdate() = operate { runOtaUpdateBody() }

    private suspend fun runOtaUpdateBody() {
        val prepared = stage(s(R.string.stage_ota_prepare)) { device.prepareOta(::logOutput) }
        val result = stage(s(if (device.platform == Platform.HAWI) R.string.stage_ota_hawi else R.string.stage_ota_canoe), { it.ok }) {
            device.commitOta(prepared.first, prepared.second, _ui.value.firstStage, _ui.value.vendorBoot).also {
                logStep(it)
                log(it.message)
            }
        }
        if (!result.ok) { fail(result.message); return }
        if (!step(R.string.stage_config) { syncSystemEntries() }) return
        sysUpdatePending = false
        val entries = BootEntry.fromLines(device.readEntries().orEmpty())
        update { copy(message = result.message, entries = entries) }
    }

    fun openSettings() { if (!_ui.value.busy) update { copy(screen = Screen.SETTINGS) } }
    fun backToMain() = update { copy(screen = Screen.MAIN) }
    fun backToSettings() = update { copy(screen = Screen.SETTINGS) }

    fun back() {
        if (_ui.value.busy) return
        when (_ui.value.screen) {
            Screen.MAIN -> {}
            Screen.SETTINGS -> backToMain()
            Screen.ENTRIES -> backToMain()
            Screen.LOGS -> backToSettings()
        }
    }

    fun openLogs() = update { copy(screen = Screen.LOGS) }

    fun clearLog() = viewModelScope.launch {
        withContext(Dispatchers.IO) { synchronized(logFile) { logFile.writeText("") } }
        update { copy(log = emptyList()) }
    }

    fun dismissPrompt() = viewModelScope.launch {
        val p = _ui.value.prompt ?: return@launch
        update { copy(prompt = null) }
        p.onDismiss?.invoke()
    }

    fun confirmPrompt() = viewModelScope.launch {
        val p = _ui.value.prompt ?: return@launch
        update { copy(prompt = null) }
        p.onConfirm()
    }

    fun setFirstStage(enabled: Boolean) = update { copy(firstStage = enabled) }
    fun setPatchOther(enabled: Boolean) = update { copy(patchOther = enabled) }
    fun setPreview(enabled: Boolean) = update { copy(preview = enabled) }
    fun setVendorBoot(enabled: Boolean) = update { copy(vendorBoot = enabled && info["vendor_boot_supported"] == "1") }
    fun setImageFirstStage(enabled: Boolean) = update { copy(imageFirstStage = enabled) }
    fun setImageVendorBoot(enabled: Boolean) = update { copy(imageVendorBoot = enabled && info["vendor_boot_supported"] == "1") }
    fun setCustomFirstStage(enabled: Boolean) = update { copy(customFirstStage = enabled) }
    fun setCustomVendorBoot(enabled: Boolean) = update { copy(customVendorBoot = enabled && info["vendor_boot_supported"] == "1") }
    fun pickCustomImage(initImage: Boolean) {
        val state = _ui.value
        if (state.busy || state.phase != Phase.READY || (!initImage && state.info["vendor_boot_supported"] != "1")) return
        update { copy(requestFile = FileRequest(if (initImage) FileRequest.Kind.INIT_BOOT_IMAGE else FileRequest.Kind.VENDOR_BOOT_IMAGE, "*/*")) }
    }
    fun clearCustomImage(initImage: Boolean) {
        if (_ui.value.busy) return
        if (initImage) {
            customInitFile?.delete()
            customInitFile = null
            update { copy(customInitLabel = null) }
        } else {
            customVendorFile?.delete()
            customVendorFile = null
            update { copy(customVendorLabel = null) }
        }
    }
    fun setBackupImages(enabled: Boolean) {
        if (_ui.value.busy) return
        preferences.edit().putBoolean("backup_images", enabled).apply()
        update { copy(backupImages = enabled) }
    }

    private fun targetSlot(state: UiState): String {
        val current = Slot.fromSuffix(state.info["slot"]) ?: error(s(R.string.err_no_slot))
        return (if (state.patchOther) current.other else current).suffix
    }

    fun requestImportEntries() = viewModelScope.launch {
        if (_ui.value.busy || !::device.isInitialized) return@launch
        operate {
            if (!step(R.string.stage_config) {
                    val initialized = device.initializeContainer(containerBytes)
                    logStep(initialized)
                    if (initialized.ok) syncSystemEntries() else initialized
                }) return@operate
            if (!operationFailed) update { copy(message = s(R.string.entries_import_done)) }
        }
    }

    fun requestUpdateComponents() {
        if (_ui.value.busy || !_ui.value.rootGranted) return
        update { copy(prompt = Prompt(s(R.string.sys_update_title), s(if (device.platform == Platform.HAWI) R.string.components_confirm_hawi else R.string.components_confirm_canoe),
            s(R.string.sys_update_btn), s(R.string.btn_cancel), onConfirm = { runSystemUpdate() })) }
    }

    fun requestRepairEntry() {
        if (_ui.value.busy || !::device.isInitialized || device.platform != Platform.HAWI) return
        update { copy(prompt = Prompt(s(R.string.stage_entry), s(R.string.entry_confirm),
            s(R.string.btn_ok), s(R.string.btn_cancel), onConfirm = {
                operate { if (!step(R.string.stage_entry) { device.prepareEntry() }) return@operate }
            })) }
    }

    fun requestPatchPartitions() {
        val current = _ui.value
        if (current.busy || current.phase != Phase.READY || (!current.imageFirstStage && !current.imageVendorBoot)) return
        val patches = listOfNotNull(
            if (current.imageFirstStage) s(R.string.patch_first_stage) else null,
            if (current.imageVendorBoot) s(R.string.patch_vendor_boot) else null).joinToString("\n")
        update { copy(prompt = Prompt(title = s(R.string.partition_tools), body = s(if (current.preview) R.string.preview_confirm else R.string.patch_target_confirm, Slot.label(targetSlot(current)), patches),
            confirm = s(R.string.btn_ok), dismiss = s(R.string.btn_cancel), onConfirm = {
                operate {
                    val requests = listOfNotNull(
                        if (current.imageFirstStage) true to R.string.stage_first else null,
                        if (current.imageVendorBoot) false to R.string.stage_vendor else null)
                    val messages = mutableListOf<String>()
                    for ((initImage, title) in requests) {
                        val result = stage(s(title), { it.ok }) {
                            device.patchPartitions(initImage, !initImage, targetSlot(current), current.preview).also {
                            logStep(it)
                            log(it.message)
                            }
                        }
                        if (!result.ok) { fail(result.message); return@operate }
                        messages += result.message
                    }
                    update { copy(message = messages.distinct().joinToString("\n")) }
                }
            })) }
    }

    fun requestPatchImages() {
        val current = _ui.value
        if (current.busy || current.phase != Phase.READY || (!current.customFirstStage && !current.customVendorBoot)) return
        val initInput = customInitFile?.takeIf { current.customFirstStage }
        val vendorInput = customVendorFile?.takeIf { current.customVendorBoot }
        if ((current.customFirstStage && initInput?.isFile != true) || (current.customVendorBoot && vendorInput?.isFile != true)) {
            update { copy(error = true, message = s(R.string.custom_images_missing)) }
            return
        }
        val patches = listOfNotNull(
            if (initInput != null) s(R.string.patch_first_stage) + ": " + current.customInitLabel else null,
            if (vendorInput != null) s(R.string.patch_vendor_boot) + ": " + current.customVendorLabel else null).joinToString("\n")
        update { copy(prompt = Prompt(title = s(R.string.custom_images_title), body = s(R.string.custom_images_confirm, patches),
            confirm = s(R.string.patch_and_save), dismiss = s(R.string.btn_cancel), onConfirm = {
                operate(backupImages = false) {
                    val result = stage(s(R.string.stage_custom_images), { it.ok }) {
                        device.patchImages(initInput, vendorInput).also {
                            logStep(it)
                            log(it.message)
                        }
                    }
                    if (!result.ok) fail(result.message) else update { copy(message = result.message) }
                }
            })) }
    }
}
