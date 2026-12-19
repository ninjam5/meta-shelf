package dev.questshelf.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "?"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val pattern = if (value >= 100 || unit == 0) "%.0f %s" else "%.1f %s"
    return String.format(Locale.US, pattern, value, units[unit])
}

fun formatSpeed(bytesPerSecond: Long): String =
    if (bytesPerSecond <= 0) "" else formatBytes(bytesPerSecond) + "/s"

fun formatEta(remainingBytes: Long, bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0 || remainingBytes <= 0) return ""
    val seconds = remainingBytes / bytesPerSecond
    return when {
        seconds >= 3600 -> "${seconds / 3600} h ${(seconds % 3600) / 60} min left"
        seconds >= 60 -> "${seconds / 60} min left"
        else -> "$seconds s left"
    }
}

/**
 * When [epochMillis] was, seen from [now]: "just now", "20 min ago", "today at 09:05", or
 * "18 Dec 2026 at 22:00".
 */
fun formatWhen(epochMillis: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val ago = now - epochMillis
    val time = Instant.ofEpochMilli(epochMillis).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when {
        ago < 60_000 -> "just now"
        ago < 60 * 60_000 -> "${ago / 60_000} min ago"
        time.toLocalDate() == today -> "today at ${DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(time)}"
        else -> DateTimeFormatter.ofPattern("d MMM yyyy 'at' HH:mm", Locale.US).format(time)
    }
}

/** A day as "19 Dec 2026", for [epochMillis] in [zone]. */
fun formatDate(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US).format(Instant.ofEpochMilli(epochMillis).atZone(zone))
