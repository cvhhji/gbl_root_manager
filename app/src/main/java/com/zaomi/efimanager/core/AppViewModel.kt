package com.zaomi.efimanager.core

import android.app.Application
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zaomi.efimanager.R
import com.zaomi.efimanager.root.RootShell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate


enum class Phase { LOADING, NO_ROOT, READY, ERROR }


enum class Screen { MAIN, SETTINGS, FASTBOOT, PAIRING, DEPLOY, LOGS }

data class Prompt(val title: String, val body: String, val confirm: String,
                  val dismiss: String? = null,
                  val onConfirm: suspend () -> Unit,
                  val onDismiss: (suspend () -> Unit)? = null)


enum class SbState { DISABLED, ENABLED, DEGRADED }


data class SignRequest(val digestInfo: ByteArray, val fileName: String)


data class AuthCert(val fileName: String, val cn: String, val fingerprint: String)


data class PairingUi(
    val address: String = "",
    val code: String = "",
    val status: String = "",
    val done: Boolean = false,
)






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
    val authCerts: List<AuthCert> = emptyList(),
    val pairing: PairingUi? = null,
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
            throw e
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
                val result = device.endOperation(!operationFailed)
                operationActive = false
                operationGuard.set(false)
                if (!result.ok) fail(result.message)
                update { copy(busy = false) }
            }
            refreshSbState()
        }
    }

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private val _staged = MutableStateFlow<File?>(null)
    val staged: StateFlow<File?> = _staged

    private companion object {
        const val PAIR_PORT = 37021
        const val PAIR_ACCEPT_TIMEOUT_MS = 120_000
        const val PAIR_READ_TIMEOUT_MS = 30_000
        const val PAIR_LINE_MAX = 65_536
        const val PAIR_CERT_MAX = 16_384
    }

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

    private fun log(msg: String) = update { copy(log = (log + msg).takeLast(200)) }


    private fun logOutput(output: String) {
        if (output.isBlank()) return
        for (line in output.lines()) {
            if (line.isNotBlank()) log(line)
        }
    }

    private fun logStep(step: Device.Step) = logOutput(step.detail)

    private fun fail(msg: String) = update {
        operationFailed = true
        copy(phase = Phase.ERROR, message = msg, busy = false, log = log + msg)
    }

    fun start() {
        if (::shell.isInitialized && _ui.value.phase != Phase.LOADING) return
        val app = getApplication<Application>()
        shell = RootShell()
        nativeDir = File(app.filesDir, "bin").apply { mkdirs() }
        viewModelScope.launch { boot(app) }
    }

    private suspend fun installAssets(context: Application) = withContext(Dispatchers.IO) {
        val platform = Platform.detect(shell) ?: error(s(R.string.unsupported_platform))
        val runtime = Payloads.install(context, shell, platform, nativeDir)
        device = Device(shell, nativeDir, context.resources, platform = platform, runtimeDir = runtime)
        update { copy(platform = platform.repo) }
    }

    private suspend fun boot(context: Application) {
        update { copy(phase = Phase.LOADING, message = s(R.string.checking)) }
        if (!withContext(Dispatchers.IO) { shell.available() }) {
            update { copy(phase = Phase.NO_ROOT, message = s(R.string.need_root)) }
            return
        }
        try { installAssets(context) } catch (e: Exception) {
            fail(e.message ?: s(R.string.payload_invalid))
            return
        }
        log(s(R.string.log_root_ok))

        val bytes = device.containerBytes()
        if (bytes == null) {
            fail(s(R.string.err_efisp_bounds))
            return
        }
        containerBytes = bytes
        log(s(R.string.log_container_bytes, bytes))

        val mounted = device.mounted()
        var corrupt = false
        if (!mounted) {
            val m = device.mountContainer(bytes)
            if (!m.ok) {
                log(s(R.string.log_container_corrupt, m.message))
                corrupt = true
            } else {
                log(s(R.string.log_container_mounted))
            }
        } else {
            log(s(R.string.log_already_mounted))
        }




        if (!HardwareKey.hasSecureLockScreen(context) && device.bootCertExists()) {
            log(s(R.string.log_sb_forced_off))
        }

        if (!corrupt) {
            val lines = device.readEntries()
            if (device.initialized()) {
                if (lines != null) {
                    log(s(R.string.log_marker_skip))
                    showReadyOrUpdate(lines, s(R.string.ready_initialized))
                    return
                }
                log(s(R.string.log_marker_unreadable))
            } else {
                log(s(R.string.log_deploy_auto))
            }
        }


        openDeploy(false)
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
        for (name in listOf("secure_fastboot.efi", "efisp/tools/RebootTools.efi",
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
        var changed = false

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
        deployReturn = if (fromSettings) Screen.SETTINGS else Screen.MAIN
        deployCurrentFile = null
        deployCurrentIsEfi = false
        deployPrepared = null
        deployVulnFile = null
        update {
            copy(screen = Screen.DEPLOY, busy = true,
                deploy = DeployUi(), message = s(R.string.deploy_probing))
        }
        val clean = !device.efispHasMz()
        val abl = device.currentAblFile()
        val vuln = abl?.let {
            val probe = device.probeGbl(it)
            logStep(probe)
            probe.ok
        }
        update {
            copy(busy = device.platform == Platform.CANOE && vuln == false,
                message = when (vuln) {
                    null -> s(R.string.deploy_err_no_abl)
                    true -> s(R.string.deploy_slot_vuln)
                    false -> s(R.string.deploy_slot_clean)
                },
                deploy = deploy?.copy(efispClean = clean, slotVulnerable = vuln))
        }
        if (device.platform == Platform.CANOE && vuln == false) {
            val bundled = device.fetchRepoAbl(bundledOnly = true)
            if (bundled != null) {
                checkVulnAbl(bundled, s(R.string.deploy_bundled_label))
            } else {
                update { copy(busy = false) }
            }
        }
    }

    fun pickDeployCurrentAbl() = update {
        copy(requestFile = FileRequest(FileRequest.Kind.ABL_CURRENT, "*/*"))
    }

    fun pickDeployPatchedEfi() = update {
        copy(requestFile = FileRequest(FileRequest.Kind.PATCHED_EFI,
            "application/octet-stream"))
    }


    fun pickDeployVulnAbl() = update {
        copy(prompt = Prompt(
            title = s(R.string.confirm_model_title),
            body = s(R.string.confirm_model_body),
            confirm = s(R.string.confirm_pick),
            dismiss = s(R.string.btn_cancel),
            onConfirm = {
                update {
                    copy(requestFile = FileRequest(FileRequest.Kind.ABL_VULN, "*/*"))
                }
            }))
    }


    fun usePartitionCurrent() = viewModelScope.launch {
        val source = device.currentAblFile() ?: return@launch
        if (device.platform == Platform.HAWI) { acceptCurrentAbl(source, s(R.string.deploy_from_partition)); return@launch }
        update { copy(prompt = Prompt(title = s(R.string.stock_source_title),
            body = s(R.string.stock_source_body), confirm = s(R.string.btn_ok), dismiss = s(R.string.btn_cancel),
            onConfirm = { acceptCurrentAbl(source, s(R.string.deploy_from_partition)) })) }
    }


    fun downloadVulnAbl() = viewModelScope.launch {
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
            FileRequest.Kind.ABL_CURRENT -> "deploy_current.abl"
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


    fun requestDeploy() = viewModelScope.launch { if (!_ui.value.busy) runDeploy() }

    private fun deployFail(msg: String) = update {
        operationFailed = true
        copy(busy = false, message = msg, log = (log + msg).takeLast(200))
    }

    private suspend fun runDeploy() = operate { runDeployBody() }

    private suspend fun runDeployBody() {
        val ui = _ui.value.deploy ?: return
        if (ui.done) return
        val current = deployCurrentFile ?: run {
            update { copy(message = s(R.string.deploy_need_current)) }
            return
        }
        if (ui.slotVulnerable == null) {
            update { copy(message = s(R.string.deploy_probing)) }
            return
        }
        if (ui.slotVulnerable == false &&
            (deployVulnFile == null || ui.vulnVerified != true)) {
            update { copy(message = s(R.string.deploy_need_vuln)) }
            return
        }

        update { copy(busy = true, message = s(R.string.deploy_busy)) }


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




        val bds = device.flashBds(File(nativeDir, SystemEfi.BDS.asset))
        log(bds.message)
        if (!bds.ok) { deployFail(bds.message); return }



        val entries = device.readEntries()
        if (entries.isNullOrEmpty()) {
            val r = device.initializeContainer(containerBytes)
            log(r.message)
            if (!r.ok) { deployFail(r.message); return }
        } else {
            log(s(R.string.log_container_kept))
        }


        val inst = device.installBootEfi(signedBoot)
        log(inst.message)
        if (!inst.ok) { deployFail(inst.message); return }


        if (!device.initialized()) {
            val m = device.markInitialized()
            log(m.message)
            if (!m.ok) { deployFail(m.message); return }
        }


        syncSystemEntries()

        if (device.platform == Platform.HAWI) {
            val entry = device.prepareEntry()
            logStep(entry)
            if (!entry.ok) { deployFail(entry.message); return }
        }


        if (ui.slotVulnerable == false) {
            val vuln = deployVulnFile!!
            val probe = device.probeGbl(vuln)
            logStep(probe)
            if (!probe.ok) { deployFail(s(R.string.deploy_err_no_vuln)); return }
            val flash = device.flashVulnAbl(vuln)
            log(flash.message)
            if (!flash.ok) { deployFail(flash.message); return }
        }




        if (operationFailed) return

        val lines = device.readEntries().orEmpty()
        update {
            copy(phase = Phase.READY, busy = false, message = s(R.string.deploy_done),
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


    fun requestOtaUpdate() = update {
        copy(prompt = Prompt(
            title = s(R.string.ota_title),
            body = s(R.string.ota_body),
            confirm = s(R.string.ota_run),
            dismiss = s(R.string.btn_cancel),
            onConfirm = { runOtaUpdate() }))
    }

    private suspend fun runOtaUpdate() = operate { runOtaUpdateBody() }

    private suspend fun runOtaUpdateBody() {
        val prepared = device.prepareOta() ?: run { fail(s(R.string.deploy_err_patch)); return }
        val signed = signedSource(prepared.first)
        if (signed == null || !prepareComponents()) { fail(s(R.string.sb_msg_aborted)); return }
        val result = device.commitOta(signed, prepared.second)
        logStep(result)
        if (!result.ok) { fail(result.message); return }
        syncSystemEntries()
        if (operationFailed) return
        sysUpdatePending = false
        val entries = device.readEntries().orEmpty().mapNotNull { BootEntry.parse(it) }
        update { copy(message = result.message, entries = entries) }
    }



    fun openSettings() { if (_ui.value.phase == Phase.READY && !_ui.value.busy) update { copy(screen = Screen.SETTINGS) } }
    fun backToMain() = update { copy(screen = Screen.MAIN) }
    fun backToSettings() = update { copy(screen = Screen.SETTINGS) }

    fun back() {
        if (_ui.value.busy) return
        when (_ui.value.screen) {
            Screen.MAIN -> {}
            Screen.SETTINGS -> backToMain()
            Screen.FASTBOOT -> backToSettings()
            Screen.PAIRING -> cancelPairing()
            Screen.DEPLOY -> update {
                copy(screen = deployReturn, deploy = null, busy = false)
            }
            Screen.LOGS -> backToSettings()
        }
    }

    fun openLogs() = update { copy(screen = Screen.LOGS) }

    fun clearLog() = update { copy(log = emptyList()) }

    fun openSecureFastboot() = viewModelScope.launch {
        update { copy(screen = Screen.FASTBOOT, authCerts = emptyList()) }
        loadAuthCerts()
    }



    private class PairException(val resId: Int) : Exception()

    private var pairJob: Job? = null
    @Volatile private var pairServer: ServerSocket? = null

    private fun pairStatus(text: String) = update {
        copy(pairing = pairing?.copy(status = text))
    }

    private suspend fun loadAuthCerts() {
        val certs = mutableListOf<AuthCert>()
        for (name in device.listAuthCertFiles()) {
            val local = File(nativeDir, "auth_list.cer")
            val got = device.readAuthCert(name, local)
            val der = got?.let { withContext(Dispatchers.IO) { it.readBytes() } }
            val cert = der?.let { parseCert(it) }
            certs.add(AuthCert(name, cert?.let { cnOf(it) } ?: name,
                               der?.let { fingerprint(it) } ?: ""))
        }
        update { copy(authCerts = certs) }
    }

    fun deleteAuthCert(name: String) = viewModelScope.launch {
        operate {
            val r = device.deleteAuthCert(name)
            if (!r.ok) fail(r.message) else update { copy(message = r.message) }
        }
        loadAuthCerts()
    }


    fun startPairing() {
        if (pairJob?.isActive == true) return
        val code = (100000 + SecureRandom().nextInt(900000)).toString()
        val ip = localIpv4()
        update {
            copy(screen = Screen.PAIRING,
                 pairing = PairingUi(
                     address = if (ip == null) s(R.string.pair_no_ip)
                               else "$ip:$PAIR_PORT",
                     code = code,
                     status = if (ip == null) s(R.string.pair_no_ip)
                              else s(R.string.pair_waiting)))
        }
        if (ip == null) return
        pairJob = viewModelScope.launch(Dispatchers.IO) { runPairing(code) }
    }

    fun cancelPairing() {
        pairJob?.cancel()
        pairJob = null
        try { pairServer?.close() } catch (_: Exception) {}
        pairServer = null
        update { copy(screen = Screen.FASTBOOT, pairing = null) }


        viewModelScope.launch { loadAuthCerts() }
    }


    fun finishPairing() = cancelPairing()

    override fun onCleared() {
        pairJob?.cancel()
        try { pairServer?.close() } catch (_: Exception) {}
        pairServer = null
        super.onCleared()
    }

    private suspend fun runPairing(code: String) {
        var server: ServerSocket? = null
        var client: Socket? = null
        try {
            server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(PAIR_PORT))
            server.soTimeout = PAIR_ACCEPT_TIMEOUT_MS
            pairServer = server
            client = server.accept()
            client.soTimeout = PAIR_READ_TIMEOUT_MS
            pairStatus(s(R.string.pair_connected))
            pairExchange(client, code)
        } catch (e: PairException) {
            pairStatus(s(R.string.pair_failed, s(e.resId)))
        } catch (e: Exception) {
            if (pairJob?.isActive == true) {
                pairStatus(s(R.string.pair_failed,
                    e.message ?: e.javaClass.simpleName))
            }
        } finally {
            try { client?.close() } catch (_: Exception) {}
            try { server?.close() } catch (_: Exception) {}
            pairServer = null
        }
    }











    private suspend fun pairExchange(sock: Socket, code: String) {
        val input = BufferedInputStream(sock.getInputStream())
        val output = sock.getOutputStream()

        fun send(line: String) {
            output.write((line + "\n").toByteArray())
            output.flush()
        }
        fun fail(resId: Int, wire: String): Nothing {
            send(wire)
            throw PairException(resId)
        }

        val hello = readPairLine(input) ?: fail(R.string.pair_err_protocol, "ERR protocol")
        if (!hello.startsWith("PAIR ")) fail(R.string.pair_err_protocol, "ERR protocol")
        if (hello.substring(5) != code) fail(R.string.pair_err_code, "ERR code")
        send("OK")

        val certLine = readPairLine(input) ?: fail(R.string.pair_err_protocol, "ERR protocol")
        if (!certLine.startsWith("CERT ")) fail(R.string.pair_err_protocol, "ERR protocol")
        val der = decodeB64(certLine.substring(5))
            ?: fail(R.string.pair_err_cert, "ERR cert")
        if (der.isEmpty() || der.size > PAIR_CERT_MAX) {
            fail(R.string.pair_err_cert, "ERR cert")
        }
        val cert = parseCert(der) ?: fail(R.string.pair_err_cert, "ERR cert")
        if (cert.publicKey.algorithm != "RSA") fail(R.string.pair_err_key, "ERR key")
        val cn = cnOf(cert)

        val nonce = ByteArray(32)
        SecureRandom().nextBytes(nonce)
        send("CHALLENGE " + encodeB64(nonce))

        val sigLine = readPairLine(input) ?: fail(R.string.pair_err_protocol, "ERR protocol")
        if (!sigLine.startsWith("SIG ")) fail(R.string.pair_err_protocol, "ERR protocol")
        val sig = decodeB64(sigLine.substring(4)) ?: fail(R.string.pair_err_sig, "ERR sig")
        val verified = try {
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(cert.publicKey)
            verifier.update(nonce)
            verifier.verify(sig)
        } catch (e: Exception) {
            false
        }
        if (!verified) fail(R.string.pair_err_sig, "ERR sig")

        var stored = false
        operate {
            val installed = device.installAuthCert(der, sanitizeCertName(cn))
            stored = installed.ok
            if (!stored) operationFailed = true
        }
        if (!stored) {
            send("ERR store")
            throw PairException(R.string.pair_err_store)
        }
        send("DONE " + fingerprint(der))
        log(s(R.string.log_paired, cn))
        update { copy(pairing = pairing?.copy(done = true,
            status = s(R.string.pair_success, cn))) }
    }

    private fun readPairLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < PAIR_LINE_MAX) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return null
    }

    private fun encodeB64(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP)

    private fun decodeB64(text: String): ByteArray? = try {
        Base64.decode(text, Base64.DEFAULT)
    } catch (e: Exception) {
        null
    }

    private fun parseCert(der: ByteArray): X509Certificate? = try {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate
    } catch (e: Exception) {
        null
    }


    private fun cnOf(cert: X509Certificate): String {
        val dn = cert.subjectX500Principal.name
        var at = 0
        while (at < dn.length) {
            val idx = dn.indexOf("CN=", at)
            if (idx < 0) break
            if (idx == 0 || dn[idx - 1] == ',' || dn[idx - 1] == '+') {
                val sb = StringBuilder()
                var i = idx + 3
                while (i < dn.length && dn[i] != ',' && dn[i] != '+') {
                    if (dn[i] == '\\' && i + 1 < dn.length) {
                        sb.append(dn[i + 1])
                        i += 2
                    } else {
                        sb.append(dn[i])
                        i++
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
            at = idx + 3
        }
        return "computer"
    }

    private fun fingerprint(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der)
            .joinToString("") { "%02X".format(it) }


    private fun sanitizeCertName(cn: String): String {
        val sb = StringBuilder()
        for (c in cn) {
            sb.append(if (c.isLetterOrDigit() || c == '@' || c == '.' ||
                          c == '_' || c == '-') c else '_')
        }
        var name = sb.toString().trim('_', '.')
        if (name.isEmpty()) name = "computer"
        if (name.length > 64) name = name.substring(0, 64)
        return "$name.cer"
    }


    private fun localIpv4(): String? {
        var fallback: String? = null
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    val v4 = addr as? Inet4Address ?: continue
                    val ip = v4.hostAddress ?: continue
                    if (nif.name.startsWith("wlan")) return ip
                    if (fallback == null) fallback = ip
                }
            }
        } catch (_: Exception) {
        }
        return fallback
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
    fun setVendorBoot(enabled: Boolean) = update { copy(vendorBoot = enabled) }

    fun requestPatchPartitions() {
        val current = _ui.value
        if (current.busy || current.phase != Phase.READY || (!current.firstStage && !current.vendorBoot)) return
        update { copy(prompt = Prompt(title = s(R.string.patch_title), body = s(R.string.patch_confirm),
            confirm = s(R.string.btn_ok), dismiss = s(R.string.btn_cancel), onConfirm = {
                operate {
                    val result = device.patchPartitions(current.firstStage, current.vendorBoot)
                    logStep(result)
                    if (!result.ok) fail(result.message) else update { copy(message = result.message) }
                }
            })) }
    }
}
