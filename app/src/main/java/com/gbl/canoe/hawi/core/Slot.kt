package com.gbl.canoe.hawi.core

enum class Slot(val suffix: String, val label: String) {
    A("_a", "A"), B("_b", "B");

    val other: Slot get() = if (this == A) B else A

    companion object {
        fun fromSuffix(value: String?): Slot? = entries.firstOrNull { it.suffix == value }
        fun label(value: String?): String = fromSuffix(value)?.label ?: "—"
    }
}
