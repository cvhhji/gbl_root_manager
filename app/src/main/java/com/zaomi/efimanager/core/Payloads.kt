package com.zaomi.efimanager.core

import android.app.Application
import com.zaomi.efimanager.root.RootShell
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

object Payloads {
    private fun q(value: String) = "'" + value.replace("'", "'\\''") + "'"
    fun install(app: Application, shell: RootShell, platform: Platform, cache: File): String {
        check(shell.available())
        val prefix = "platforms/${platform.id}"
        val manifestBytes = app.assets.open("$prefix/manifest.json").use { it.readBytes() }
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        check(manifest.getString("platform") == platform.id)
        val files = manifest.getJSONArray("files")
        val digest = MessageDigest.getInstance("SHA-256").digest(manifestBytes).joinToString("") { "%02x".format(it) }
        val stage = File(cache, "payload-${platform.id}-$digest").apply { mkdirs() }
        val sums = StringBuilder()
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("path")
            check(name.matches(Regex("[A-Za-z0-9_./-]+")) && name.split('/').none { it == ".." || it.isEmpty() })
            val data = app.assets.open("$prefix/$name").use { it.readBytes() }
            val actual = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            check(actual == item.getString("sha256"))
            File(stage, name).apply { parentFile!!.mkdirs(); writeBytes(data) }
            sums.append(actual).append("  ").append(name).append('\n')
            if (name == "BDS.efi" || name.endsWith(".efi")) {
                File(cache, "components/$name").apply { parentFile!!.mkdirs(); writeBytes(data) }
                if (name in listOf("BDS.efi", "secure_fastboot.efi")) File(cache, name).writeBytes(data)
            }
        }
        File(stage, "SHA256SUMS").writeText(sums.toString())
        val root = "/data/adb/efi-manager/payloads/${platform.id}/$digest"
        val script = "umask 077; mkdir -p ${q(root)} && cp -R ${q(stage.absolutePath)}/. ${q(root)}/ && " +
            "chown -R 0:0 ${q(root)} && chmod 0700 ${q(root)} && chmod 0755 ${q(root)}/bin/* && " +
            "chcon -R u:object_r:system_file:s0 ${q(root)}/bin && cd ${q(root)} && sha256sum -c SHA256SUMS && sh app_backend.sh platform-check"
        val result = shell.run(script)
        check(result.ok) { result.err.ifBlank { result.out } }
        return root
    }
}
