package com.zaomi.efimanager.core

import android.content.res.Resources
import com.zaomi.efimanager.R
import com.zaomi.efimanager.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File






class Device(private val shell: RootShell, private val nativeDir: File,
             private val res: Resources,
             private val appUid: Int = android.os.Process.myUid(),
             val platform: Platform, private val runtimeDir: String) {

    private fun s(id: Int): String = res.getString(id)
    private fun s(id: Int, vararg args: Any): String = res.getString(id, *args)

    companion object {
        const val BY_NAME = "/dev/block/by-name"
        const val PERSIST_MNT = "/mnt/vendor/persist"
        const val EFISP_DIR = "$PERSIST_MNT/efisp"
        const val ENTRIES_PATH = "$PERSIST_MNT/ENTRIES.CFG"
        const val MNT = "/data/adb/efi-manager/config"
        const val CONFIG_ENTRIES = "$MNT/CONFIG/ENTRIES.CFG"



        const val INIT_MARKER = "$MNT/CONFIG/INITIALIZED"
        const val INIT_MARKER_VALUE = "zaomi-efi-manager-v1"
        const val BOOT_CERT = "$MNT/BOOT_CERTS/BOOT.CER"
        const val AUTH_DIR = "$MNT/AUTH_CERTS"
        const val REPO_URL =
            "https://raw.githubusercontent.com/cvhhji/gbl_root_canoe/main/ablrepo"

        const val WRAPPER_NAME = "secure_fastboot.efi"
        const val WRAPPER_PATH = "\\efisp\\secure_fastboot.efi"
        const val BOOT_PATH = "\\efisp\\boot.efi"
        const val BOOT_BACKUP_PATH = "\\efisp\\boot_backup.efi"
    }

    data class Step(val ok: Boolean, val message: String,
                    val detail: String = "")


    data class PatchResult(val file: File?, val output: String)

    private suspend fun sh(script: String): RootShell.Result =
        withContext(Dispatchers.IO) { shell.run(script) }


    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    suspend fun beginOperation(): Step = withContext(Dispatchers.IO) {
        val r = shell.beginOperation("$runtimeDir/app_backend.sh")
        Step(r.ok, r.err, r.out)
    }

    suspend fun endOperation(commit: Boolean): Step = withContext(Dispatchers.IO) {
        val r = shell.endOperation(commit)
        Step(r.ok, r.err, r.out)
    }

    fun setComponents(directory: File?) { shell.setComponents(directory?.absolutePath) }

    suspend fun removeFile(path: String): Boolean =
        sh("sh ${q("$runtimeDir/app_backend.sh")} remove ${q(path)}").ok

    suspend fun renameFile(old: String, new: String): Boolean =
        sh("sh ${q("$runtimeDir/app_backend.sh")} rename ${q(old)} ${q(new)}").ok

    suspend fun prepareOta(): Pair<File, String>? = withContext(Dispatchers.IO) {
        val out = File(nativeDir, "ota-prepared.efi")
        out.delete()
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} ota-prepare ${q(out.absolutePath)} $appUid")
        val hash = r.out.lines().lastOrNull { it.matches(Regex("[a-f0-9]{64}")) }
        if (r.ok && out.length() > 0 && hash != null) out to hash else null
    }

    suspend fun commitOta(file: File, hash: String): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} ota-install ${q(file.absolutePath)} ${q(hash)}")
        Step(r.ok, if (r.ok) s(R.string.msg_ota_done, platform.repo) else r.err, r.out)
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






    suspend fun installEfispEfi(src: File, name: String, force: Boolean): Step =
        withContext(Dispatchers.IO) {
            if (!src.exists()) {
                return@withContext Step(false, s(R.string.err_sys_efi_asset, src.name))
            }
            if (!persistMounted()) {
                return@withContext Step(false,
                    s(R.string.err_persist_not_mounted, PERSIST_MNT))
            }
            val dst = "$EFISP_DIR/$name"
            if (!force && shell.run("test -s ${q(dst)}").ok) {
                return@withContext Step(true, s(R.string.msg_sys_efi_present, name))
            }
            val r = shell.run(
                "sh ${q("$runtimeDir/app_backend.sh")} put ${q(src.absolutePath)} ${q(dst)}")
            Step(r.ok, if (r.ok) s(R.string.msg_sys_efi_written, name) else r.err)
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
        Step(r.ok, if (r.ok) s(R.string.msg_container_formatted, bytes / 1024 / 1024) else r.err, r.out)
    }


    suspend fun mountContainer(bytes: Long): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} config-mount $bytes")
        Step(r.ok, if (r.ok) s(R.string.msg_mounted_at, MNT) else r.err, r.out)
    }

    suspend fun unmountContainer(): Unit = withContext(Dispatchers.IO) {
        shell.run("sh ${q("$runtimeDir/app_backend.sh")} config-unmount")
        Unit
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




    suspend fun bootCertExists(): Boolean = withContext(Dispatchers.IO) {
        shell.run("test -s $BOOT_CERT").ok
    }


    suspend fun writeBootCert(certDer: ByteArray): Step = withContext(Dispatchers.IO) {
        val tmp = File(nativeDir, "BOOT.CER")
        tmp.writeBytes(certDer)
        val r = shell.run(
            "sh ${q("$runtimeDir/app_backend.sh")} put ${q(tmp.absolutePath)} ${q(BOOT_CERT)}")
        tmp.delete()
        Step(r.ok, if (r.ok) s(R.string.msg_cert_written) else r.err)
    }


    suspend fun listAuthCertFiles(): List<String> = withContext(Dispatchers.IO) {
        val r = shell.run("ls -1 ${q(AUTH_DIR)} 2>/dev/null")
        if (r.ok) r.out.lines().filter { it.isNotBlank() } else emptyList()
    }


    suspend fun readAuthCert(name: String, into: File): File? =
        readRootFile("$AUTH_DIR/$name", into)


    suspend fun installAuthCert(der: ByteArray, name: String): Step =
        withContext(Dispatchers.IO) {
            val tmp = File(nativeDir, "AUTH.CER")
            tmp.writeBytes(der)
            val r = shell.run(
                "sh ${q("$runtimeDir/app_backend.sh")} put ${q(tmp.absolutePath)} ${q("$AUTH_DIR/$name")}")
            tmp.delete()
            Step(r.ok, if (r.ok) s(R.string.msg_auth_cert_written) else r.err)
        }

    suspend fun deleteAuthCert(name: String): Step = withContext(Dispatchers.IO) {
        val r = sh("sh ${q("$runtimeDir/app_backend.sh")} remove ${q("$AUTH_DIR/$name")}")
        Step(r.ok, if (r.ok) s(R.string.msg_auth_cert_removed) else r.err)
    }


    suspend fun listEfispEfiFiles(): List<String> = withContext(Dispatchers.IO) {
        val r = shell.run("find $EFISP_DIR -iname '*.efi' 2>/dev/null | sort")
        if (r.ok) r.out.lines().filter { it.isNotBlank() } else emptyList()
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
                val absolute = if (target.startsWith('/')) "$PERSIST_MNT$target" else path.substringBeforeLast('/') + "/" + target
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
        return result.distinct()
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
        if (readEntries().isNullOrEmpty()) {
            val legacy = legacyEntries()
            val written = writeEntries(if (legacy.isEmpty()) listOf(entry) else legacy)
            if (!written.ok) return written
        }
        return markInitialized()
    }


    suspend fun flashBds(bds: File): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} update-components")
        Step(r.ok, if (r.ok) s(R.string.msg_bds_flashed) else r.err, r.out)
    }








    suspend fun bdsMatches(bds: File): Boolean = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} components-match")
        r.ok
    }


    suspend fun probeGbl(abl: File): Step = withContext(Dispatchers.IO) {
        if (platform == Platform.HAWI) return@withContext Step(true, platform.repo)
        val result = patchAbl(abl)
        val vulnerable = result.file != null && !result.output.contains("Warning: Failed to patch ABL GBL")
        Step(vulnerable, if (vulnerable) s(R.string.msg_vuln_found) else s(R.string.msg_vuln_absent), result.output)
    }





    suspend fun patchAbl(abl: File): PatchResult = withContext(Dispatchers.IO) {
        val out = File(nativeDir, "patched.efi")
        out.delete()
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} patch-loader ${q(abl.absolutePath)} ${q(out.absolutePath)} $appUid")
        PatchResult(if (r.ok && out.length() > 0) out else null, r.out + r.err)
    }





    suspend fun installBootEfi(patched: File): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} install-loader ${q(patched.absolutePath)}")
        Step(r.ok, if (r.ok) s(R.string.msg_boot_efi_written) else r.err, r.out)
    }


    suspend fun deleteBootCert(): Step = withContext(Dispatchers.IO) {
        val r = sh("sh ${q("$runtimeDir/app_backend.sh")} remove ${q(BOOT_CERT)}")
        Step(r.ok, if (r.ok) s(R.string.msg_boot_cert_removed) else r.err)
    }


    suspend fun flashVulnAbl(abl: File): Step = withContext(Dispatchers.IO) {
        if (platform != Platform.CANOE) return@withContext Step(false, s(R.string.unsupported_platform))
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} install-abl ${q(abl.absolutePath)}")
        Step(r.ok, if (r.ok) s(R.string.msg_vuln_abl_flashed, platform.repo) else r.err, r.out)
    }





















    suspend fun fetchRepoAbl(): File? = withContext(Dispatchers.IO) {
        if (platform != Platform.CANOE) return@withContext null
        val product = shell.run("getprop ro.product.name").out.trim()
        if (product.isEmpty()) return@withContext null
        val out = File(nativeDir, "repo_abl.img")
        if (!product.matches(Regex("[A-Za-z0-9_.-]+"))) return@withContext null
        val checksum = File(nativeDir, "repo_abl.sha256")
        val url = "$REPO_URL/$product/abl.img"
        val r = shell.run(
            "wget -O ${q(out.absolutePath)} ${q(url)} 2>/dev/null || " +
                "curl -fL -o ${q(out.absolutePath)} ${q(url)} 2>/dev/null")
        if (!r.ok || out.length() == 0L) return@withContext null
        val check = shell.run("curl -fL -o ${q(checksum.absolutePath)} ${q("$REPO_URL/$product/abl.sha256")} 2>/dev/null || wget -O ${q(checksum.absolutePath)} ${q("$REPO_URL/$product/abl.sha256")} 2>/dev/null")
        val expected = if (check.ok) checksum.readText().trim().substringBefore(' ').lowercase() else ""
        val actual = java.security.MessageDigest.getInstance("SHA-256").digest(out.readBytes()).joinToString("") { "%02x".format(it) }
        if (expected.matches(Regex("[0-9a-f]{64}")) && expected == actual) out else null
    }

    suspend fun prepareEntry(): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} prepare-entry")
        Step(r.ok, if (r.ok) platform.repo else r.err, r.out)
    }

    suspend fun patchPartitions(firstStage: Boolean, vendorBoot: Boolean): Step = withContext(Dispatchers.IO) {
        val r = shell.run("sh ${q("$runtimeDir/app_backend.sh")} patch-partitions ${if (firstStage) 1 else 0} ${if (vendorBoot) 1 else 0}")
        Step(r.ok, if (r.ok) s(R.string.patch_done) else r.err, r.out)
    }
}
