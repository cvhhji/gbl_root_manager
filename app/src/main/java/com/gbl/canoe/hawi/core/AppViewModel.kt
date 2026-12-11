package com.gbl.canoe.hawi.core

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gbl.canoe.hawi.R
import com.gbl.canoe.hawi.root.RootShell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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

enum class SbState { DISABLED, ENABLED, DEGRADED }

data class SignRequest(val digestInfo: ByteArray, val fileName: String)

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
    val phase: Phase = Phase.LOADING,
    val message: String = "",
    val entries: List<BootEntry> = emptyList(),
    val busy: Boolean = false,
    val prompt: Prompt? = null,
    val requestFile: FileRequest? = null,
    val editing: BootEntry? = null,
    val screen: Screen = Screen.MAIN,
    val sbState: SbState = SbState.DISABLED,
    val deploy: DeployUi? = null,
    val signRequest: SignRequest? = null,
    val log: List<String> = emptyList(),
)

data class FileRequest(val kind: Kind, val mime: String) {
    enum class Kind { ABL_CURRENT, ABL_VULN, PATCHED_EFI, EFI }
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val operationGuard = AtomicBoolean(false)
    @Volatile private var operationActive = false
    private var operationFailed = false

    private suspend fun operate(block: suspend () -> Unit) {
        if (!operationGuard.compareAndSet(false, true)) return
        operationActive = true
        val lock = try { device.beginOperation() } catch (e: Exception) {
            operationActive = false
            operationGuard.set(false)
            fail(e.message ?: s(R.string.payload_invalid))
            return
        }
        if (!lock.ok) { operationActive = false; operationGuard.set(false); fail(lock.message); return }
        operationFailed = false
        update { copy(busy = true) }
        try {
            block()
        } catch (e: Exception) {
            operationFailed = true
            fail(e.message ?: s(R.string.payload_invalid))
        } finally {
            withContext(NonCancellable) {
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
            refreshSbState()
        }
    }

    private val preferences = app.getSharedPreferences("appearance", 0)
    private val _ui = MutableStateFlow(UiState(
        appearance = preferences.getString("mode", "system") ?: "system",
        accent = preferences.getString("accent", "blue") ?: "blue"))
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
        if (::shell.isInitialized && _ui.value.phase != Phase.LOADING) return
        val app = getApplication<Application>()
        shell = RootShell()
        nativeDir = File(app.filesDir, "bin").apply { mkdirs() }
        viewModelScope.launch { boot(app) }
    }

    private suspend fun installAssets(context: Application) = withContext(Dispatchers.IO) {
        val platform = sessionPlatform ?: (Platform.detect(shell) ?: error(s(R.string.unsupported_platform))).also {
            sessionPlatform = it
            preferences.edit().putString("platform", it.id).apply()
        }
        val runtime = Payloads.install(context, shell, platform, nativeDir)
        device = Device(shell, nativeDir, context.resources, platform = platform, runtimeDir = runtime)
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
                    val entries = device.readEntries().orEmpty().mapNotNull { BootEntry.parse(it) }
                    update { copy(entries = entries) }
                } else log(mount.message)
            }
            update { copy(phase = Phase.READY, message = s(R.string.management_ready)) }
            openDeploy(false)
            refreshSbState()
        } catch (e: Exception) { fail(e.message ?: s(R.string.payload_invalid)) }
    }

    private suspend fun refreshInfo() {
        val info = device.inspect()
        update { copy(info = info) }
    }

    fun refresh() = viewModelScope.launch {
        if (_ui.value.busy) return@launch
        if (!::device.isInitialized) { boot(getApplication()); return@launch }
        try { refreshInfo(); refreshSbState() } catch (e: Exception) { fail(e.message.orEmpty()) }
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

    private suspend fun step(title: Int, action: suspend () -> Device.Step): Boolean {
        val label = s(title)
        update { copy(message = label, stages = stages + OperationStage(label, StageState.RUNNING)) }
        log(label)
        val result = action()
        logStep(result)
        log(result.message)
        update { copy(stages = stages.dropLast(1) + OperationStage(label, if (result.ok) StageState.DONE else StageState.FAILED)) }
        if (!result.ok) deployFail(result.message)
        return result.ok
    }

    private fun showReady(lines: List<String>, message: String) {
        update {
            copy(phase = Phase.READY, busy = false, message = message,
                 entries = lines.mapNotNull { BootEntry.parse(it) })
        }
        refreshSbState()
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

    private suspend fun signedSource(file: File, force: Boolean = false): File? {
        if (!force && !device.bootCertExists()) return file
        val cert = HardwareKey.certDer() ?: return null
        if (device.bootCertExists()) {
            val installed = File(nativeDir, "installed-cert.der")
            if (device.readRootFile(Device.BOOT_CERT, installed) == null ||
                !withContext(Dispatchers.IO) { installed.readBytes().contentEquals(cert) }) return null
        }
        val blob = withContext(Dispatchers.IO) { file.readBytes() }
        if (withContext(Dispatchers.IO) { PeSigner.isTrustedSignature(blob, cert) }) return file
        val (stripped, canonical) = withContext(Dispatchers.IO) { PeSigner.prepare(blob) }
        val digest = withContext(Dispatchers.IO) { PeSigner.digestInfo(PeSigner.canonicalHash(canonical)) }
        val signature = requestSignature(digest, file.name) ?: return null
        val signed = withContext(Dispatchers.IO) { PeSigner.assembleSigned(stripped, cert, signature) }
        if (!withContext(Dispatchers.IO) { PeSigner.isTrustedSignature(signed, cert) }) return null
        return withContext(Dispatchers.IO) {
            File(nativeDir, "signed-" + java.util.UUID.randomUUID() + ".efi").apply { writeBytes(signed) }
        }
    }

    private suspend fun prepareComponents(): Boolean {
        val stage = File(nativeDir, "component-stage").apply { mkdirs() }
        for (name in listOf("efisp/tools/RebootTools.efi",
                            "efisp/tools/BLTools.efi", "efisp/tools/ArbTools.efi")) {
            val input = File(nativeDir, "components/$name")
            val signed = signedSource(input) ?: return false
            withContext(Dispatchers.IO) {
                File(stage, name).apply { parentFile!!.mkdirs(); signed.copyTo(this, overwrite = true) }
            }
        }
        device.setComponents(stage)
        return true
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
                        PeSigner.canonicalHash(PeSigner.prepare(asset.readBytes()).second)
                            .contentEquals(
                                PeSigner.canonicalHash(
                                    PeSigner.prepare(local.readBytes()).second))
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
        if (!prepareComponents()) { fail(s(R.string.sb_msg_aborted)); return }
        val bds = device.flashBds(File(nativeDir, SystemEfi.BDS.asset))
        logStep(bds)
        if (!bds.ok) { fail(bds.message); return }
        syncSystemEntries()
        if (operationFailed) return
        sysUpdatePending = false
        val lines = device.readEntries().orEmpty()
        update { copy(entries = lines.mapNotNull { BootEntry.parse(it) }, message = s(R.string.sys_update_done)) }
    }

    private suspend fun syncSystemEntries() {
        val (d, p) = device.persistAddress() ?: error(s(R.string.err_no_persist_addr))
        val address = "$d,$p"
        val lines = device.readEntries() ?: error(s(R.string.payload_invalid))
        val entries = lines.mapNotNull { BootEntry.parse(it) }.toMutableList()
        var changed = lines != entries.map { it.toLine() }

        for (t in SYSTEM_BOOT_ENTRIES) {
            if (!systemTargetExists(t.target)) continue
            val want = t.line(address)
            val template = BootEntry.parse(want) ?: continue
            val matches = entries.indices.filter { entries[it].targets(t.target) }
            if (matches.isEmpty()) {
                entries.add(template)
                changed = true
                continue
            }
            val at = matches.first()
            if (entries[at].toLine() != want) {
                entries[at] = template.copy(id = entries[at].id)
                changed = true
            }
            for (i in matches.drop(1).sortedDescending()) {
                entries.removeAt(i)
                changed = true
            }
        }

        if (changed) {
            val w = device.writeEntries(entries.map { it.toLine() })
            log(w.message)
            if (!w.ok) { fail(w.message); return }
        }
        update { copy(entries = entries) }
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
            if (device.bootEfiExists()) {
                val installed = device.readRootFile("${Device.EFISP_DIR}/boot.efi", File(nativeDir, "installed-loader.efi"))
                if (installed != null) acceptPatchedEfi(installed, s(R.string.installed_loader))
            } else if (device.platform == Platform.HAWI && input != null) {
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
        if (device.platform == Platform.HAWI) { acceptCurrentAbl(source, s(R.string.deploy_from_partition)); return@launch }
        update { copy(prompt = Prompt(title = s(R.string.stock_source_title),
            body = s(R.string.stock_source_body), confirm = s(R.string.btn_ok), dismiss = s(R.string.btn_cancel),
            onConfirm = { acceptCurrentAbl(source, s(R.string.deploy_from_partition)) })) }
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
        if (uri == null) return@launch
        val name = when (kind) {
            FileRequest.Kind.ABL_CURRENT -> "deploy_current.img"
            FileRequest.Kind.ABL_VULN -> "deploy_vuln.abl"
            FileRequest.Kind.PATCHED_EFI -> "deploy_boot.efi"
            FileRequest.Kind.EFI -> "staged.efi"
        }
        val label = withContext(Dispatchers.IO) { displayName(uri) } ?: name
        val f = try {
            copyUri(uri, name)
        } catch (e: Exception) {
            log(s(R.string.err_copy_failed, name, e.message ?: ""))
            return@launch
        }
        when (kind) {
            FileRequest.Kind.ABL_CURRENT -> acceptCurrentAbl(f, label)
            FileRequest.Kind.ABL_VULN -> checkVulnAbl(f, label)
            FileRequest.Kind.PATCHED_EFI -> acceptPatchedEfi(f, label)
            FileRequest.Kind.EFI -> { _staged.value = f }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        androidx.documentfile.provider.DocumentFile
            .fromSingleUri(getApplication(), uri)?.name
    } catch (e: Exception) {
        null
    }

    private suspend fun copyUri(uri: Uri, name: String): File =
        withContext(Dispatchers.IO) {
            val out = File(nativeDir, name)
            getApplication<Application>().contentResolver.openInputStream(uri)!!
                .use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            out
        }

    fun requestDeploy() {
        val state = _ui.value
        if (state.busy || !state.rootGranted) return
        val paths = s(if (device.platform == Platform.HAWI) R.string.install_path_hawi else R.string.install_path_canoe)
        val patches = listOfNotNull(if (state.firstStage) "first-stage" else null, if (state.vendorBoot) "vendor_boot" else null).joinToString("、")
        update { copy(prompt = Prompt(s(R.string.full_install_title),
            s(R.string.full_install_confirm, state.info["slot"].orEmpty(), paths, patches.ifEmpty { s(R.string.none_selected) }),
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

        update { copy(busy = true, error = false, stages = emptyList(), message = s(R.string.deploy_busy)) }

        val bootEfi = if (deployCurrentIsEfi) current else {
            val prepared = deployPrepared
            if (prepared != null) prepared else {
                val p = device.patchAbl(current)
                logOutput(p.output)
                p.file
            }
        }
        if (bootEfi == null) { deployFail(s(R.string.deploy_err_patch)); return }

        val signedBoot = signedSource(bootEfi)
        if (signedBoot == null || !prepareComponents()) { deployFail(s(R.string.sb_msg_aborted)); return }

        val options = _ui.value
        val target = device.currentSlot()
        if (options.firstStage && !step(R.string.stage_first) { device.patchPartitions(true, false, target) }) return
        if (options.vendorBoot && !step(R.string.stage_vendor) { device.patchPartitions(false, true, target) }) return
        if (!step(if (device.platform == Platform.HAWI) R.string.stage_qmcs else R.string.stage_bds) {
                device.flashBds(File(nativeDir, SystemEfi.BDS.asset)) }) return
        if (!step(R.string.stage_loader) { device.installBootEfi(signedBoot) }) return
        if (!step(R.string.stage_config) { device.initializeContainer(containerBytes) }) return
        syncSystemEntries()
        if (operationFailed) return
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
                entries = lines.mapNotNull { BootEntry.parse(it) },
                deploy = deploy?.copy(done = true))
        }
        refreshSbState()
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
            val list = _ui.value.entries
            val staged = mutableMapOf<String, File>()
            for (entry in list) {
                val source = entry.stagedFile ?: continue
                staged[entry.fileName] = signedSource(File(source)) ?: run { fail(s(R.string.sb_msg_aborted)); return@operate }
            }
            for ((name, source) in staged) {
                if (!device.writeRootFile(source, "${Device.EFISP_DIR}/$name")) { fail(s(R.string.err_sb_write, name)); return@operate }
            }
            for (name in pendingDeletes) {
                if (!device.removeFile("${Device.EFISP_DIR}/$name")) { fail(s(R.string.err_sb_write, name)); return@operate }
            }
            for ((old, new) in pendingRenames) {
                if (!device.renameFile("${Device.EFISP_DIR}/$old", "${Device.EFISP_DIR}/$new")) { fail(s(R.string.err_sb_write, new)); return@operate }
            }
            val result = device.writeEntries(list.map { it.toLine() })
            if (!result.ok) { fail(result.message); return@operate }
            pendingDeletes = emptyList()
            pendingRenames = emptyList()
            update { copy(entries = list.map { it.copy(stagedFile = null) }, message = s(R.string.msg_saved)) }
        }
    }

    fun requestOtaUpdate() {
        val state = _ui.value
        if (state.busy || !state.rootGranted || !::device.isInitialized) return
        val target = when (state.info["slot"]) { "_a" -> "_b"; "_b" -> "_a"; else -> return }
        val patches = listOfNotNull(if (state.firstStage) "first-stage" else null, if (state.vendorBoot) "vendor_boot" else null).joinToString("、")
        update { copy(prompt = Prompt(
            title = s(R.string.ota_title),
            body = s(if (device.platform == Platform.HAWI) R.string.ota_body_hawi else R.string.ota_body_canoe, target, patches.ifEmpty { s(R.string.none_selected) }),
            confirm = s(R.string.ota_run),
            dismiss = s(R.string.btn_cancel),
            onConfirm = { runOtaUpdate() })) }
    }

    private suspend fun runOtaUpdate() = operate { runOtaUpdateBody() }

    private suspend fun runOtaUpdateBody() {
        val prepared = device.prepareOta(::logOutput)
        val signed = signedSource(prepared.first)
        if (signed == null || !prepareComponents()) { fail(s(R.string.sb_msg_aborted)); return }
        val result = device.commitOta(signed, prepared.second, _ui.value.firstStage, _ui.value.vendorBoot)
        logStep(result)
        if (!result.ok) { fail(result.message); return }
        syncSystemEntries()
        if (operationFailed) return
        sysUpdatePending = false
        val entries = device.readEntries().orEmpty().mapNotNull { BootEntry.parse(it) }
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

    private var signWaiter: CompletableDeferred<ByteArray?>? = null

    suspend fun requestSignature(digestInfo: ByteArray, fileName: String):
        ByteArray? {
        val def = CompletableDeferred<ByteArray?>()
        signWaiter = def
        update { copy(signRequest = SignRequest(digestInfo, fileName)) }
        return def.await()
    }

    fun onSignResult(signature: ByteArray?) {
        signWaiter?.complete(signature)
        signWaiter = null
        update { copy(signRequest = null) }
    }

    private suspend fun signFileFlow(path: String): Boolean {
        val local = File(nativeDir, "sb_work.efi")
        if (device.readRootFile(path, local) == null) return false
        val signed = signedSource(local, force = true) ?: return false
        return device.writeRootFile(signed, path)
    }

    fun refreshSbState() = viewModelScope.launch {
        if (operationActive) return@launch
        if (!device.bootCertExists()) {
            update { copy(sbState = SbState.DISABLED) }; return@launch
        }
        val trusted = HardwareKey.certDer()
        var ok = trusted != null
        for (path in device.listEfispEfiFiles()) {
            if (!ok) break
            val local = File(nativeDir, "sb_check.efi")
            val got = device.readRootFile(path, local)
            val signed = got != null && withContext(Dispatchers.IO) {
                try {
                    PeSigner.isTrustedSignature(local.readBytes(), trusted ?: return@withContext false)
                } catch (e: Exception) {
                    false
                }
            }
            if (!signed) ok = false
        }
        update { copy(sbState = if (ok) SbState.ENABLED else SbState.DEGRADED) }
    }

    fun requestEnableSecureBoot() = update {
        copy(prompt = Prompt(
            title = s(R.string.sb_enable_title),
            body = s(R.string.sb_enable_body),
            confirm = s(R.string.sb_enable_run),
            dismiss = s(R.string.btn_cancel),
            onConfirm = { enableSecureBoot() }))
    }

    private suspend fun enableSecureBoot() = operate { enableSecureBootBody() }

    private suspend fun enableSecureBootBody() {
        update { copy(busy = true, message = s(R.string.sb_busy)) }
        withContext(Dispatchers.IO) { HardwareKey.generate() }
        val ok = signAll()
        if (!ok) operationFailed = true
        update {
            copy(busy = false,
                message = if (ok) s(R.string.sb_msg_signed_ok)
                          else s(R.string.sb_msg_aborted))
        }
        refreshSbState()
    }

    fun requestDisableSecureBoot() = update {
        copy(prompt = Prompt(
            title = s(R.string.sb_disable_title),
            body = s(R.string.sb_disable_body),
            confirm = s(R.string.sb_disable_run),
            dismiss = s(R.string.btn_cancel),
            onConfirm = { disableSecureBoot() }))
    }

    private suspend fun disableSecureBoot() = operate { disableSecureBootBody() }

    private suspend fun disableSecureBootBody() {
        update { copy(busy = true, message = s(R.string.sb_busy)) }
        val rm = device.deleteBootCert()
        log(rm.message)
        if (!rm.ok && device.bootCertExists()) {
            fail(rm.message)
            return
        }
        update { copy(busy = false, message = s(R.string.sb_disable_done)) }
        refreshSbState()
    }

    private suspend fun signAll(): Boolean {
        if (!HardwareKey.exists()) return false
        update { copy(busy = true, message = s(R.string.sb_busy)) }
        val cert = HardwareKey.certDer()
        if (cert == null) {
            log(s(R.string.err_sb_nokey))
            update { copy(busy = false) }
            return false
        }
        val files = device.listEfispEfiFiles()
        if (files.isEmpty()) {
            log(s(R.string.err_sb_nofiles))
            update { copy(busy = false) }
            return false
        }
        var ok = true
        for (path in files) {
            if (!signFileFlow(path)) {
                log(s(R.string.err_sb_aborted))
                ok = false
                break
            }
        }
        if (ok) {
            val w = device.writeBootCert(cert)
            log(w.message)
            ok = w.ok
        }
        update { copy(busy = false) }
        refreshSbState()
        return ok
    }

    private suspend fun signIfEnabled(path: String) {
        if (!device.bootCertExists()) return
        update { copy(busy = true, message = s(R.string.sb_busy_sign)) }
        if (signFileFlow(path)) {
            update { copy(busy = false, message = s(R.string.sb_msg_signed_ok)) }
        } else {
            update { copy(busy = false, message = s(R.string.sb_msg_degraded)) }
        }
        refreshSbState()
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
    fun setVendorBoot(enabled: Boolean) = update { copy(vendorBoot = enabled) }

    private fun targetSlot(state: UiState): String {
        val current = state.info["slot"].orEmpty()
        return if (state.patchOther) (if (current == "_a") "_b" else "_a") else current
    }

    fun requestImportEntries() = viewModelScope.launch {
        if (_ui.value.busy || !::device.isInitialized) return@launch
        operate {
            if (!step(R.string.stage_config) { device.initializeContainer(containerBytes) }) return@operate
            syncSystemEntries()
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
        if (current.busy || current.phase != Phase.READY || (!current.firstStage && !current.vendorBoot)) return
        update { copy(prompt = Prompt(title = s(R.string.patch_title), body = s(if (current.preview) R.string.preview_confirm else R.string.patch_target_confirm, targetSlot(current)),
            confirm = s(R.string.btn_ok), dismiss = s(R.string.btn_cancel), onConfirm = {
                operate {
                    val result = device.patchPartitions(current.firstStage, current.vendorBoot, targetSlot(current), current.preview)
                    logStep(result)
                    if (!result.ok) fail(result.message) else update { copy(message = result.message) }
                }
            })) }
    }
}
