package com.gbl.canoe.hawi.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class ImageExports(private val context: Context) {
    fun save(images: List<File>, platform: Platform, slot: String? = null, category: String = "Patched"): String {
        require(images.isNotEmpty() && (slot == null || slot in listOf("_a", "_b")) && category in listOf("Patched", "Backups"))
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val path = "${Environment.DIRECTORY_DOWNLOADS}/GBLManager/${platform.displayName}/$category/$stamp${slot.orEmpty()}-${UUID.randomUUID().toString().take(8)}/"
        val resolver = context.contentResolver
        val pending = mutableListOf<Uri>()
        try {
            for (image in images) {
                check(image.isFile && image.length() > 0)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, image.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values))
                pending += uri
                checkNotNull(resolver.openOutputStream(uri, "w")).use { output ->
                    image.inputStream().use { input -> check(input.copyTo(output) == image.length()) }
                }
                val expected = image.inputStream().use(::digest)
                val actual = checkNotNull(resolver.openInputStream(uri)).use(::digest)
                check(expected.contentEquals(actual))
            }
            for (uri in pending) {
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            }
            return path
        } catch (e: Exception) {
            pending.forEach { runCatching { resolver.delete(it, null, null) } }
            throw e
        }
    }

    private fun digest(input: InputStream): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        return hash.digest()
    }
}
