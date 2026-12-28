package app.ouvira.access

import org.junit.Assert.*
import org.junit.Test
import app.ouvira.access.AccessAction.*
import app.ouvira.access.AccessReason.*

/** Cenário do plano: departamento Música com as equipes Coral e Banda. Dados fictícios. */
class AccessRulesTest {
    private val now = 1_000_000L
    private val base = AccessState()
        .createGroup("maestro", "Música", null, now, "musica")
        .createGroup("maestro", "Coral", "musica", now, "coral")
        .createGroup("maestro", "Banda", "musica", now, "banda")
        .setMember("maestro", "coral", "ana", Role.ADMIN, null, now)
        .setMember("maestro", "banda", "ana", Role.GUEST, null, now)
        .setMember("maestro", "coral", "joao", Role.MEMBER, null, now)
        .share("maestro", "coral", "drive", now)
        .share("maestro", "banda", "drive", now)

    private fun ask(who: String, action: AccessAction, group: String? = "coral", track: String = "hino", source: String = "drive",
                    playlist: String? = null) = AccessRequest(who, action, group, source, track, playlist)
    private fun AccessState.reason(r: AccessRequest, at: Long = now) = decide(r, at).reason
    private fun refused(block: () -> Unit) { assertThrows(AccessRefused::class.java) { block() } }

    @Test fun twoProfilesHaveDifferentAccessToTheSamePlaylist() {
        val s = base.addRule("maestro", Rule("r", "coral", OFFLINE, Effect.DENY, profile = "joao", playlist = "ensaio"), now)
        assertEquals(RULE, s.reason(ask("joao", OFFLINE, playlist = "ensaio")))
        assertTrue(s.decide(ask("ana", OFFLINE, playlist = "ensaio"), now).allowed)
        assertTrue(s.decide(ask("joao", LISTEN, playlist = "ensaio"), now).allowed)
    }

    @Test fun rolesAreIndependentBetweenSiblingTeams() {
        assertTrue(base.can("ana", "coral", EDIT_PLAYLIST, now))
        assertFalse(base.can("ana", "banda", EDIT_PLAYLIST, now))
        assertEquals(NOT_MEMBER, base.reason(ask("joao", LISTEN, "banda")))
        assertEquals(NOT_MEMBER, base.reason(ask("ana", LISTEN, "musica")))
    }

    @Test fun parentOwnerManagesTeamButDoesNotGetItsAudio() {
        val s = base.createGroup("ana", "Sopranos", "coral", now, "sopranos").share("ana", "sopranos", "drive", now)
        assertTrue(s.can("maestro", "sopranos", MANAGE_MEMBERS, now))
        assertEquals(NOT_MEMBER, s.reason(ask("maestro", LISTEN, "sopranos")))
    }

    @Test fun exceptionReleasesOnlyThatProfileTrackActionAndTeam() {
        val s = base.addRule("maestro", Rule("ex", "musica", EXPORT, Effect.DENY), now)
            .addRule("maestro", Rule("ok1", "coral", EXPORT, Effect.ALLOW), now)
            .addRule("maestro", Rule("ok2", "banda", EXPORT, Effect.ALLOW), now)
            .addException("maestro", "ex", "coral", "ana", "hino", null, now)
        assertTrue(s.decide(ask("ana", EXPORT), now).allowed)
        assertEquals(RULE, s.reason(ask("ana", EXPORT, "banda")))
        assertEquals(RULE, s.reason(ask("ana", EXPORT, track = "salmo")))
        assertEquals(RULE, s.reason(ask("joao", EXPORT)))
    }

    @Test fun exceptionKeepsOtherRestrictionsAndTheSourceBlock() {
        val one = base.addRule("maestro", Rule("a", "coral", OFFLINE, Effect.DENY, track = "hino"), now)
            .addException("maestro", "a", "coral", "joao", "hino", now + 50, now)
        assertTrue(one.decide(ask("joao", OFFLINE), now).allowed)
        assertEquals(now + 50, one.decide(ask("joao", OFFLINE), now).until)
        assertEquals(RULE, one.reason(ask("joao", OFFLINE), now + 50))
        assertEquals(NO_PERMISSION, one.reason(ask("joao", EXPORT)))
        assertEquals(RULE, one.addRule("maestro", Rule("b", "musica", OFFLINE, Effect.DENY), now).reason(ask("joao", OFFLINE)))
        assertEquals(SOURCE, one.addBlock("maestro", SourceBlock("s", "drive", "coral"), now).reason(ask("joao", OFFLINE)))
    }

    @Test fun onlyWhoControlsTheInheritedRuleCanOpenTheException() {
        val s = base.addRule("maestro", Rule("ex", "musica", EXPORT, Effect.DENY), now)
        refused { s.addException("ana", "ex", "coral", "ana", "hino", null, now) }
        refused { s.removeRule("ana", "ex", now) }
    }

    @Test fun localRuleIsNotInheritedAndMissingInheritanceDoesNotLeak() {
        val s = base.createGroup("maestro", "Sopranos", "coral", now, "sopranos")
            .addRule("maestro", Rule("a", "coral", LISTEN, Effect.DENY, inherit = false), now)
        assertEquals(RULE, s.reason(ask("ana", LISTEN)))
        assertEquals(NOT_SHARED, s.reason(ask("maestro", LISTEN, "sopranos")))
        val shared = s.share("maestro", "coral", "outra", now, inherit = true)
        assertTrue(shared.decide(ask("maestro", LISTEN, "sopranos", source = "outra"), now).allowed)
        assertEquals(RULE, shared.addRule("maestro", Rule("b", "musica", LISTEN, Effect.DENY), now)
            .reason(ask("maestro", LISTEN, "sopranos", source = "outra")))
    }

    @Test fun groupRestrictionDoesNotTouchThePersonalLibrary() {
        val s = base.addRule("maestro", Rule("a", "coral", LISTEN, Effect.DENY), now)
            .addBlock("maestro", SourceBlock("b", "drive", "coral"), now)
        assertEquals(PERSONAL, s.reason(ask("joao", EXPORT, group = null)))
    }

    @Test fun deviceBlockReachesPersonalLibraryAndEveryGroup() {
        val s = base.addBlock(PRINCIPAL, SourceBlock("b", "drive", profile = "joao", from = now + 10, until = now + 20), now)
        val personal = ask("joao", LISTEN, group = null)
        assertEquals(now + 10, s.decide(personal, now).until)
        assertEquals(SOURCE, s.reason(personal, now + 10))
        assertEquals(SOURCE, s.reason(ask("joao", LISTEN), now + 19))
        assertTrue(s.decide(personal, now + 20).allowed)
        assertTrue(s.decide(ask("ana", LISTEN), now + 10).allowed)
        refused { s.removeBlock("joao", "b", now) }
        refused { s.addBlock("joao", SourceBlock("c", "x", profile = "ana"), now) }
        assertEquals(INCOMPLETE, s.reason(AccessRequest("joao", LISTEN, track = "hino")))
    }

    @Test fun temporaryRoleAndFutureRuleLimitTheAnswer() {
        val s = base.setMember("maestro", "coral", "joao", Role.MEMBER, now + 100, now)
        assertEquals(now + 100, s.decide(ask("joao", LISTEN), now).until)
        assertEquals(NOT_MEMBER, s.reason(ask("joao", LISTEN), now + 100))
        val ruled = s.addRule("maestro", Rule("a", "coral", LISTEN, Effect.DENY, from = now + 30, until = now + 60), now)
        assertEquals(now + 30, ruled.decide(ask("joao", LISTEN), now).until)
        assertEquals(RULE, ruled.reason(ask("joao", LISTEN), now + 30))
        assertTrue(ruled.decide(ask("joao", LISTEN), now + 60).allowed)
        refused { s.setMember("maestro", "coral", "joao", Role.MEMBER, now, now) }
    }

    @Test fun approvalIsRevalidatedBeforeExecution() {
        val s = base.addRule("maestro", Rule("a", "coral", OFFLINE, Effect.APPROVAL), now)
        val request = ask("joao", OFFLINE)
        assertEquals(AccessStatus.NEEDS_APPROVAL, s.decide(request, now).status)
        val asked = s.askApproval(request, now, "p").askApproval(request, now)
        assertEquals(1, asked.approvals.size)
        refused { asked.decideApproval("joao", "p", true, null, now) }
        val approved = asked.decideApproval("ana", "p", true, now + 40, now)
        assertTrue(approved.decide(request, now).allowed)
        assertFalse(approved.decide(ask("joao", OFFLINE, track = "salmo"), now).allowed)
        assertFalse(approved.decide(request, now + 40).allowed)
        assertEquals(NOT_MEMBER, approved.removeMember("ana", "coral", "joao", now).reason(request))
        assertEquals(RULE, approved.addRule("ana", Rule("d", "coral", OFFLINE, Effect.DENY), now).reason(request))
    }

    @Test fun hierarchyRejectsCyclesAndFailsClosed() {
        refused { base.moveGroup("maestro", "musica", "coral", now) }
        refused { base.moveGroup("maestro", "coral", "coral", now) }
        val cycle = base.copy(groups = base.groups.map { if (it.id == "musica") it.copy(parent = "coral") else it })
        assertEquals(INVALID_GROUP, cycle.reason(ask("ana", LISTEN)))
        assertEquals(INVALID_GROUP, base.reason(ask("ana", LISTEN, "sumiu")))
        refused { base.deleteGroup("maestro", "musica", now) }
    }

    @Test fun nobodyEscalatesTheirOwnPower() {
        refused { base.setMember("ana", "coral", "ana", Role.OWNER, null, now) }
        refused { base.setMember("ana", "coral", "joao", Role.ADMIN, null, now) }
        refused { base.setMember("ana", "coral", "maestro", Role.GUEST, null, now) }
        refused { base.removeMember("ana", "coral", "maestro", now) }
        refused { base.setMember("joao", "coral", "bia", Role.GUEST, null, now) }
        refused { base.addRule("ana", Rule("x", "coral", EXPORT, Effect.ALLOW), now) }
        refused { base.addRule("ana", Rule("x", "coral", MANAGE_RULES, Effect.DENY, profile = "maestro"), now) }
        refused { base.addRule("maestro", Rule("x", "coral", MANAGE_RULES, Effect.DENY), now) }
        refused { base.removeMember("maestro", "coral", "maestro", now) }
    }

    @Test fun inviteWorksOnceAndIsIdempotent() {
        val s = base.createInvite("ana", "coral", Role.MEMBER, "ABCD-2345", now + 100, now, id = "i")
        assertFalse(s.toString().contains("ABCD"))
        val joined = s.acceptInvite("bia", "abcd2345", now)
        assertEquals(Role.MEMBER, joined.membership("bia", "coral", now)?.role)
        assertEquals(joined, joined.acceptInvite("bia", "ABCD2345", now))
        refused { joined.acceptInvite("caio", "ABCD2345", now) }
        refused { s.acceptInvite("bia", "ABCD2345", now + 100) }
        refused { s.acceptInvite("bia", "ERRADO", now) }
        refused { s.revokeInvite("ana", "i", now).acceptInvite("bia", "ABCD2345", now) }
        refused { joined.removeMember("ana", "coral", "bia", now).acceptInvite("bia", "ABCD2345", now) }
    }

    @Test fun inviteDiesWithTheInvitersRole() {
        val s = base.setMember("maestro", "coral", "ana", Role.ADMIN, now + 10, now)
            .createInvite("ana", "coral", Role.MEMBER, "CODIGO", now + 100, now)
        refused { s.acceptInvite("bia", "CODIGO", now + 10) }
        refused { base.createInvite("ana", "coral", Role.ADMIN, "OUTRO", now + 100, now) }
        refused { base.createInvite("joao", "coral", Role.GUEST, "OUTRO", now + 100, now) }
    }

    @Test fun fiveCopyTermsUseTheShortestDeadline() {
        val r = ask("joao", OFFLINE)
        val copy = SavedCopy(downloaded = now, confirmed = now + 50)
        fun AccessState.term(kind: CopyKind, value: Long, grace: Long? = null, track: String? = null) =
            setTerm("maestro", CopyTerm("t$kind$track", "coral", kind, value, grace, track = track), now)
        assertNull(base.term(CopyKind.UNLIMITED, 0).copyDeadline(r, copy))
        assertEquals(now + 150, base.term(CopyKind.RENEWABLE, 100).copyDeadline(r, copy))
        assertEquals(now + 100, base.term(CopyKind.AFTER_DOWNLOAD, 100).copyDeadline(r, copy))
        assertEquals(now + 70, base.term(CopyKind.FIXED, now + 70).copyDeadline(r, copy))
        assertEquals(now + 80, base.term(CopyKind.EVENT, now + 500, 30).copyDeadline(r, copy))
        assertEquals(now + 500, base.term(CopyKind.EVENT, now + 500).copyDeadline(r, copy))
        val both = base.term(CopyKind.RENEWABLE, 100).term(CopyKind.FIXED, now + 70, track = "hino")
        assertTrue(both.decideCopy(r, copy, now + 69).allowed)
        assertEquals(COPY_EXPIRED, both.decideCopy(r, copy, now + 70).reason)
        assertTrue(both.decideCopy(ask("joao", OFFLINE, group = null), copy, now + 9999).allowed)
    }
}
