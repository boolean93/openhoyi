package io.openhoyi.mobile

internal enum class SettingsCategory(val key: String, val sections: List<String>) {
    DEVICE("device", listOf("devices", "scale", "printer", "sync", "mcp")),
    MACHINE("machine", listOf("machine", "schedule")),
    BREWING("brewing", listOf("shortcuts", "recipe-dock", "chart", "stage-overlay", "feedback")),
    APPEARANCE("appearance", listOf("appearance")),
    AI("ai", listOf("ai")),
    MAINTENANCE("maintenance", listOf("maintenance", "about"));

    companion object {
        fun forSection(key: String): SettingsCategory? = entries.firstOrNull { key in it.sections }
        fun usesRail(usableWidthDp: Int): Boolean = usableWidthDp >= 800
    }
}
