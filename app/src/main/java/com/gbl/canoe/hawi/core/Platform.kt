package com.gbl.canoe.hawi.core

import com.gbl.canoe.hawi.root.RootShell

enum class Platform(val id: String, val repo: String, val displayName: String) {
    CANOE("canoe", "gbl_root_canoe", "Canoe"), HAWI("hawi", "gbl_root_hawi", "Hawi");
    companion object {
        fun detect(shell: RootShell): Platform? {
            val result = shell.run("getprop ro.soc.model; getprop ro.board.platform")
            if (!result.ok) return null
            val lines = result.out.lines()
            val soc = lines.firstOrNull().orEmpty().trim().uppercase().substringBefore('-')
            if (soc.isNotEmpty()) return when (soc) {
                "SM8845", "SM8850", "SM8850P" -> CANOE
                "SM8950", "SM8975" -> HAWI
                else -> null
            }
            return when (lines.getOrNull(1).orEmpty().trim().uppercase()) {
                "CANOE", "SM8845", "SM8850", "SM8850P" -> CANOE
                "HAWI", "SM8950", "SM8975" -> HAWI
                else -> null
            }
        }
    }
}
