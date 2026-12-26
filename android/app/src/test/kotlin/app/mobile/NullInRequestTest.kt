package app.mobile

import app.mobile.api.apis.TasksApi
import app.mobile.api.models.TaskMoveRequest
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.json.Nullable
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.create
import java.io.IOException
import java.util.UUID

/**
 * The app's own Retrofit and JSON configuration (`apiJson`) send null where a [Nullable] says so, and
 * leave an untouched field out (UL-879).
 */
class NullInRequestTest {
    private class Sent(val body: String) : IOException()

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        throw Sent(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
    }.build()
    private val tasks = AppModule.publicRetrofit(AppConfiguration.Ready(AppEnvironment.DEV, "http://localhost"), client).create<TasksApi>()

    private suspend fun sent(call: suspend TasksApi.() -> Unit): String? =
        (runCatching { tasks.call() }.exceptionOrNull() as? Sent)?.body

    @Test
    fun aTaskKeepsClearsOrChangesItsAssignee() = runTest {
        suspend fun update(request: TaskUpdateRequest) = sent { taskUpdate("acme", "UL", "UL-1", request) }

        assertEquals("""{"version":1}""", update(TaskUpdateRequest(version = 1)))
        assertEquals("""{"version":1,"assigneeId":null}""", update(TaskUpdateRequest(version = 1, assigneeId = Nullable(null))))
        assertEquals("""{"version":1,"assigneeId":"$ID"}""", update(TaskUpdateRequest(version = 1, assigneeId = Nullable(UUID.fromString(ID)))))
    }

    @Test
    fun aTaskMovesToAColumnWithBothEndsOpen() = runTest {
        val request = TaskMoveRequest(Nullable(null), Nullable(null), UUID.fromString(ID), 1)

        assertEquals(
            """{"afterId":null,"beforeId":null,"toColumnId":"$ID","version":1}""",
            sent { taskMove("acme", "UL", "UL-1", request) },
        )
    }

    private companion object {
        const val ID = "0b5c3f4e-8d2a-4f6b-9c1e-7a3d5e9f2b10"
    }
}
