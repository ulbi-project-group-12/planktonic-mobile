package app.mobile

import app.mobile.workspace.InviteLink
import app.mobile.workspace.WorkspaceSlug
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSlugTest {
    @Test
    fun validSlugsFollowTheContract() {
        for (slug in listOf("a", "my-team", "team-42", "a".repeat(40))) assertTrue(slug, WorkspaceSlug.isValid(slug))
        for (slug in listOf("", "-team", "team-", "My-Team", "my_team", "a".repeat(41), "create")) {
            assertFalse(slug, WorkspaceSlug.isValid(slug))
        }
    }

    @Test
    fun aSlugIsSuggestedFromTheNameAsOnTheWeb() {
        assertEquals("marketing-team", WorkspaceSlug.suggest("Marketing team!"))
        assertEquals("komanda-yolka", WorkspaceSlug.suggest("Команда Ёлка"))
        assertEquals("shchuka", WorkspaceSlug.suggest("Щука"))
        assertEquals("a".repeat(40), WorkspaceSlug.suggest("a".repeat(45)))
        assertEquals("", WorkspaceSlug.suggest("!!!"))
    }

    @Test
    fun theInvitationTokenComesFromALinkOrABareToken() {
        val token = "AbC-123_xyz-4567890"
        assertEquals(token, InviteLink.token("https://app.example.com/invite/$token"))
        assertEquals(token, InviteLink.token("https://app.example.com/invite/$token?utm=1#x"))
        assertEquals(token, InviteLink.token("  $token  "))
        assertNull(InviteLink.token("https://app.example.com/invite/"))
        assertNull(InviteLink.token("https://app.example.com/invite/$token/extra"))
        assertNull(InviteLink.token("https://app.example.com/verify-email?token=$token"))
        assertNull(InviteLink.token("https://app.example.com/invite/short"))
        assertNull(InviteLink.token("hello"))
    }
}
