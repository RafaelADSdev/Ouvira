package app.ouvira

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal enum class FamilyMode(val title: String, val description: String) {
    REVIEW("Revisão assistida", "Faixas sem decisão ficam pendentes para o responsável."),
    BLOCK_UNKNOWN("Bloqueio por padrão", "Só permite faixas autorizadas pelo responsável."),
    ALLOW_UNKNOWN("Permissão por padrão", "Faixas sem classificação podem conter material explícito."),
    CHILD_LIBRARY("Biblioteca infantil independente", "Mostra apenas a seleção feita pelo responsável.")
}

internal enum class FamilyDecision { ALLOW, BLOCK }

internal data class FamilyWindow(val start: Int, val end: Int) {
    init {
        require(start in 0..1439 && end in 0..1439 && start != end)
    }

    fun contains(minute: Int): Boolean = if (start < end) minute in start until end
        else minute >= start || minute < end

    fun label(): String = "${familyTime(start)}–${familyTime(end)}" +
        if (end < start) " do dia seguinte" else ""
}

internal data class FamilyRules(
    val enabled: Boolean = false,
    val mode: FamilyMode = FamilyMode.BLOCK_UNKNOWN,
    val assistance: Boolean = false,
    val volume: Int = 100,
    val windows: List<FamilyWindow> = emptyList(),
    val decisions: Map<String, FamilyDecision> = emptyMap(),
    val damaged: Boolean = false
) {
    init {
        require(volume in 0..100 && windows.size <= FAMILY_MAX_WINDOWS)
    }

    val isProtected: Boolean get() = enabled || damaged
    val volumeLimit: Float get() = when {
        damaged -> 0f
        enabled -> volume / 100f
        else -> 1f
    }

    fun matchesTime(minute: Int): Boolean = windows.isEmpty() || windows.any { it.contains(minute) }

    fun allows(id: String, minute: Int, sourceAllowed: Boolean): Boolean {
        if (!sourceAllowed || damaged) return false
        if (!enabled) return true
        if (!matchesTime(minute)) return false
        return when (decisions[id]) {
            FamilyDecision.ALLOW -> true
            FamilyDecision.BLOCK -> false
            null -> mode == FamilyMode.ALLOW_UNKNOWN
        }
    }

    fun decide(id: String, decision: FamilyDecision?): FamilyRules =
        copy(decisions = if (decision == null) decisions - id else decisions + (id to decision))
}

internal const val FAMILY_PRINCIPAL = "local"
internal const val FAMILY_MAX_WINDOWS = 16

internal fun familyMinute(now: Long, zone: ZoneId): Int {
    val time = Instant.ofEpochMilli(now).atZone(zone)
    return time.hour * 60 + time.minute
}

internal fun familyTime(minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

internal fun parseFamilyTime(text: String): Int? {
    val parts = text.trim().split(':')
    if (parts.size != 2 || parts[0].length !in 1..2 || parts[1].length != 2 ||
        parts.any { part -> part.any { it !in '0'..'9' } }) return null
    val hour = parts[0].toInt()
    val minute = parts[1].toInt()
    return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
}
