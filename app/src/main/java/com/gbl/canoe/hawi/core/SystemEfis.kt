package com.gbl.canoe.hawi.core

import com.gbl.canoe.hawi.R











enum class SystemEfi(
    val asset: String,
    val destName: String?,
    val signable: Boolean,
    val labelRes: Int,
) {
    BDS("BDS.efi", null, false, R.string.sys_efi_bds),
    REBOOT_TOOLS("components/efisp/tools/RebootTools.efi", "tools/RebootTools.efi", true, R.string.sys_efi_reboot),
    BL_TOOLS("components/efisp/tools/BLTools.efi", "tools/BLTools.efi", true, R.string.sys_efi_bl),
    ARB_TOOLS("components/efisp/tools/ArbTools.efi", "tools/ArbTools.efi", true, R.string.sys_efi_arb),
}








data class SystemBootEntry(val template: String) {

    val target: String get() {
        val entry = requireNotNull(BootEntry.parse(template.format("0,0")))
        return entry.path
    }


    fun line(address: String): String = template.format(address)
}

val SYSTEM_BOOT_ENTRIES = listOf(
    SystemBootEntry(
        "Android:(%s)\\efisp\\boot.efi"),
    SystemBootEntry(
        "Android Backup:(%s)\\efisp\\boot_backup.efi"),
    SystemBootEntry("Android Tools\\Reboot Tools:(%s)\\efisp\\tools\\RebootTools.efi"),
    SystemBootEntry("Android Tools\\BL Tools:(%s)\\efisp\\tools\\BLTools.efi"),
    SystemBootEntry("Android Tools\\ARB Tools:(%s)\\efisp\\tools\\ArbTools.efi"),
)
