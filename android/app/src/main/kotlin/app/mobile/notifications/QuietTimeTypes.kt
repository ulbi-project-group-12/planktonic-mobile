package app.mobile.notifications

import app.mobile.api.models.DndSetRequest
import app.mobile.api.models.WorkHoursSetRequest
import app.mobile.api.models.WorkHoursSetRequestWorkHours
import app.mobile.json.Nullable
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** How long "for 30 minutes" lasts: the api has no such preset, so the end is sent. */
private const val HALF_HOUR_SECONDS = 30 * 60L

/** One of the four "do not disturb" choices of the screen (UL-675). */
sealed interface DndChoice {
    data object HalfHour : DndChoice

    data object Hour : DndChoice

    data object Morning : DndChoice

    data class Until(val moment: Instant) : DndChoice

    /** [now] is the device's clock as the request is made; only a half hour is counted from it. */
    fun request(now: Instant): DndSetRequest = when (this) {
        HalfHour -> until(now.plusSeconds(HALF_HOUR_SECONDS))
        Hour -> DndSetRequest(DndSetRequest.Preset.HOUR)
        Morning -> DndSetRequest(DndSetRequest.Preset.MORNING)
        is Until -> until(moment)
    }

    private fun until(end: Instant) = DndSetRequest(DndSetRequest.Preset.UNTIL, OffsetDateTime.ofInstant(end, ZoneOffset.UTC))
}

/** The profile's zone; null when this device does not know the id. */
fun knownZone(id: String?): ZoneId? = try {
    id?.let(ZoneId::of)
} catch (_: DateTimeException) {
    null
}

/** The next 09:00 in [zone] after [asked], where the api ends "until morning". */
fun nextMorning(asked: Instant, zone: ZoneId): Instant {
    val day = asked.atZone(zone).toLocalDate()
    fun nine(date: LocalDate) = LocalDateTime.of(date, LocalTime.of(9, 0)).atZone(zone).toInstant()
    return nine(day).takeIf { it.isAfter(asked) } ?: nine(day.plusDays(1))
}

/** A wall time picked for [zone] as the moment it is. */
fun pickedMoment(date: LocalDate, hour: Int, minute: Int, zone: ZoneId): Instant =
    LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant()

private val TIME = Regex("([0-9]{2}):([0-9]{2})")

/** Minutes after midnight of `HH:mm` with ASCII digits, or null. */
fun minutesOf(text: String): Int? {
    val match = TIME.matchEntire(text) ?: return null
    val hours = match.groupValues[1].toInt()
    val minutes = match.groupValues[2].toInt()
    return if (hours <= 23 && minutes <= 59) hours * 60 + minutes else null
}

/** `HH:mm` as the api takes it, whatever digits the device's language writes. */
fun timeText(minutes: Int): String = String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)

/** Stored working hours: ISO weekdays (Monday is 1) and minutes after midnight in the profile zone. */
data class WorkHours(val days: Set<Int>, val start: Int, val end: Int) {
    companion object {
        /** A day outside 1…7 is dropped; a time that is not `HH:mm` makes the whole value unreadable (null). */
        fun read(days: List<Int>, start: String, end: String): WorkHours? {
            val from = minutesOf(start) ?: return null
            val to = minutesOf(end) ?: return null
            return WorkHours(days.filter { it in 1..7 }.toSet(), from, to)
        }
    }
}

/** The working-hours form. The hours stay in it while the switch is off, as on the web. */
data class WorkHoursForm(val enabled: Boolean, val days: Set<Int>, val start: Int, val end: Int) {
    /** What the server stores for this form: nothing while the switch is off. */
    val hours: WorkHours? get() = if (enabled) WorkHours(days, start, end) else null

    fun validate(): WorkHoursFailure? = when {
        !enabled -> null
        days.isEmpty() -> WorkHoursFailure.DAYS_REQUIRED
        end <= start -> WorkHoursFailure.END_BEFORE_START
        else -> null
    }

    /** Off is a literal `"workHours": null`: the key is required (UL-879's [Nullable]). */
    fun request(): WorkHoursSetRequest = WorkHoursSetRequest(
        Nullable(hours?.let { WorkHoursSetRequestWorkHours(it.days.sorted(), timeText(it.end), timeText(it.start)) }),
    )

    companion object {
        /** Null stored hours are "always allowed" behind the switch; the form starts at weekdays 9–18. */
        fun of(stored: WorkHours?) = WorkHoursForm(
            enabled = stored != null,
            days = stored?.days ?: setOf(1, 2, 3, 4, 5),
            start = stored?.start ?: (9 * 60),
            end = stored?.end ?: (18 * 60),
        )

        /** [stored] in the form; off changes only the switch, the days and times stay behind it. */
        fun keeping(stored: WorkHours?, current: WorkHoursForm) = stored?.let(::of) ?: current.copy(enabled = false)
    }
}

enum class QuietTimeProblem {
    OFFLINE,
    UNAVAILABLE,

    /** A 200 answer this version cannot read. */
    UNREADABLE,

    /** 403 or 404: nothing of that section shows until a later read succeeds. */
    GONE,
}

enum class DndFailure {
    UNTIL_IN_PAST,
    UNTIL_TOO_FAR,
    OFFLINE,

    /** No clear answer, and what is stored does not tell: the change may have been made. */
    UNCONFIRMED,
    GENERAL,
}

enum class WorkHoursFailure {
    DAYS_REQUIRED,
    END_BEFORE_START,
    DAYS_REPEATED,
    OFFLINE,

    /** No clear answer, and no read since: the hours may be stored. */
    UNCONFIRMED,
    GENERAL,
}
