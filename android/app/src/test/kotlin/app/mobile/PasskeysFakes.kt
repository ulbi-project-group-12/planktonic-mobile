package app.mobile

import app.mobile.auth.PasskeyApi
import app.mobile.auth.PasskeyFlags
import app.mobile.auth.PasskeyListAnswer
import app.mobile.auth.PasskeyRow
import app.mobile.auth.PasskeySettings
import app.mobile.auth.SessionApi
import app.mobile.data.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The process's passkeys; the work runs at once, on the caller's thread. */
fun passkeySettings(
    store: MemoryTokenStore,
    api: PasskeyApi,
    clock: Clock = ElapsedClock(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
) = PasskeySettings(SessionApi(api), SessionApi(api), store.signIns, clock, scope)

fun passkey(id: String, name: String = id, lastUsedAt: String? = null, backedUp: Boolean = false) =
    PasskeyRow(id, name, "2026-11-02T10:00:00.000Z", lastUsedAt, backedUp)

/**
 * The account's passkeys as the server has them. [before] runs before a request has its effect, [after] between the
 * effect and the answer; both get "list", "delete", "options" or "register".
 */
class FakePasskeysServer(vararg rows: PasskeyRow = arrayOf(passkey("laptop", "Laptop", "2026-12-01T09:00:00Z", true), passkey("phone", "Phone"))) : PasskeyApi {
    var rows = rows.toList()
    var flags = PasskeyFlags(password = true, code = false)
    var recent = false
    val bodies = mutableListOf<JsonObject>()
    val requests = mutableListOf<String>()
    var before: suspend (String) -> Unit = {}
    var after: suspend (String) -> Unit = {}
    private var made = 0

    fun sent(request: String) = requests.count { it == request }

    private suspend fun <T> answer(request: String, effect: () -> T): T {
        requests += request
        before(request)
        val answer = effect()
        after(request)
        return answer
    }

    private fun prove(body: JsonObject) {
        if (flags.password && body["password"]?.jsonPrimitive?.content != ACCOUNT_PASSWORD) throw refusal(403, "auth.invalid_credentials")
        if (flags.code && body["code"]?.jsonPrimitive?.content != APP_CODE) throw refusal(403, "auth.two_factor_invalid")
        if (!flags.password && !flags.code && !recent) throw refusal(403, "auth.recent_sign_in_required")
    }

    override suspend fun list() = answer("list") { PasskeyListAnswer(rows, flags) }

    override suspend fun delete(id: String, body: JsonObject) = answer("delete") {
        bodies += body
        prove(body)
        if (rows.none { it.id == id }) throw refusal(404, "auth.passkey_not_found")
        rows = rows.filterNot { it.id == id }
        JsonObject(emptyMap())
    }

    override suspend fun registrationOptions(body: JsonObject) = answer("options") {
        bodies += body
        prove(body)
        kotlinx.serialization.json.Json.parseToJsonElement("""{"options":{}}""") as JsonObject
    }

    override suspend fun register(body: JsonObject) = answer("register") {
        made += 1
        rows = rows + passkey("new$made")
        JsonObject(emptyMap())
    }
}
