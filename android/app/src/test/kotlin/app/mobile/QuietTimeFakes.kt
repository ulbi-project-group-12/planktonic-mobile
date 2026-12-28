package app.mobile

import app.mobile.api.apis.DndApi
import app.mobile.api.apis.WorkHoursApi
import app.mobile.api.models.DndGet200Response
import app.mobile.api.models.DndSetRequest
import app.mobile.api.models.WorkHoursGet200Response
import app.mobile.api.models.WorkHoursGet200ResponseWorkHours
import app.mobile.api.models.WorkHoursSetRequest
import app.mobile.auth.SessionApi
import app.mobile.data.Clock
import app.mobile.notifications.QuietTime
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** The server's "do not disturb". An answer is taken before the hook that may hold it. */
class FakeDndApi(var until: Instant? = null) : DndApi {
    var gets = 0
    val sets = mutableListOf<DndSetRequest>()
    var clears = 0
    var onGet: suspend () -> Unit = {}

    /** Runs before the server stores anything; throwing here refuses the write. */
    var onWrite: suspend () -> Unit = {}

    /** Runs after it has stored; throwing here loses the answer. */
    var afterWrite: suspend () -> Unit = {}

    /** What a set stores; "until" stores the moment sent, the presets this one. */
    var presetEnd: Instant? = null

    private fun answer(value: Instant?) = DndGet200Response(value?.atOffset(ZoneOffset.UTC))

    override suspend fun dndGet(): DndGet200Response {
        gets += 1
        val answer = answer(until)
        onGet()
        return answer
    }

    override suspend fun dndSet(dndSetRequest: DndSetRequest): DndGet200Response {
        sets += dndSetRequest
        onWrite()
        until = dndSetRequest.until?.toInstant() ?: presetEnd
        val answer = answer(until)
        afterWrite()
        return answer
    }

    override suspend fun dndClear(): DndGet200Response {
        clears += 1
        onWrite()
        until = null
        afterWrite()
        return answer(null)
    }
}

fun serverHours(days: List<Int> = listOf(1, 2), start: String = "10:00", end: String = "16:00") =
    WorkHoursGet200ResponseWorkHours(days, end, start)

/** The server's working hours, with the same hooks as [FakeDndApi]. */
class FakeWorkHoursApi(var hours: WorkHoursGet200ResponseWorkHours? = null) : WorkHoursApi {
    var gets = 0
    val sets = mutableListOf<WorkHoursSetRequest>()
    var onGet: suspend () -> Unit = {}
    var onWrite: suspend () -> Unit = {}
    var afterWrite: suspend () -> Unit = {}

    override suspend fun workHoursGet(): WorkHoursGet200Response {
        gets += 1
        val answer = WorkHoursGet200Response(hours)
        onGet()
        return answer
    }

    override suspend fun workHoursSet(workHoursSetRequest: WorkHoursSetRequest): WorkHoursGet200Response {
        sets += workHoursSetRequest
        onWrite()
        hours = workHoursSetRequest.workHours.value?.let { WorkHoursGet200ResponseWorkHours(it.days, it.end, it.start) }
        val answer = WorkHoursGet200Response(hours)
        afterWrite()
        return answer
    }
}

fun quietTime(
    store: MemoryTokenStore,
    dnd: DndApi = FakeDndApi(),
    hours: WorkHoursApi = FakeWorkHoursApi(),
    clock: Clock = Clock(System::currentTimeMillis),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
) = QuietTime(SessionApi(dnd), SessionApi(hours), store.signIns, clock, scope)
