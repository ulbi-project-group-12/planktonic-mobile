package app.mobile.chats

import android.content.Intent
import app.mobile.api.apis.ChannelsApi
import app.mobile.auth.AppDestination
import app.mobile.auth.EmailLink
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignedIn
import app.mobile.config.AppConfiguration
import app.mobile.files.UploadApiException
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.net.URLEncoder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * An invitation to a private channel (UL-621), `https://<web origin>/channel-invite/<slug>/<channel>/<invitation>` as the
 * web's `routes.channelInvite`. The link is all there is of it: the server tells the invited person nothing. Only their
 * account can accept it, so it is no secret, but it stays out of logs all the same.
 */
data class ChannelInviteLink(val slug: String, val channelId: String, val inviteId: String) {
    /** To share; [origin] without a slash at the end. */
    fun url(origin: String): String = listOf(slug, channelId, inviteId).joinToString("/", prefix = "$origin$PATH", transform = ::encoded)

    companion object {
        private const val PATH = "/channel-invite/"
        private val ID = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

        // A space is `+` only in a query.
        private fun encoded(segment: String) = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

        /**
         * Whether [url] is an invitation of this build's origin, well formed or not. Compared as text: the system also
         * brings links that are no valid URI (`%zz`, a space), and their screen must say that they do not work.
         */
        fun isOne(url: String?, host: String?): Boolean {
            val text = url?.trim() ?: return false
            if (host.isNullOrBlank()) return false
            return listOf("https://$host", "https://$host:443").any { text.startsWith(it, ignoreCase = true) && text.startsWith(PATH, it.length) }
        }

        /** Null when it cannot be an invitation. */
        fun of(place: AppDestination.ChannelInvite): ChannelInviteLink? =
            ChannelInviteLink(place.workspaceSlug, place.channelId.lowercase(), place.inviteId.lowercase())
                .takeIf { ID.matches(it.channelId) && ID.matches(it.inviteId) }

        fun parse(url: String?, host: String?): ChannelInviteLink? =
            (AppDestination.parse(EmailLink.pathOf(url, host)) as? AppDestination.ChannelInvite)?.let(::of)
    }
}

/**
 * The invitation that was opened, until it is accepted or closed. In memory only: after the process the link is opened
 * again. One opened while signed out waits for whoever signs in next. From then on it is that person's: it waits
 * through a session that ended, and goes when somebody else signs in.
 */
@Singleton
class PendingChannelInvite @Inject constructor(configuration: AppConfiguration, private val signIns: SignIns) {
    /** [link] is null when it was damaged: its screen says so. [signIn] and [user] are whose it is, once that is known. */
    data class Opened(val link: ChannelInviteLink?, val signIn: Int? = null, val user: String? = null)

    private val host = (configuration as? AppConfiguration.Ready)?.apiBaseUrl?.let(EmailLink::hostOf)
    private val state = MutableStateFlow<Opened?>(null)
    val opened: StateFlow<Opened?> = state.asStateFlow()

    /** The last one wins. */
    fun open(link: ChannelInviteLink?) {
        val signIn = signIns.current
        state.value = Opened(link, signIn, signIns.user.value.takeIf { signIn != null && signIns.current == signIn })
    }

    /** Takes the link of a VIEW [intent], then clears it there: the activity keeps its intent. */
    fun takeFrom(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        // Reopened from Recents, the system hands back the original link, which was handled then.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val url = intent.dataString
        if (!ChannelInviteLink.isOne(url, host)) return
        open(ChannelInviteLink.parse(url, host))
        intent.data = null
    }

    /** The invitation for the person who is signed in now; null also while it is not known who that is. */
    fun claim(): Opened? {
        val signIn = signIns.current ?: return null
        // Read after the sign-in: the store forgets the last user before it has a new session.
        val user = signIns.user.value
        return state.updateAndGet { opened ->
            when {
                opened == null -> null
                opened.signIn == null || opened.signIn == signIn -> opened.copy(signIn = signIn, user = user ?: opened.user)
                user == null -> opened
                user.equals(opened.user, ignoreCase = true) -> opened.copy(signIn = signIn)
                else -> null
            }
        }?.takeIf { it.signIn == signIn }
    }

    /**
     * Claims for each sign-in as it begins, for as long as the caller runs: the signed-in screens may show only after the
     * session of the first person has ended, and the link would be the next one's.
     */
    suspend fun follow() = combine(signIns.changes, signIns.user) { _, _ -> }.collect { claim() }

    /** Nothing when a newer one was opened meanwhile. */
    fun close(link: ChannelInviteLink?) {
        val now = state.value ?: return
        if (now.link == link) state.compareAndSet(now, null)
    }
}

enum class AcceptResult {
    /** The user is in, and the channel is open. */
    OPENED,

    /** The user is in, but the list that shows the channel could not be read, or the chats did not open it. */
    JOINED,

    EXPIRED,

    /** Revoked, for another account, or of a workspace the user is not in: the server does not say which. */
    UNAVAILABLE,

    /** Not accepted; it can be tried again. */
    FAILED,

    /** No clear answer: the user may be in. Trying again is safe. */
    UNCLEAR,
    SIGN_IN_ENDED,
}

/** Accepting an invitation to a private channel (UL-621). */
class ChannelInvites @Inject constructor(
    private val channelsApi: SessionApi<ChannelsApi>,
    private val conversations: ConversationRepository,
    private val workspaces: WorkspaceRepository,
    private val open: PendingPushOpen,
    private val signIns: SignIns,
    private val closed: ClosedChannels = ClosedChannels(),
) {
    /**
     * An accepted invitation is deleted, so the second time the server says "not found" as for a revoked one. After that
     * and after every answer that is not clear, the channel itself is asked for: the user may be in already.
     *
     * The workspace is switched only once the user is in: an invitation that does not work leaves them where they are.
     */
    suspend fun accept(link: ChannelInviteLink, signIn: Int?): AcceptResult = signIns.boundOr(AcceptResult.SIGN_IN_ENDED, signIn) {
        val workspaceId = try {
            // Joined since the list was stored.
            workspaces.idOf(link.slug) ?: workspaces.find(link.slug)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (_: Exception) {
            return@boundOr AcceptResult.FAILED
        } ?: return@boundOr AcceptResult.UNAVAILABLE
        join(link) ?: enter(link, workspaceId)
    }

    /** After [AcceptResult.JOINED]: only the list is read again. */
    suspend fun enter(link: ChannelInviteLink, signIn: Int?): AcceptResult = signIns.boundOr(AcceptResult.SIGN_IN_ENDED, signIn) {
        workspaces.idOf(link.slug)?.let { enter(link, it) } ?: AcceptResult.UNAVAILABLE
    }

    /** Null: the user is in the channel. */
    private suspend fun SignedIn.join(link: ChannelInviteLink): AcceptResult? {
        // What it means when the user turns out not to be in.
        var otherwise = AcceptResult.FAILED
        try {
            val answer = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
                channelsApi { channelAcceptInvite(link.slug, UUID.fromString(link.channelId), UUID.fromString(link.inviteId)) }
            }
            if (answer != null) return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            val refusal = UploadApiException.of(error)
            when {
                refusal.status == 410 -> return AcceptResult.EXPIRED
                refusal.status == 404 && refusal.code == "invite.not_found" -> otherwise = AcceptResult.UNAVAILABLE
                // A 408 is a proxy giving up, maybe after the api had the request; a bare 404 may be a proxy's too.
                refusal.status in 400..499 && refusal.status != 404 && refusal.status != 408 -> return AcceptResult.FAILED
            }
        } catch (_: Exception) {
        }
        // Anybody in the workspace may read a public channel: that says nothing of an invitation, which is to a private one.
        val seen = askChannel(channelsApi, link.slug, link.channelId, gone = otherwise, onGone = { closed.refuse(link.channelId, ChannelAsk.Press, signIn, onlyIfHere = true) }) {
            if (it.type == "PRIVATE") AcceptResult.JOINED else AcceptResult.UNAVAILABLE
        } ?: AcceptResult.UNCLEAR
        return seen.takeUnless { it == AcceptResult.JOINED }
    }

    /** Opens the channel the way a tapped notification does, which also switches the workspace. */
    private suspend fun SignedIn.enter(link: ChannelInviteLink, workspaceId: String): AcceptResult {
        try {
            conversations.refresh(link.slug)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (_: Exception) {
            return AcceptResult.JOINED
        }
        // Out again by now.
        if (conversations.observeListed(link.channelId).first() == null) return AcceptResult.UNAVAILABLE
        val opening = write { open.set(PushTarget(workspaceId, link.channelId)) }
        try {
            // Another invitation may cover the chats, or the workspace may not switch.
            val isOpen = withTimeoutOrNull(OPEN_TIMEOUT_MS) { opening.isOpen.await() }
            return if (isOpen == true) AcceptResult.OPENED else AcceptResult.JOINED
        } finally {
            open.withdraw(opening)
        }
    }

    private companion object {
        /** Longer than the chats wait for a switch. */
        const val OPEN_TIMEOUT_MS = 10_000L
    }
}
