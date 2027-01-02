package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ChannelsApi.IncludeBlockedChannelListMembers
import app.mobile.api.models.ChannelCreateInviteRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignedIn
import app.mobile.config.AppConfiguration
import app.mobile.files.UploadApiException
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.time.Instant
import java.util.UUID
import javax.inject.Inject

/** Somebody in a project channel. [canRemove] is the server's word about the reader, never worked out from a role. [isBlocked]: their account is. */
data class ChannelPerson(val userId: String, val name: String, val isAdmin: Boolean, val canRemove: Boolean, val isBlocked: Boolean = false)

/** Who is in a project channel, and whom the reader may invite. */
data class Roster(val canInvite: Boolean, val candidates: List<Member>, val people: List<ChannelPerson>) {
    /**
     * It has the people with a blocked account too, if there are any: the reader may remove members, as an admin of the channel. In an archived one they
     * may not invite, and alone in it only their own row tells.
     */
    val hasBlocked: Boolean get() = canInvite || people.any { it.canRemove } || people.singleOrNull()?.isAdmin == true

    /** The same people, without anything that only an admin of the channel may do or see. */
    fun withoutRights() = Roster(canInvite = false, candidates = emptyList(), people = people.filterNot { it.isBlocked }.map { it.copy(canRemove = false) })
}

/** An invitation that waits for its answer, with the [link] to send. */
data class PendingInvitation(val id: String, val userId: String, val name: String, val expiresAt: Instant, val link: String)

sealed interface MembersRead {
    /** [invitations] is null when they could not be read, [waitMs] as in [Failed]; empty for somebody who may not see them. */
    data class Loaded(val roster: Roster, val invitations: List<PendingInvitation>?, val waitMs: Long? = null) : MembersRead

    /** 403 or 404. [lost]: the server said that the reader is not in the channel. */
    data class Refused(val lost: Boolean) : MembersRead

    /** [waitMs]: how long the server wants to be left alone after a 429. */
    data class Failed(val waitMs: Long? = null) : MembersRead

    data object SignInEnded : MembersRead
}

/** What became of an invitation, a revocation or a removal. */
sealed interface MemberChange {
    /** [inviteId] of a new invitation, or of the one there was: asking again gives the same. */
    data class Done(val inviteId: String? = null) : MemberChange

    /** The person or the invitation is not there any more. */
    data object Gone : MemberChange

    data object AlreadyMember : MemberChange

    /** Only an admin of the channel may, or it is archived. */
    data object Forbidden : MemberChange

    /** The reader is not in the channel any more. */
    data object Lost : MemberChange

    data object Refused : MemberChange

    /** The answer is missing: the server may have done it. */
    data object Unclear : MemberChange

    data object SignInEnded : MemberChange
}

/**
 * The people of a project channel (UL-621). Every request is one the server decides on; the app offers what the
 * last answer allows. Nothing is stored on the device.
 */
class ChannelMembers @Inject constructor(
    private val channelsApi: SessionApi<ChannelsApi>,
    private val signIns: SignIns,
    configuration: AppConfiguration,
    private val closed: ClosedChannels = ClosedChannels(),
) {
    /** The api and the web share it. */
    private val origin = (configuration as? AppConfiguration.Ready)?.apiBaseUrl.orEmpty()

    /** The reader asks for them, or comes to them: see [ClosedChannels.renew]. */
    fun renew(channelId: String) = listOf(ChannelAsk.MEMBERS, ChannelAsk.INVITATIONS).forEach { closed.renew(channelId, it) }

    fun link(slug: String, channelId: String, inviteId: String): String = ChannelInviteLink(slug, channelId, inviteId).url(origin)

    /**
     * The invitations are asked for only when the roster allows it. The people of a private channel come with those whose account is blocked, when the
     * reader may remove them (UL-1109): for its screen only, no other list has them.
     */
    suspend fun read(slug: String, channelId: String, isPrivate: Boolean): MembersRead = signIns.boundOr(MembersRead.SignInEnded) {
        val id = UUID.fromString(channelId)
        val roster = try {
            with(closed) { telling(channelId, ChannelAsk.MEMBERS) { channelsApi { channelListMembers(slug, id, IncludeBlockedChannelListMembers.TRUE.takeIf { isPrivate }) } } }.let { answer ->
                Roster(
                    canInvite = answer.canInvite,
                    candidates = answer.inviteCandidates.map { Member(it.userId.toString(), it.name) },
                    people = answer.members.map { ChannelPerson(it.userId.toString(), it.name, isAdmin = it.role == ADMIN, canRemove = it.canRemove, isBlocked = it.blocked == true) },
                )
            }
        } catch (error: Exception) {
            return@boundOr failure(error)
        }
        if (!roster.canInvite) return@boundOr MembersRead.Loaded(roster, emptyList())
        if (!closed.mayAsk(channelId, ChannelAsk.INVITATIONS)) return@boundOr MembersRead.Loaded(roster, null)
        try {
            val invitations = with(closed) { telling(channelId, ChannelAsk.INVITATIONS, isRefusal = HttpException::saysNoChannel) { channelsApi { channelListInvites(slug, id) } } }.map {
                val inviteId = it.id.toString()
                PendingInvitation(inviteId, it.recipientId.toString(), it.recipientName, it.expiresAt.toInstant(), link(slug, channelId, inviteId))
            }
            MembersRead.Loaded(roster, invitations)
        } catch (error: Exception) {
            when (val failure = failure(error)) {
                // Not an admin any more since the roster was read.
                is MembersRead.Refused -> if (error is HttpException && error.code() == 403) MembersRead.Loaded(roster.withoutRights(), emptyList()) else failure
                else -> MembersRead.Loaded(roster, null, (failure as? MembersRead.Failed)?.waitMs)
            }
        }
    }

    suspend fun invite(slug: String, channelId: String, userId: String): MemberChange = change(channelId) {
        val invite = channelsApi { channelCreateInvite(slug, UUID.fromString(channelId), ChannelCreateInviteRequest(UUID.fromString(userId))) }
        MemberChange.Done(invite.id.toString())
    }

    suspend fun revoke(slug: String, channelId: String, inviteId: String): MemberChange = change(channelId) {
        channelsApi { channelRevokeInvite(slug, UUID.fromString(channelId), UUID.fromString(inviteId)) }
        MemberChange.Done()
    }

    suspend fun remove(slug: String, channelId: String, userId: String): MemberChange = change(channelId) {
        channelsApi { channelRemoveMember(slug, UUID.fromString(channelId), UUID.fromString(userId)) }
        MemberChange.Done()
    }

    private suspend fun change(channelId: String, send: suspend SignedIn.() -> MemberChange): MemberChange = signIns.boundOr(MemberChange.SignInEnded) {
        try {
            with(closed) { telling(channelId, ChannelAsk.Press, isRefusal = HttpException::saysNoChannel) { send() } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            val refusal = UploadApiException.of(error)
            when (refusal.status) {
                403 if refusal.isUnclear -> MemberChange.Unclear
                403 -> MemberChange.Forbidden
                404 -> when (refusal.code) {
                    CHANNEL_NOT_FOUND -> MemberChange.Lost
                    in GONE -> MemberChange.Gone
                    // Maybe a proxy's.
                    else -> MemberChange.Unclear
                }
                408 -> MemberChange.Unclear
                409 -> if (refusal.code == ALREADY_MEMBER) MemberChange.AlreadyMember else MemberChange.Refused
                in 400..499 -> MemberChange.Refused
                else -> MemberChange.Unclear
            }
        } catch (_: Exception) {
            MemberChange.Unclear
        }
    }

    private fun failure(error: Exception): MembersRead {
        if (error is CancellationException || error is SignInChangedException) throw error
        if (error !is HttpException) return MembersRead.Failed()
        val refusal = UploadApiException.of(error)
        if (refusal.isUnclear) return MembersRead.Failed()
        return when (refusal.status) {
            403, 404 -> MembersRead.Refused(lost = refusal.code == CHANNEL_NOT_FOUND)
            429 -> MembersRead.Failed(refusal.retryAfterMs)
            else -> MembersRead.Failed()
        }
    }

    private companion object {
        const val ADMIN = "ADMIN"
        const val ALREADY_MEMBER = "channel.invite_already_member"
        val GONE = setOf("invite.not_found", "channel.member_not_found", "channel.invite_recipient_not_found")
    }
}
