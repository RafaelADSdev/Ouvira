package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.ouvira.access.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Respostas no formato de 003_organizations.sql. As regras do servidor são testadas em organizations.test.mjs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class OrganizationScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val calls = mutableListOf<Pair<String, JSONObject>>()
    private var profile = "p1"
    private var linked = true
    private var closed = 0
    private var asked = 0
    private var failure: Exception? = null
    private var gate: CompletableDeferred<Unit>? = null
    private val code = "0123456789abcdef0123456789abcdef"
    private var groups = listOf(group("g1", "Escola", null, "OWNER"), group("g2", "Coral", "g1", null))
    private var members = listOf(member("p1", "Dona", "OWNER", self = true), member("p2", "Ana", "MEMBER", editable = true, until = "2099-01-02T03:04:05.123456+00:00"))
    private var can = listOf("invite", "members", "subgroup")

    private fun group(id: String, name: String, parent: String?, role: String?) = JSONObject().put("id", id).put("name", name)
        .put("parent", parent ?: JSONObject.NULL).put("role", role ?: JSONObject.NULL).put("until", JSONObject.NULL).put("members", 2)
    private fun member(id: String, name: String, role: String, self: Boolean = false, editable: Boolean = false, until: String? = null) = JSONObject()
        .put("profile", id).put("name", name).put("role", role).put("until", until ?: JSONObject.NULL).put("expired", false).put("self", self).put("editable", editable)

    private suspend fun answer(method: String, body: JSONObject): JSONObject {
        calls += method to body
        if (method != "org_list" && method != "org_group") gate?.await()
        failure?.let { throw it }
        return when (method) {
            "org_list" -> JSONObject().put("groups", JSONArray(groups))
            "org_group" -> {
                val row = groups.first { it.getString("id") == body.getString("p_group") }
                val permissions = JSONObject()
                listOf("invite", "members", "subgroup", "leave", "delete").forEach { permissions.put(it, it in can) }
                JSONObject().put("id", row.get("id")).put("name", row.get("name")).put("parent", JSONObject.NULL).put("role", row.get("role"))
                    .put("authority", if (row.isNull("role")) "OWNER" else row.get("role")).put("can", permissions).put("members", JSONArray(members))
                    .put("invites", JSONArray(listOf(JSONObject().put("id", "i1").put("role", "GUEST").put("until", "2099-01-01T00:00:00+00:00").put("used", 0).put("uses", 1))))
            }
            "org_create" -> JSONObject().put("id", "g3").also { groups = groups + group("g3", body.getString("p_name"), null, "OWNER") }
            "org_invite" -> JSONObject().put("code", code)
            "org_uninvite" -> JSONObject().put("revoked", true)
            "org_accept" -> JSONObject().put("id", "g1").put("name", "Escola")
            "org_role" -> JSONObject().put("role", body.getString("p_role")).put("until", JSONObject.NULL)
            "org_remove" -> JSONObject().put("removed", 2).also { members = members.filter { it.getString("profile") != body.getString("p_member") } }
            else -> error(method)
        }
    }

    private fun panel() = OrgPanel { if (linked) OrgLink(profile, "d1", ::answer) else null }
    private fun open() {
        val panel = panel()
        compose.setContent { MaterialTheme { OrganizationContent(panel, { closed++ }) { asked++ } } }
        compose.waitForIdle()
    }
    private fun tap(text: String) { compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick(); compose.waitForIdle() }
    private fun confirm(text: String) { compose.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog())).performClick(); compose.waitForIdle() }
    private fun shown(text: String) = compose.onNodeWithText(text, substring = true).assertExists()
    private fun sent(method: String) = calls.filter { it.first == method }.map { it.second }

    @Test fun withoutLinkOffersSyncAndShowsNoGroups() {
        linked = false
        open()
        compose.onNodeWithText("Criar organização").assertDoesNotExist()
        tap("Vincular aparelho")
        assertEquals(1, asked)
        assertTrue(calls.isEmpty())
    }

    @Test fun createsOnceEvenWithTwoTaps() {
        open()
        shown("Gerencia pelo grupo superior")
        tap("Criar organização")
        compose.onNode(hasSetTextAction()).performTextInput("Família")
        gate = CompletableDeferred()
        val button = compose.onNode(hasText("Criar") and hasClickAction())
        button.performClick(); button.performClick()
        compose.waitForIdle()
        gate!!.complete(Unit)
        compose.waitForIdle()
        assertEquals("Família", sent("org_create").single().getString("p_name"))
        assertTrue(sent("org_create").single().isNull("p_parent"))
        shown("Grupo Família criado.")
        compose.onNode(hasText("Família") and hasClickAction()).assertExists()
    }

    @Test fun invitesAndRevokesInvite() {
        open()
        tap("Escola")
        tap("Revogar")
        confirm("Revogar")
        assertEquals("i1", sent("org_uninvite").single().getString("p_invite"))
        tap("Convidar")
        tap("Criar convite")
        val body = sent("org_invite").single()
        assertEquals(listOf("g1", "MEMBER", 1, 1), listOf(body.get("p_group"), body.get("p_role"), body.get("p_days"), body.get("p_uses")))
        shown(code.chunked(4).joinToString("-"))
    }

    @Test fun changesRoleKeepingDeadlineAndRemovesFromSubgroups() {
        open()
        tap("Escola")
        compose.onNode(hasText("Dona") and hasClickAction()).assertDoesNotExist()
        tap("Ana")
        tap("Salvar")
        val role = sent("org_role").single()
        assertEquals("p2", role.getString("p_member"))
        assertTrue(role.has("p_days") && role.isNull("p_days"))
        tap("Ana")
        tap("Remover participante")
        confirm("Remover")
        assertTrue(sent("org_remove").single().getBoolean("p_deep"))
        shown("Ana não participa mais de Escola.")
        compose.onNode(hasText("Ana") and hasClickAction()).assertDoesNotExist()
    }

    @Test fun hidesManagementWithoutPermission() {
        groups = listOf(group("g1", "Escola", null, "MEMBER"))
        members = listOf(member("p1", "Bia", "MEMBER", self = true))
        can = listOf("leave")
        open()
        tap("Escola")
        for (text in listOf("Convidar", "Criar subgrupo", "Excluir grupo", "Revogar")) compose.onNodeWithText(text).assertDoesNotExist()
        tap("Sair do grupo")
        confirm("Sair")
        assertEquals("p1", sent("org_remove").single().getString("p_member"))
        assertFalse(sent("org_remove").single().getBoolean("p_deep"))
    }

    @Test fun acceptsOnlyCompleteCodeAndReportsRefusal() {
        open()
        tap("Usar convite")
        val button = compose.onNode(hasText("Entrar no grupo") and hasClickAction())
        compose.onNode(hasSetTextAction()).performTextInput("0123-4567")
        button.assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(code.uppercase().chunked(4).joinToString("-"))
        failure = CloudFailure("Pedido recusado.")
        tap("Entrar no grupo")
        assertEquals(code, sent("org_accept").single().getString("p_code"))
        shown("Pedido recusado.")
        compose.onNodeWithText("Você entrou", substring = true).assertDoesNotExist()
        failure = null
        compose.onNodeWithText("Tentar de novo").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Tentar de novo").assertDoesNotExist()
    }

    @Test fun refusalClearsScreenButLostConnectionKeepsIt() = runBlocking {
        val panel = panel()
        panel.load("g1")
        assertEquals(Role.OWNER, panel.detail?.authority)
        assertEquals(4070908800000L, panel.detail?.invites?.single()?.until)
        failure = IOException("fim")
        panel.load("g1")
        assertNotNull(panel.detail); assertTrue(panel.error.isNotEmpty())
        failure = CloudFailure("Acesso recusado.")
        panel.load("g1")
        assertNull(panel.detail); assertNull(panel.groups); assertEquals("Acesso recusado.", panel.error)
        assertFalse(panel.busy)
    }

    @Test fun actionPreparedForAnotherProfileIsNotSent() = runBlocking {
        val panel = panel()
        panel.load("g1")
        profile = "p9"
        assertFalse(panel.act { it.delete("g1"); "Excluído" })
        assertEquals("A conta ou o perfil mudou. Confira antes de continuar.", panel.note)
        assertTrue(sent("org_delete").isEmpty())
        assertNull(panel.detail)
    }

    @Test fun treeKeepsEveryVisibleGroupAndToleratesCycle() {
        fun g(id: String, parent: String?) = OrgGroup(id, id, parent, Role.OWNER, null, 1)
        assertEquals(listOf("a" to 0, "c" to 1, "d" to 2, "b" to 0), orgTree(listOf(g("c", "a"), g("a", null), g("d", "c"), g("b", "oculto"))).map { it.first.id to it.second })
        assertTrue(orgTree(listOf(g("x", "y"), g("y", "x"))).isEmpty())
        assertNull(orgCode("0123")); assertNull(orgCode("g".repeat(32))); assertEquals(code, orgCode(" ${code.uppercase()}\n"))
    }
}
