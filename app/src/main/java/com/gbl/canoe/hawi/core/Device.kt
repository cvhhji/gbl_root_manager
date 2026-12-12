package com.gbl.canoe.hawi.core

import android.content.Context
import com.gbl.canoe.hawi.R
import com.gbl.canoe.hawi.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File






class Device(private val shell: RootShell, private val nativeDir: File,
             private val context: Context,
             private val appUid: Int = android.os.Process.myUid(),
             val platform: Platform, private val runtimeDir: String) {

    private val MNT = File(context.filesDir, "runtime/config").absolutePath
    private val CONFIG_ENTRIES = "$MNT/CONFIG/ENTRIES.CFG"
    private val INIT_MARKER = "$MNT/CONFIG/INITIALIZED"
    private var originalOutput: File? = null
    private var originalsExported = false

    private fun s(id: Int): String = AppLanguage.context(context).getString(id)
    private fun s(id: Int, vararg args: Any): String = AppLanguage.context(context).getString(id, *args)

    companion object {
        const val BY_NAME = "/dev/block/by-name"
        const val PERSIST_MNT = "/mnt/vendor/persist"
        const val EFISP_DIR = "$PERSIST_MNT/efisp"
        const val ENTRIES_PATH = "$PERSIST_MNT/ENTRIES.CFG"



        const val INIT_MARKER_VALUE = "zaomi-efi-manager-v1"

        const val BOOT_PATH = "\\efisp\\boot.efi"
        const val BOOT_BACKUP_PATH = "\\efisp\\boot_backup.efi"
    }

    data class Step(val ok: Boolean, val message: String,
                    val detail: String = "")


    data class PatchResult(val file: File?, val output: String)

    private suspend fun sh(script: String): RootShell.Result =
        withContext(Dispatchers.IO) { shell.run(script) }


    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    suspend fun beginOperation(backupImages: Boolean): Step = withContext(Dispatchers.IO) {
        originalOutput = if (backupImages) File(context.filesDir, "original-images-${java.util.UUID.randomUUID()}").apply {
            check(mkdir()) { s(R.string.backup_export_failed) }
        } else null
        originalsExported = false
        val r = shell.beginOperation("$runtimeDir/app_backend.sh", originalOutput?.absolutePath, appUid)
        if (!r.ok) { originalOutput?.deleteRecursively(); originalOutput = null }
        Step(r.ok, r.err, r.out)
    }

    suspend fun exportOriginalImages(): Step = withContext(Dispatchers.IO) {
        val images = originalOutput?.listFiles()?.filter { it.isFile && it.extension == "img" }.orEmpty()
        if (images.isEmpty()) return@withContext Step(true, "")
        try {
            val path = ImageExports(context).save(images, platform, category = "Backups")
            originalsExported = true
            Step(true, s(R.string.backup_saved, path))
        } catch (e: Exception) {
            Step(false, s(R.string.backup_export_failed), e.message.orEmpty())
        }
    }

    suspend fun archiveLoaderInput(input: File): Step = withContext(Dispatchers.IO) {
        val name = (if (platform == Platform.HAWI) "android_esp" else "abl") + currentSlot() + ".img"
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} archive-input ${q(input.absolutePath)} ${q(name)}")
        Step(r.ok, r.err, r.out)
    }

    suspend fun endOperation(commit: Boolean): Step = withContext(Dispatchers.IO) {
        val r = shell.endOperation(commit)
        if (r.ok || originalsExported) { originalOutput?.deleteRecursively(); originalOutput = null }
        Step(r.ok, r.err, r.out)
    }


    suspend fun removeFile(path: String): Boolean =
        sh("sh ${q("$runtimeDir/app_backend.sh")} remove ${q(path)}").ok

    suspend fun renameFile(old: String, new: String): Boolean =
        sh("sh ${q("$runtimeDir/app_backend.sh")} rename ${q(old)} ${q(new)}").ok

    private fun otaFailure(output: String): String = when {
        platform == Platform.CANOE && output.contains("Canoe OTA already processed") -> s(R.string.err_ota_duplicate_canoe)
        output.contains("OTA source changed") -> s(R.string.err_ota_source_changed)
        else -> s(if (platform == Platform.HAWI) R.string.err_ota_patch_hawi else R.string.err_ota_patch_canoe, output.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().take(240))
    }

    suspend fun prepareOta(report: (String) -> Unit): Pair<File, String> = withContext(Dispatchers.IO) {
        val out = File(nativeDir, "ota-prepared.efi")
        out.delete()
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} ota-prepare ${q(out.absolutePath)} $appUid")
        report(r.out + r.err)
        val hash = r.out.lines().lastOrNull { it.matches(Regex("[a-f0-9]{64}")) }
        check(r.ok) { otaFailure(r.out + r.err) }
        check(out.length() > 0 && hash != null) { s(R.string.err_ota_output) }
        out to hash
    }

    suspend fun commitOta(file: File, hash: String, firstStage: Boolean, vendorBoot: Boolean): Step = withContext(Dispatchers.IO) {
        val current = currentSlot()
        val target = when (current) { "_a" -> "_b"; "_b" -> "_a"; else -> return@withContext Step(false, s(R.string.err_no_slot)) }
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} ota-install ${q(file.absolutePath)} ${q(hash)} ${if (firstStage) 1 else 0} ${if (vendorBoot) 1 else 0}")
        Step(r.ok, if (r.ok) s(if (platform == Platform.HAWI) R.string.msg_ota_done_hawi else R.string.msg_ota_done_canoe, Slot.label(target)) else otaFailure(r.out + r.err), r.out + r.err)
    }

    suspend fun currentSlot(): String = withContext(Dispatchers.IO) {
        shell.run("getprop ro.boot.slot_suffix").out.trim()
    }


    suspend fun containerBytes(): Long? = withContext(Dispatchers.IO) {
        if (!persistMounted()) return@withContext null
        val result = shell.run("if [ -f $EFISP_DIR/settings.fat ]; then stat -c %s $EFISP_DIR/settings.fat; else echo 8388608; fi")
        result.out.trim().toLongOrNull()?.takeIf { result.ok && it in 1048576L..67108864L && it % 512L == 0L }
    }

    suspend fun persistMounted(): Boolean = withContext(Dispatchers.IO) {
        shell.run("grep -q ' $PERSIST_MNT ' /proc/mounts").ok
    }


    suspend fun efispHasMz(): Boolean = withContext(Dispatchers.IO) {
        if (platform == Platform.HAWI) shell.run("test -s /mnt/vendor/qmcs/EFI/Boot/bds.efi || test -s /mnt/vendor/qmcs/EFI/Boot/BootMenu.efi").ok
        else shell.run("dd if=$BY_NAME/efisp bs=2 count=1 2>/dev/null | grep -q MZ").ok
    }


    suspend fun currentAblFile(): File? = withContext(Dispatchers.IO) {
        val slot = currentSlot()
        if (slot !in listOf("_a", "_b")) return@withContext null
        val names = if (platform == Platform.HAWI) listOf("android_esp", "abl") else listOf("abl")
        names.firstOrNull { shell.run("test -b $BY_NAME/$it$slot").ok }?.let { File("$BY_NAME/$it$slot") }
    }







    suspend fun persistAddress(): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        if (!shell.run("test -s $EFISP_DIR/MENU.ID").ok) return@withContext null
        2147483646 to 0
    }






    suspend fun initialEntry(): String? {
        val (d, p) = persistAddress() ?: return null
        return SYSTEM_BOOT_ENTRIES.first().line("$d,$p")
    }






    suspend fun bootEfiExists(): Boolean = withContext(Dispatchers.IO) {
        shell.run("test -s $EFISP_DIR/boot.efi").ok
    }


    suspend fun bootBackupExists(): Boolean = withContext(Dispatchers.IO) {
        shell.run("test -s $EFISP_DIR/boot_backup.efi").ok
    }

    suspend fun mounted(): Boolean = withContext(Dispatchers.IO) {
        sh("sh ${q("$runtimeDir/app_backend.sh")} config-status").ok
    }


    suspend fun formatContainer(bytes: Long): Step = withContext(Dispatchers.IO) {
        if (bytes != 8388608L || !persistMounted()) return@withContext Step(false, s(R.string.err_container_not_aligned, bytes))
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} config-init")
        Step(r.ok, if (r.ok) s(R.string.msg_container_formatted, bytes / 1024 / 1024) else r.err, r.out + r.err)
    }


    suspend fun mountContainer(bytes: Long): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} config-mount $bytes")
        Step(r.ok, if (r.ok) s(R.string.msg_mounted_at, MNT) else r.err, r.out + r.err)
    }

    suspend fun readEntries(): List<String>? = withContext(Dispatchers.IO) {
        val r = shell.run("cat ${q(CONFIG_ENTRIES)} 2>/dev/null")
        if (!r.ok) null else r.out.lines().filter { it.isNotBlank() }
    }


    suspend fun writeEntries(lines: List<String>): Step = withContext(Dispatchers.IO) {
        val tmp = File(nativeDir, "ENTRIES.CFG")
        tmp.writeText(lines.joinToString("\n") + "\n")
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} put ${q(tmp.absolutePath)} ${q(CONFIG_ENTRIES)}")
        tmp.delete()
        Step(r.ok, if (r.ok) s(R.string.msg_saved_sync) else r.err, r.out)
    }


    suspend fun initialized(): Boolean = withContext(Dispatchers.IO) {
        shell.run("grep -q '$INIT_MARKER_VALUE' ${q(INIT_MARKER)} 2>/dev/null").ok
    }


    suspend fun markInitialized(): Step = withContext(Dispatchers.IO) {
        val tmp = File(nativeDir, "INITIALIZED").apply { writeText(INIT_MARKER_VALUE + "\n") }
        val r = sh("sh ${q("$runtimeDir/app_backend.sh")} put ${q(tmp.absolutePath)} ${q(INIT_MARKER)}")
        tmp.delete()
        Step(r.ok, if (r.ok) s(R.string.msg_marker_written) else r.err)
    }









    suspend fun readRootFile(path: String, into: File): File? =
        withContext(Dispatchers.IO) {
            val r = shell.run(
                "cat ${q(path)} > ${q(into.absolutePath)} && " +
                    "chown $appUid:$appUid ${q(into.absolutePath)} && " +
                    "chmod 0600 ${q(into.absolutePath)}")
            if (r.ok && into.length() > 0) into else null
        }


    suspend fun writeRootFile(from: File, path: String): Boolean =
        withContext(Dispatchers.IO) {
            shell.run("sh ${q("$runtimeDir/app_backend.sh")} put ${q(from.absolutePath)} ${q(path)}").ok
        }


    private suspend fun legacyEntries(): List<String> {
        val result = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        suspend fun importFile(path: String, prefix: String, depth: Int) {
            if (depth >= 8 || !seen.add(path.lowercase())) return
            val tmp = File(nativeDir, "legacy-entries-$depth")
            if (readRootFile(path, tmp) == null) return
            val lines = withContext(Dispatchers.IO) { tmp.readLines() }
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val submenu = line.startsWith('%')
                val name = line.substring(0, colon).removePrefix("%").removePrefix("$")
                val target = line.substring(colon + 1).trim().replace('\\', '/')
                if (target.split('/').any { it == ".." || it == "." } || ':' in target) continue
                val absolute = if (target.startsWith('/')) "$PERSIST_MNT$target" else "$EFISP_DIR/$target"
                val title = if (prefix.isBlank()) name else "$prefix\\$name"
                if (submenu) importFile(absolute, title, depth + 1)
                else if (absolute.startsWith("$EFISP_DIR/")) {
                    val efiPath = absolute.removePrefix(PERSIST_MNT).replace('/', '\\')
                    val entry = "$title:(2147483646,0)$efiPath"
                    if (BootEntry.parse(entry) != null) result.add(entry)
                }
            }
        }
        importFile("$EFISP_DIR/BOOTENTRIES", "", 0)
        val records = File(nativeDir, "legacy-records.bin")
        val read = sh("sh ${q("$runtimeDir/app_backend.sh")} legacy-records > ${q(records.absolutePath)} && chown $appUid:$appUid ${q(records.absolutePath)}")
        if (read.ok && records.length() == 3072L) {
            val bytes = withContext(Dispatchers.IO) { records.readBytes() }
            for (slot in listOf(2, 1)) {
                val value = String(bytes, slot * 1024, 1024, Charsets.US_ASCII).substringBefore('\u0000').trim()
                val fields = value.split('|')
                if (fields.size != 4 || fields[0] != "SFB1" || !fields[2].startsWith("\\efisp\\")) continue
                val entry = "${fields[3]}:(2147483646,0)${fields[2]}"
                if (BootEntry.parse(entry) == null) continue
                result.removeAll { BootEntry.parse(it)?.path.equals(fields[2], true) }
                if (slot == 1) result.add(0, entry) else result.add(entry)
            }
        }
        return BootEntry.fromLines(result).map { it.toLine() }.distinct()
    }

    suspend fun initializeContainer(bytes: Long): Step {
        if (!persistMounted()) return Step(false, s(R.string.err_persist_not_mounted, PERSIST_MNT))
        if (!mounted()) {
            val create = formatContainer(bytes)
            if (!create.ok) return create
            val mount = mountContainer(bytes)
            if (!mount.ok) return mount
        }
        val entry = initialEntry() ?: return Step(false, s(R.string.err_no_persist_addr))
        val existing = BootEntry.fromLines(readEntries().orEmpty()).map { it.toLine() }.toMutableList()
        for (line in legacyEntries()) {
            val candidate = BootEntry.parse(line) ?: continue
            if (existing.none { BootEntry.parse(it)?.targets(candidate.path) == true }) existing.add(line)
        }
        if (existing.isEmpty()) existing.add(entry)
        val written = writeEntries(existing)
        if (!written.ok) return written
        return markInitialized()
    }


    suspend fun flashBds(bds: File): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} update-components")
        Step(r.ok, if (r.ok) s(if (platform == Platform.HAWI) R.string.msg_qmcs_updated else R.string.msg_bds_flashed) else r.err, r.out + r.err)
    }








    suspend fun probeGbl(abl: File, verifyModel: Boolean = false): Step = withContext(Dispatchers.IO) {
        if (platform == Platform.HAWI) return@withContext Step(true, platform.repo)
        if (verifyModel) {
            val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} check-abl ${q(abl.absolutePath)}")
            val detail = r.out + r.err
            val message = if (r.ok) s(R.string.deploy_status_vuln)
                else if (detail.contains("ABL device model mismatch")) s(R.string.deploy_err_model)
                else s(R.string.deploy_status_no_vuln)
            return@withContext Step(r.ok, message, detail)
        }
        val result = patchAbl(abl)
        val vulnerable = result.file != null && !result.output.contains("Warning: Failed to patch ABL GBL")
        result.file?.delete()
        Step(vulnerable, if (vulnerable) s(R.string.msg_vuln_found) else s(R.string.msg_vuln_absent), result.output)
    }





    suspend fun patchAbl(abl: File): PatchResult = withContext(Dispatchers.IO) {
        val out = File.createTempFile("patched-", ".efi", nativeDir)
        out.delete()
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} patch-loader ${q(abl.absolutePath)} ${q(out.absolutePath)} $appUid")
        PatchResult(if (r.ok && out.length() > 0) out else null, r.out + r.err)
    }





    suspend fun installBootEfi(patched: File): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} install-loader ${q(patched.absolutePath)}")
        Step(r.ok, if (r.ok) s(R.string.msg_boot_efi_written) else r.err, r.out + r.err)
    }


    suspend fun flashVulnAbl(abl: File): Step = withContext(Dispatchers.IO) {
        if (platform != Platform.CANOE) return@withContext Step(false, s(R.string.unsupported_platform))
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} install-abl ${q(abl.absolutePath)}")
        Step(r.ok, if (r.ok) s(R.string.msg_vuln_abl_flashed, "abl${currentSlot()}") else r.err, r.out)
    }





















    suspend fun fetchRepoAbl(bundledOnly: Boolean = false): File? = withContext(Dispatchers.IO) {
        if (platform != Platform.CANOE) return@withContext null
        val out = File(nativeDir, "repo_abl.img")
        out.delete()
        val mode = if (bundledOnly) "bundled" else "auto"
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} fetch-abl ${q(out.absolutePath)} $appUid $mode")
        if (r.ok && out.length() > 0L) out else null
    }

    suspend fun prepareEntry(): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} prepare-entry")
        Step(r.ok, if (r.ok) s(R.string.entry_done) else r.err, r.out + r.err)
    }

    suspend fun patchPartitions(firstStage: Boolean, vendorBoot: Boolean, target: String, preview: Boolean = false): Step = withContext(Dispatchers.IO) {
        val output = if (preview) File(context.filesDir, "patched-images-${java.util.UUID.randomUUID()}").apply {
            check(mkdir()) { s(R.string.image_export_failed) }
        } else null
        try {
            val extra = " ${q(output?.absolutePath.orEmpty())} $appUid"
            val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} patch-partitions ${if (firstStage) 1 else 0} ${if (vendorBoot) 1 else 0} ${q(target)} ${if (preview) 1 else 0}$extra")
            if (!r.ok) return@withContext Step(false, if ((r.out + r.err).contains("vendor_boot patch is only available on OnePlus devices")) s(R.string.vendor_unsupported) else r.err, r.out + r.err)
            if (output == null) return@withContext Step(true, s(R.string.patch_done), r.out + r.err)
            val images = listOfNotNull(if (firstStage) File(output, "init_boot$target.img") else null, if (vendorBoot) File(output, "vendor_boot$target.img") else null)
            val destination = ImageExports(context).save(images, platform, target)
            Step(true, s(R.string.preview_done, destination), r.out + r.err + "\n${s(R.string.preview_done, destination)}")
        } catch (e: Exception) {
            Step(false, s(R.string.image_export_failed), e.message.orEmpty())
        } finally {
            output?.deleteRecursively()
        }
    }

    suspend fun patchImages(initInput: File?, vendorInput: File?): Step = withContext(Dispatchers.IO) {
        val output = File(context.filesDir, "patched-images-${java.util.UUID.randomUUID()}")
        try {
            check((initInput != null || vendorInput != null) && output.mkdir()) { s(R.string.image_export_failed) }
            val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} patch-images ${if (initInput != null) 1 else 0} ${if (vendorInput != null) 1 else 0} ${q(output.absolutePath)} $appUid ${q(initInput?.absolutePath.orEmpty())} ${q(vendorInput?.absolutePath.orEmpty())}")
            if (!r.ok) return@withContext Step(false, if ((r.out + r.err).contains("vendor_boot patch is only available on OnePlus devices")) s(R.string.vendor_unsupported) else r.err, r.out + r.err)
            val images = listOfNotNull(if (initInput != null) File(output, "init_boot.img") else null, if (vendorInput != null) File(output, "vendor_boot.img") else null)
            val destination = ImageExports(context).save(images, platform)
            Step(true, s(R.string.preview_done, destination), r.out + r.err + "\n${s(R.string.preview_done, destination)}")
        } catch (e: Exception) {
            Step(false, s(R.string.image_export_failed), e.message.orEmpty())
        } finally {
            output.deleteRecursively()
        }
    }
    suspend fun inspect(): Map<String, String> = withContext(Dispatchers.IO) {
        val result = shell.run("sh ${q("$runtimeDir/app_backend.sh")} inspect")
        check(result.ok) { result.err }
        result.out.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    }

}
