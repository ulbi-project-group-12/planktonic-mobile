package app.mobile.ui.profile

import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.notifications.DndChoice
import app.mobile.notifications.DndFailure
import app.mobile.notifications.QuietTime
import app.mobile.notifications.QuietTimeProblem
import app.mobile.notifications.QuietTimeState
import app.mobile.notifications.WorkHoursFailure
import app.mobile.notifications.WorkHoursFormState
import app.mobile.notifications.pickedMoment
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How far ahead "do not disturb" may end (packages/contracts/src/dnd.ts). */
private val FARTHEST = Duration.ofDays(7)

/** The end as the web shows it: the time alone on the same day of the profile zone, else with the date. */
@Composable
internal fun dndEndText(end: Instant, zone: ZoneId, now: Instant = Instant.now()): String {
    val today = end.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()
    val time = if (DateFormat.is24HourFormat(LocalContext.current)) "Hm" else "hm"
    return formatted(if (today) time else "EEEdMMM$time").format(end.atZone(zone))
}

@Composable
private fun formatted(skeleton: String): DateTimeFormatter {
    val locale: Locale = LocalConfiguration.current.locales[0]
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
}

@Composable
internal fun DndSection(state: QuietTimeState, quietTime: QuietTime, zone: ZoneId, checkZone: ZoneId?) {
    // 0 is closed, 1 the date, 2 the time.
    var picking by rememberSaveable { mutableStateOf(0) }
    var pickedDay by rememberSaveable { mutableStateOf(0L) }
    val choose = { choice: DndChoice -> quietTime.setDnd(choice, checkZone) }
    Section(R.string.quiet_dnd_title) {
        val until = state.activeUntil
        if (state.dndLoaded) {
            // Nothing above the choices comes or goes with them: a button must not move under the finger.
            SwappedText(if (until != null) R.string.quiet_dnd_change else R.string.quiet_dnd_pause, R.string.quiet_dnd_change, R.string.quiet_dnd_pause)
            FullButton(R.string.quiet_dnd_half_hour, !state.changingDnd) { choose(DndChoice.HalfHour) }
            FullButton(R.string.quiet_dnd_hour, !state.changingDnd) { choose(DndChoice.Hour) }
            FullButton(R.string.quiet_dnd_morning, !state.changingDnd) { choose(DndChoice.Morning) }
            FullButton(R.string.quiet_dnd_custom, !state.changingDnd) { picking = 1 }
            if (until != null) {
                Text(stringResource(R.string.quiet_dnd_until, dndEndText(until, zone)), style = MaterialTheme.typography.bodyLarge)
                FullButton(R.string.quiet_dnd_off, !state.changingDnd) { quietTime.clearDnd() }
            }
            if (state.changingDnd) Spinner(R.string.quiet_dnd_changing)
        } else if (state.dndProblem == null) {
            Spinner(R.string.quiet_dnd_loading)
        }
        state.dndFailure?.let { Problem(stringResource(it.text)) }
        state.dndProblem?.let {
            if (!state.dndLoaded) Problem(stringResource(R.string.quiet_dnd_load_failed))
            Problem(stringResource(it.text))
            FullButton(R.string.action_retry, !state.dndLoading, quietTime::loadDnd)
        }
        Hint(stringResource(R.string.quiet_dnd_hint))
    }
    if (picking != 0) {
        CustomDnd(
            zone,
            step = picking,
            day = pickedDay,
            onDay = {
                pickedDay = it
                picking = 2
            },
            onClose = { picking = 0 },
            onPick = {
                picking = 0
                choose(DndChoice.Until(it))
            },
        )
    }
}

/** "Until a time": the date, then the time, both in the profile zone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomDnd(
    zone: ZoneId,
    step: Int,
    day: Long,
    onDay: (Long) -> Unit,
    onClose: () -> Unit,
    onPick: (Instant) -> Unit,
    now: () -> Instant = Instant::now,
) {
    val start = rememberSaveable { now().plus(Duration.ofHours(1)).epochSecond }.let { Instant.ofEpochSecond(it).atZone(zone) }
    fun millis(date: LocalDate) = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    val today = now().atZone(zone).toLocalDate()
    // The date of the farthest moment: across a clock change it is not always seven dates on.
    val last = now().plus(FARTHEST).atZone(zone).toLocalDate()
    val days = millis(today)..millis(last)
    val date = rememberDatePickerState(
        millis(start.toLocalDate()),
        yearRange = today.year..last.year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in days
        },
    )
    val time = rememberTimePickerState(start.hour, start.minute, DateFormat.is24HourFormat(LocalContext.current))
    var refused by rememberSaveable { mutableStateOf<DndFailure?>(null) }
    var refusals by rememberSaveable { mutableStateOf(0) }
    val cancel = @Composable { TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) } }
    if (step == 1) {
        val next = @Composable {
            TextButton(onClick = { date.selectedDateMillis?.let(onDay) }, enabled = date.selectedDateMillis?.let { it in days } == true) {
                Text(stringResource(R.string.quiet_dnd_choose_time))
            }
        }
        // Material's calendar is never narrower than this: on a smaller window the date is typed.
        val isNarrow = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } < 360.dp
        if (isNarrow) {
            SideEffect { date.displayMode = DisplayMode.Input }
            AlertDialog(
                onDismissRequest = onClose,
                title = { Text(stringResource(R.string.quiet_dnd_custom_title)) },
                text = { DatePicker(date, Modifier.verticalScroll(rememberScrollState()), title = null, headline = null, showModeToggle = false) },
                confirmButton = next,
                dismissButton = cancel,
            )
        } else {
            DatePickerDialog(onDismissRequest = onClose, confirmButton = next, dismissButton = cancel) {
                DatePicker(date, Modifier.verticalScroll(rememberScrollState()))
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.quiet_dnd_custom_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Hint(stringResource(R.string.quiet_dnd_zone, zone.id))
                // A new node for each refusal: the same one again is read again.
                refused?.let { key(refusals) { Problem(stringResource(it.text)) } }
                TimePicker(time)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val moment = pickedMoment(Instant.ofEpochMilli(day).atOffset(ZoneOffset.UTC).toLocalDate(), time.hour, time.minute, zone)
                val asked = now()
                refusals += 1
                when {
                    !moment.isAfter(asked) -> refused = DndFailure.UNTIL_IN_PAST
                    moment.isAfter(asked.plus(FARTHEST)) -> refused = DndFailure.UNTIL_TOO_FAR
                    else -> onPick(moment)
                }
            }) { Text(stringResource(R.string.quiet_dnd_turn_on)) }
        },
        dismissButton = cancel,
    )
}

@Composable
internal fun WorkHoursSection(state: QuietTimeState, quietTime: QuietTime, zone: ZoneId) {
    Section(R.string.quiet_hours_title) {
        val form = state.form
        if (form != null) {
            WorkHoursEditor(form, state.saving, quietTime)
        } else if (state.hoursProblem == null) {
            Spinner(R.string.quiet_hours_loading)
        }
        state.hoursProblem?.let {
            if (form == null) Problem(stringResource(R.string.quiet_hours_load_failed))
            Problem(stringResource(it.text))
            FullButton(R.string.action_retry, !state.hoursLoading, quietTime::loadHours)
        }
        Hint(stringResource(R.string.quiet_hours_hint, zone.id))
    }
}

@Composable
private fun WorkHoursEditor(state: WorkHoursFormState, saving: Boolean, quietTime: QuietTime) {
    val form = state.form
    // 0 is closed, 1 the start, 2 the end.
    var picking by rememberSaveable { mutableStateOf(0) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(form.enabled, role = Role.Switch) { on -> quietTime.editHours { it.copy(enabled = on) } },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.quiet_hours_limit), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(form.enabled, onCheckedChange = null)
    }
    Text(stringResource(R.string.quiet_hours_days), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DAYS.forEachIndexed { index, (short, full) ->
            val day = index + 1
            val name = stringResource(full)
            FilterChip(
                selected = day in form.days,
                onClick = { quietTime.editHours { it.copy(days = if (day in it.days) it.days - day else it.days + day) } },
                enabled = form.enabled,
                label = { Text(stringResource(short), Modifier.clearAndSetSemantics {}) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = name },
            )
        }
    }
    val clock = formatted(if (DateFormat.is24HourFormat(LocalContext.current)) "Hm" else "hm")
    fun shown(minutes: Int) = clock.format(LocalTime.of(minutes / 60, minutes % 60))
    OutlinedButton(onClick = { picking = 1 }, enabled = form.enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.quiet_hours_start, shown(form.start)))
    }
    OutlinedButton(onClick = { picking = 2 }, enabled = form.enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.quiet_hours_end, shown(form.end)))
    }
    // Above the button, so that it is read before Save; its room is kept, so the button stays where it is.
    Warning(R.string.quiet_hours_changed_elsewhere, state.changedElsewhere)
    Button(onClick = quietTime::saveHours, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.action_save))
    }
    // Under the button: what comes and goes with a save must not move it.
    if (saving) Spinner(R.string.quiet_hours_saving)
    state.failure?.let { Problem(stringResource(it.text)) }
    if (picking != 0) {
        PickTime(
            if (picking == 1) R.string.quiet_hours_start_title else R.string.quiet_hours_end_title,
            if (picking == 1) form.start else form.end,
            onClose = { picking = 0 },
        ) { minutes ->
            val start = picking == 1
            picking = 0
            quietTime.editHours { if (start) it.copy(start = minutes) else it.copy(end = minutes) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickTime(@StringRes title: Int, minutes: Int, onClose: () -> Unit, onPick: (Int) -> Unit) {
    val time = rememberTimePickerState(minutes / 60, minutes % 60, DateFormat.is24HourFormat(LocalContext.current))
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { TimePicker(time) } },
        confirmButton = { TextButton(onClick = { onPick(time.hour * 60 + time.minute) }) { Text(stringResource(R.string.quiet_hours_choose)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Monday first, as the api counts them: the short name on the chip, the full one for TalkBack. */
private val DAYS = listOf(
    R.string.quiet_day_mon_short to R.string.quiet_day_mon,
    R.string.quiet_day_tue_short to R.string.quiet_day_tue,
    R.string.quiet_day_wed_short to R.string.quiet_day_wed,
    R.string.quiet_day_thu_short to R.string.quiet_day_thu,
    R.string.quiet_day_fri_short to R.string.quiet_day_fri,
    R.string.quiet_day_sat_short to R.string.quiet_day_sat,
    R.string.quiet_day_sun_short to R.string.quiet_day_sun,
)

@Composable
private fun Section(@StringRes title: Int, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )
        content()
    }
}

/** One of [all], in the room of the tallest: what is below stays where it is when the text changes. */
@Composable
private fun SwappedText(@StringRes shown: Int, @StringRes vararg all: Int) {
    Box {
        all.filter { it != shown }.forEach {
            Text(stringResource(it), style = MaterialTheme.typography.titleSmall, modifier = Modifier.alpha(0f).clearAndSetSemantics {})
        }
        Text(stringResource(shown), style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun FullButton(@StringRes text: Int, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(text)) }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Takes its room also while it is not [shown]. TalkBack reads it when it appears. */
@Composable
private fun Warning(@StringRes message: Int, shown: Boolean) {
    val text = stringResource(message)
    val style = MaterialTheme.typography.bodyMedium
    Box {
        if (shown) {
            Text(text, style = style, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            Text(text, style = style, modifier = Modifier.alpha(0f).clearAndSetSemantics {})
        }
    }
}

@Composable
private fun Problem(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.shownWith(text),
    )
}

@Composable
private fun Spinner(@StringRes label: Int) {
    val text = stringResource(label)
    CircularProgressIndicator(
        Modifier.semantics {
            contentDescription = text
            liveRegion = LiveRegionMode.Polite
        },
    )
}

private val QuietTimeProblem.text: Int
    get() = when (this) {
        QuietTimeProblem.OFFLINE -> R.string.quiet_error_offline
        QuietTimeProblem.UNAVAILABLE, QuietTimeProblem.UNREADABLE, QuietTimeProblem.GONE -> R.string.quiet_error_unavailable
    }

private val DndFailure.text: Int
    get() = when (this) {
        DndFailure.UNTIL_IN_PAST -> R.string.quiet_dnd_error_past
        DndFailure.UNTIL_TOO_FAR -> R.string.quiet_dnd_error_far
        DndFailure.OFFLINE -> R.string.quiet_error_offline
        DndFailure.UNCONFIRMED -> R.string.quiet_dnd_error_unconfirmed
        DndFailure.GENERAL -> R.string.quiet_dnd_error
    }

private val WorkHoursFailure.text: Int
    get() = when (this) {
        WorkHoursFailure.DAYS_REQUIRED -> R.string.quiet_hours_error_days
        WorkHoursFailure.END_BEFORE_START -> R.string.quiet_hours_error_end
        WorkHoursFailure.DAYS_REPEATED -> R.string.quiet_hours_error_repeated
        WorkHoursFailure.OFFLINE -> R.string.quiet_error_offline
        WorkHoursFailure.UNCONFIRMED -> R.string.quiet_hours_error_unconfirmed
        WorkHoursFailure.GENERAL -> R.string.quiet_hours_error
    }
