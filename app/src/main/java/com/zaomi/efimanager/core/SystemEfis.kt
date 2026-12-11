package com.zaomi.efimanager.core

import com.zaomi.efimanager.R











enum class SystemEfi(
    val asset: String,
    val destName: String?,
    val signable: Boolean,
    val labelRes: Int,
) {
    BDS("BDS.efi", null, false, R.string.sys_efi_bds),
    FASTBOOT_WRAPPER("secure_fastboot.efi", Device.WRAPPER_NAME, true,
        R.string.sys_efi_wrapper),
}








data class SystemBootEntry(val template: String) {

    val target: String get() = template.substringAfterLast(' ')


    fun line(address: String): String = template.format(address)
}

val SYSTEM_BOOT_ENTRIES = listOf(
    SystemBootEntry(
        "Android:(%s)\\efisp\\secure_fastboot.efi \\efisp\\boot.efi"),
    SystemBootEntry(
        "Android Backup:(%s)\\efisp\\secure_fastboot.efi \\efisp\\boot_backup.efi"),
)
