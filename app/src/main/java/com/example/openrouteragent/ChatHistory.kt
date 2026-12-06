package com.example.openrouteragent

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** A run of chats under one date heading in the history list. */
internal data class HistorySection(val label: String, val chats: List<SavedChat>)

/**
 * Chats whose title or first prompt holds every word of [query], in the order given. The list holds only the index
 * columns, so this stays quick with hundreds of chats.
 */
internal fun searchChats(chats: List<SavedChat>, query: String): List<SavedChat> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return chats
    return chats.filter { chat ->
        val text = (chat.title + "\n" + chat.firstPrompt).lowercase()
        words.all { it in text }
    }
}

/** Groups chats, newest first, under Today, Yesterday, Previous 7 days, then one heading per month. */
internal fun historySections(
    chats: List<SavedChat>, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<HistorySection> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val months = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
    val sections = LinkedHashMap<String, MutableList<SavedChat>>()
    for (chat in chats.sortedByDescending { it.updatedAt }) {
        val day = Instant.ofEpochMilli(chat.updatedAt).atZone(zone).toLocalDate()
        val label = when {
            !day.isBefore(today) -> "Today"
            day == today.minusDays(1) -> "Yesterday"
            day.isAfter(today.minusDays(8)) -> "Previous 7 days"
            else -> day.format(months).replaceFirstChar { it.titlecase(locale) }
        }
        sections.getOrPut(label) { mutableListOf() }.add(chat)
    }
    return sections.map { (label, list) -> HistorySection(label, list) }
}

/** The time beside a chat in the history: the clock time today, the weekday this week, else the date. */
internal fun historyTime(
    time: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val moment = Instant.ofEpochMilli(time).atZone(zone)
    val today: LocalDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day = moment.toLocalDate()
    return when {
        !day.isBefore(today) -> moment.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))
        day.isAfter(today.minusDays(7)) -> moment.format(DateTimeFormatter.ofPattern("EEE", locale))
        day.year == today.year -> moment.format(DateTimeFormatter.ofPattern("MMM d", locale))
        else -> moment.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale))
    }
}
