package app.receiptshare

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.mock.web.MockHttpSession
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.annotation.DirtiesContext
import java.nio.file.Files
import java.util.Base64

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class ReceiptFlowTest @Autowired constructor(private val mvc: MockMvc, private val json: ObjectMapper) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun dataDir(registry: DynamicPropertyRegistry) {
            registry.add("receipt-share.data-dir") { Files.createTempDirectory("receipt-share-test-").toString() }
            // A local env.properties may configure real AI credentials; keep tests offline.
            registry.add("receipt-share.ai.base-url") { "" }
            registry.add("receipt-share.ai.api-key") { "" }
        }
    }

    @Test
    fun `private drafts require auth and only confirmed receipts change balances`() {
        mvc.perform(get("/api/groups")).andExpect(status().isUnauthorized)
        mvc.perform(post("/api/auth/setup").contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}""")).andExpect(status().isForbidden)

        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        val first = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isOk).andReturn()
        val aliceId = json.readTree(first.response.contentAsString)["members"][0]["id"].asText()
        val second = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Bob"}"""))
            .andExpect(status().isOk).andReturn()
        val bobId = json.readTree(second.response.contentAsString)["members"][1]["id"].asText()
        mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isConflict)
        val draft = mvc.perform(post("/api/groups/$groupId/receipts").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val receiptId = json.readTree(draft.response.contentAsString)["id"].asText()
        val before = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(0, json.readTree(before.response.contentAsString)["members"].sumOf { it["balance"].asInt() })
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(session).with(csrf())).andExpect(status().isBadRequest)
        val edit = """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":0,"tip":0,"total":1000,"payerId":"$aliceId",
            "items":[{"description":"Coffee","amount":1000,"mode":"PERCENT","shares":[{"memberId":"$aliceId","value":5000},{"memberId":"$bobId","value":5000}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(session).with(csrf())).andExpect(status().isOk)
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk)
        val balances = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        val tree = json.readTree(balances.response.contentAsString)
        assertEquals(500, tree["members"][0]["balance"].asInt())
        assertEquals(-500, tree["members"][1]["balance"].asInt())
        assertEquals(500, tree["settlements"][0]["amount"].asInt())
        mvc.perform(get("/api/receipts/$receiptId/file").session(session)).andExpect(status().isNotFound)
    }

    @Test
    fun `groups can be renamed and invalid names are rejected`() {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        mvc.perform(put("/api/groups/$groupId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Summer getaway"}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.name").value("Summer getaway"))
        mvc.perform(get("/api/groups").session(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].name").value("Summer getaway"))
        mvc.perform(put("/api/groups/$groupId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"   "}""")).andExpect(status().isBadRequest)
        mvc.perform(put("/api/groups/missing").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Whatever"}""")).andExpect(status().isNotFound)
    }

    @Test
    fun `confirmed receipts can be edited until paid`() {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        val first = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isOk).andReturn()
        val aliceId = json.readTree(first.response.contentAsString)["members"][0]["id"].asText()
        val second = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Bob"}"""))
            .andExpect(status().isOk).andReturn()
        val bobId = json.readTree(second.response.contentAsString)["members"][1]["id"].asText()
        val draft = mvc.perform(post("/api/groups/$groupId/receipts").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val receiptId = json.readTree(draft.response.contentAsString)["id"].asText()
        fun edit(amount: Long, alice: Long, bob: Long) = """{"store":"Market","date":"2026-11-04","subtotal":$amount,"discount":0,"tax":0,"tip":0,"total":$amount,"payerId":"$aliceId",
            "items":[{"description":"Coffee","amount":$amount,"mode":"AMOUNT","shares":[{"memberId":"$aliceId","value":$alice},{"memberId":"$bobId","value":$bob}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit(1_000, 500, 500)))
            .andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(session).with(csrf())).andExpect(status().isOk)

        val edited = mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit(1_000, 400, 600)))
            .andExpect(status().isOk).andReturn()
        assertEquals("CONFIRMED", json.readTree(edited.response.contentAsString)["status"].asText())
        val balances = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        val alice = json.readTree(balances.response.contentAsString)["members"].first { it["memberId"].asText() == aliceId }
        val bob = json.readTree(balances.response.contentAsString)["members"].first { it["memberId"].asText() == bobId }
        assertEquals(600, alice["balance"].asInt())
        assertEquals(-600, bob["balance"].asInt())
    }

    @Test
    fun `marking payments done moves confirmed receipts to paid and clears balances`() {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        val first = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isOk).andReturn()
        val aliceId = json.readTree(first.response.contentAsString)["members"][0]["id"].asText()
        val second = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Bob"}"""))
            .andExpect(status().isOk).andReturn()
        val bobId = json.readTree(second.response.contentAsString)["members"][1]["id"].asText()
        val draft = mvc.perform(post("/api/groups/$groupId/receipts").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val receiptId = json.readTree(draft.response.contentAsString)["id"].asText()
        val edit = """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":0,"tip":0,"total":1000,"payerId":"$aliceId",
            "items":[{"description":"Coffee","amount":1000,"mode":"AMOUNT","shares":[{"memberId":"$aliceId","value":500},{"memberId":"$bobId","value":500}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(session).with(csrf())).andExpect(status().isOk)

        val before = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(1000, json.readTree(before.response.contentAsString)["members"].sumOf { kotlin.math.abs(it["balance"].asInt()) })

        mvc.perform(post("/api/groups/$groupId/receipts/paid").session(session).with(csrf()))
            .andExpect(status().isOk)
        val receipts = mvc.perform(get("/api/groups/$groupId/receipts").session(session)).andExpect(status().isOk).andReturn()
        assertEquals("PAID", json.readTree(receipts.response.contentAsString)[0]["status"].asText())
        val after = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(0, json.readTree(after.response.contentAsString)["members"].sumOf { it["balance"].asInt() })
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isConflict)
        mvc.perform(delete("/api/receipts/$receiptId").session(session).with(csrf()))
            .andExpect(status().isConflict)
    }

    @Test
    fun `unpaid receipts can be deleted and drop out of balances`() {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        val first = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isOk).andReturn()
        val aliceId = json.readTree(first.response.contentAsString)["members"][0]["id"].asText()
        val second = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Bob"}"""))
            .andExpect(status().isOk).andReturn()
        val bobId = json.readTree(second.response.contentAsString)["members"][1]["id"].asText()

        val draft = mvc.perform(post("/api/groups/$groupId/receipts").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val draftId = json.readTree(draft.response.contentAsString)["id"].asText()
        mvc.perform(delete("/api/receipts/$draftId").session(session).with(csrf()))
            .andExpect(status().isOk)
        mvc.perform(delete("/api/receipts/$draftId").session(session).with(csrf()))
            .andExpect(status().isNotFound)

        val confirmed = mvc.perform(post("/api/groups/$groupId/receipts").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val receiptId = json.readTree(confirmed.response.contentAsString)["id"].asText()
        val edit = """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":0,"tip":0,"total":1000,"payerId":"$aliceId",
            "items":[{"description":"Coffee","amount":1000,"mode":"AMOUNT","shares":[{"memberId":"$aliceId","value":500},{"memberId":"$bobId","value":500}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(session).with(csrf())).andExpect(status().isOk)
        val before = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(1000, json.readTree(before.response.contentAsString)["members"].sumOf { kotlin.math.abs(it["balance"].asInt()) })

        mvc.perform(delete("/api/receipts/$receiptId").session(session).with(csrf()))
            .andExpect(status().isOk)
        val receipts = mvc.perform(get("/api/groups/$groupId/receipts").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(0, json.readTree(receipts.response.contentAsString).size())
        val after = mvc.perform(get("/api/groups/$groupId/balances").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(0, json.readTree(after.response.contentAsString)["members"].sumOf { kotlin.math.abs(it["balance"].asInt()) })
    }

    @Test
    fun `ai uploads fall back to local extraction when ai is not configured`() {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        val session = setup.request.session as MockHttpSession
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Home","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}""")).andExpect(status().isOk)
        mvc.perform(get("/api/extraction/ai-status")).andExpect(status().isUnauthorized)
        val status = mvc.perform(get("/api/extraction/ai-status").session(session)).andExpect(status().isOk).andReturn()
        assertEquals(false, json.readTree(status.response.contentAsString)["configured"].asBoolean())
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==")
        val file = MockMultipartFile("file", "receipt.png", "image/png", png)
        val draft = mvc.perform(multipart("/api/groups/$groupId/receipts").file(file)
            .param("mode", "ai").session(session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        assertTrue(json.readTree(draft.response.contentAsString)["extractionNote"].asText().contains("AI mode is not configured"))
    }

    private fun signedInSession(): MockHttpSession {
        val setup = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"password":"long organizer password"}"""))
            .andExpect(status().isOk).andReturn()
        return setup.request.session as MockHttpSession
    }

    private data class Scene(val session: MockHttpSession, val groupId: String, val aliceId: String, val bobId: String)

    private fun scene(): Scene {
        val session = signedInSession()
        val group = mvc.perform(post("/api/groups").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Team dinner","currency":"EUR"}"""))
            .andExpect(status().isOk).andReturn()
        val groupId = json.readTree(group.response.contentAsString)["id"].asText()
        val first = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Alice"}"""))
            .andExpect(status().isOk).andReturn()
        val aliceId = json.readTree(first.response.contentAsString)["members"][0]["id"].asText()
        val second = mvc.perform(post("/api/groups/$groupId/members").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Bob"}"""))
            .andExpect(status().isOk).andReturn()
        val bobId = json.readTree(second.response.contentAsString)["members"][1]["id"].asText()
        return Scene(session, groupId, aliceId, bobId)
    }

    private fun editedDraft(scene: Scene): String {
        val draft = mvc.perform(post("/api/groups/${scene.groupId}/receipts").session(scene.session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        val receiptId = json.readTree(draft.response.contentAsString)["id"].asText()
        val edit = """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":100,"tip":0,"total":1100,"payerId":"${scene.aliceId}",
            "items":[{"description":"Coffee","amount":600,"mode":"AMOUNT","shares":[{"memberId":"${scene.aliceId}","value":600}]},
            {"description":"Cake","amount":400,"mode":"PERCENT","shares":[{"memberId":"${scene.aliceId}","value":2500},{"memberId":"${scene.bobId}","value":7500}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk)
        return receiptId
    }

    private fun confirmedReceipt(scene: Scene): Pair<String, String> {
        val receiptId = editedDraft(scene)
        val confirmed = mvc.perform(post("/api/receipts/$receiptId/confirm").session(scene.session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        return receiptId to json.readTree(confirmed.response.contentAsString)["shareToken"].asText()
    }

    @Test
    fun `drafts have no share token and confirming mints one`() {
        val scene = scene()
        val receiptId = editedDraft(scene)
        val draft = mvc.perform(get("/api/receipts/$receiptId").session(scene.session)).andExpect(status().isOk).andReturn()
        // application.yml serializes with non_null inclusion, so a null token is absent.
        val draftToken = json.readTree(draft.response.contentAsString)["shareToken"]
        assertTrue(draftToken == null || draftToken.isNull)
        val (_, token) = confirmedReceipt(scene)
        assertTrue(token.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    }

    @Test
    fun `share links are public and expose the reconciled split without extraction details`() {
        val scene = scene()
        val (_, token) = confirmedReceipt(scene)
        val shared = mvc.perform(get("/api/share/$token")).andExpect(status().isOk).andReturn()
        val body = shared.response.contentAsString
        val tree = json.readTree(body)
        assertEquals("Team dinner", tree["groupName"].asText())
        assertEquals("EUR", tree["currency"].asText())
        assertEquals("Market", tree["store"].asText())
        assertEquals("Alice", tree["payerName"].asText())
        assertEquals(1100, tree["total"].asLong())
        assertTrue(!tree["hasFile"].asBoolean())
        assertTrue(!body.contains("extractionNote"))
        val participants = tree["participants"]
        assertEquals(2, participants.size())
        assertEquals(1100, participants.sumOf { it["amount"].asLong() })
        participants.forEach { participant ->
            assertTrue(participant["percentBp"].isNumber)
            assertTrue(participant["name"].asText().isNotBlank())
        }
        val alice = participants.first { it["name"].asText() == "Alice" }
        assertEquals(770, alice["amount"].asLong())
        assertEquals(7000, alice["percentBp"].asLong())
        assertTrue(alice["isPayer"].asBoolean())
        assertEquals(listOf("Coffee", "Cake"), alice["items"].map { it["description"].asText() })
        assertEquals(600, alice["items"][0]["amount"].asLong())
        assertEquals(600, alice["items"][0]["total"].asLong())
        assertEquals(10000, alice["items"][0]["percentBp"].asLong())
        assertEquals(100, alice["items"][1]["amount"].asLong())
        assertEquals(400, alice["items"][1]["total"].asLong())
        assertEquals(2500, alice["items"][1]["percentBp"].asLong())
        val bob = participants.first { it["name"].asText() == "Bob" }
        assertEquals(330, bob["amount"].asLong())
        assertEquals(3000, bob["percentBp"].asLong())
        assertEquals(listOf("Cake"), bob["items"].map { it["description"].asText() })
        assertEquals(300, bob["items"][0]["amount"].asLong())
        assertEquals(400, bob["items"][0]["total"].asLong())
        assertEquals(7500, bob["items"][0]["percentBp"].asLong())
        val items = tree["items"]
        val coffee = items.first { it["description"].asText() == "Coffee" }["participants"]
        val coffeeAlice = coffee.first { it["name"].asText() == "Alice" }
        assertEquals(600, coffeeAlice["amount"].asLong())
        assertTrue(coffeeAlice["shareBp"] == null || coffeeAlice["shareBp"].isNull)
        val cake = items.first { it["description"].asText() == "Cake" }["participants"]
        val cakeAlice = cake.first { it["name"].asText() == "Alice" }
        assertEquals(2500, cakeAlice["shareBp"].asLong())
        val cakeBob = cake.first { it["name"].asText() == "Bob" }
        assertEquals(300, cakeBob["amount"].asLong())
        assertEquals(7500, cakeBob["shareBp"].asLong())
    }

    @Test
    fun `unconfirmed receipts have no token and unknown tokens are not found`() {
        val scene = scene()
        val receiptId = editedDraft(scene)
        val draft = mvc.perform(get("/api/receipts/$receiptId").session(scene.session)).andExpect(status().isOk).andReturn()
        val draftToken = json.readTree(draft.response.contentAsString)["shareToken"]
        assertTrue(draftToken == null || draftToken.isNull)
        mvc.perform(get("/api/share/11111111-2222-3333-4444-555555555555")).andExpect(status().isNotFound)
        mvc.perform(get("/api/share/$receiptId")).andExpect(status().isNotFound)
        mvc.perform(get("/api/share/$receiptId/file")).andExpect(status().isNotFound)
    }

    @Test
    fun `share file endpoint is not found when the receipt has no file`() {
        val scene = scene()
        val (_, token) = confirmedReceipt(scene)
        mvc.perform(get("/api/share/$token/file")).andExpect(status().isNotFound)
    }

    @Test
    fun `the private api stays authenticated while share routes are public`() {
        val scene = scene()
        val (_, token) = confirmedReceipt(scene)
        mvc.perform(get("/api/groups")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/groups/${scene.groupId}/receipts")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/share/$token")).andExpect(status().isOk)
    }

    private fun halfSplitEdit(scene: Scene, payerId: String) =
        """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":0,"tip":0,"total":1000,"payerId":"$payerId",
            "items":[{"description":"Coffee","amount":1000,"mode":"AMOUNT","shares":[{"memberId":"${scene.aliceId}","value":500},{"memberId":"${scene.bobId}","value":500}]}]}"""

    private fun newDraft(scene: Scene): String {
        val draft = mvc.perform(post("/api/groups/${scene.groupId}/receipts").session(scene.session).with(csrf()))
            .andExpect(status().isOk).andReturn()
        return json.readTree(draft.response.contentAsString)["id"].asText()
    }

    @Test
    fun `a person who never appeared on a receipt is removed immediately`() {
        val scene = scene()
        val carol = mvc.perform(post("/api/groups/${scene.groupId}/members").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"Carol"}""")).andExpect(status().isOk).andReturn()
        val carolId = json.readTree(carol.response.contentAsString)["members"][2]["id"].asText()

        mvc.perform(delete("/api/groups/${scene.groupId}/members/$carolId").session(scene.session).with(csrf()))
            .andExpect(status().isOk)
        val group = mvc.perform(get("/api/groups").session(scene.session)).andExpect(status().isOk).andReturn()
        assertEquals(2, json.readTree(group.response.contentAsString)[0]["members"].size())
        mvc.perform(delete("/api/groups/${scene.groupId}/members/$carolId").session(scene.session).with(csrf()))
            .andExpect(status().isNotFound)
    }

    @Test
    fun `removing a person from a confirmed receipt rebalances the remaining shares`() {
        val scene = scene()
        val receiptId = newDraft(scene)
        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(halfSplitEdit(scene, scene.aliceId))).andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(scene.session).with(csrf())).andExpect(status().isOk)

        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.bobId}").session(scene.session).with(csrf()))
            .andExpect(status().isOk)
        val receipt = mvc.perform(get("/api/receipts/$receiptId").session(scene.session)).andExpect(status().isOk).andReturn()
        val shares = json.readTree(receipt.response.contentAsString)["items"][0]["shares"]
        assertEquals(1, shares.size())
        assertEquals(scene.aliceId, shares[0]["memberId"].asText())
        assertEquals(1000, shares[0]["value"].asInt())
        val balances = mvc.perform(get("/api/groups/${scene.groupId}/balances").session(scene.session)).andExpect(status().isOk).andReturn()
        val members = json.readTree(balances.response.contentAsString)["members"]
        assertEquals(1, members.size())
        assertEquals(0, members[0]["balance"].asInt(), "Alice fronted the money and now owes her own share, so she nets zero")
    }

    @Test
    fun `removing a person from a draft drops them from the unfinished receipt`() {
        val scene = scene()
        val receiptId = newDraft(scene)
        val edit = """{"store":"Market","date":"2026-11-04","subtotal":1000,"discount":0,"tax":0,"tip":0,"total":1000,"payerId":"${scene.aliceId}",
            "items":[{"description":"Coffee","amount":600,"mode":"AMOUNT","shares":[{"memberId":"${scene.aliceId}","value":600}]},
            {"description":"Cake","amount":400,"mode":"AMOUNT","shares":[{"memberId":"${scene.aliceId}","value":200},{"memberId":"${scene.bobId}","value":200}]}]}"""
        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(edit)).andExpect(status().isOk)

        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.bobId}").session(scene.session).with(csrf()))
            .andExpect(status().isOk)
        val receipt = mvc.perform(get("/api/receipts/$receiptId").session(scene.session)).andExpect(status().isOk).andReturn()
        val tree = json.readTree(receipt.response.contentAsString)
        assertEquals("DRAFT", tree["status"].asText())
        val cakeShares = tree["items"][1]["shares"]
        assertEquals(1, cakeShares.size())
        assertEquals(scene.aliceId, cakeShares[0]["memberId"].asText())
        val balances = mvc.perform(get("/api/groups/${scene.groupId}/balances").session(scene.session)).andExpect(status().isOk).andReturn()
        assertEquals(1, json.readTree(balances.response.contentAsString)["members"].size(), "The removed person leaves the group and the balances")
    }

    @Test
    fun `a confirmed receipt payer cannot be removed until the payer is reassigned`() {
        val scene = scene()
        val receiptId = newDraft(scene)
        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(halfSplitEdit(scene, scene.aliceId))).andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(scene.session).with(csrf())).andExpect(status().isOk)

        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.aliceId}").session(scene.session).with(csrf()))
            .andExpect(status().isConflict)
        val group = mvc.perform(get("/api/groups").session(scene.session)).andExpect(status().isOk).andReturn()
        assertEquals(2, json.readTree(group.response.contentAsString)[0]["members"].size())

        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(halfSplitEdit(scene, scene.bobId))).andExpect(status().isOk)
        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.aliceId}").session(scene.session).with(csrf()))
            .andExpect(status().isOk)
        val balances = mvc.perform(get("/api/groups/${scene.groupId}/balances").session(scene.session)).andExpect(status().isOk).andReturn()
        val members = json.readTree(balances.response.contentAsString)["members"]
        assertEquals(1, members.size())
        assertEquals(scene.bobId, members[0]["memberId"].asText())
        assertEquals(0, members[0]["balance"].asInt())
    }

    @Test
    fun `a person on a paid receipt cannot be removed`() {
        val scene = scene()
        val receiptId = newDraft(scene)
        mvc.perform(put("/api/receipts/$receiptId").session(scene.session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content(halfSplitEdit(scene, scene.aliceId))).andExpect(status().isOk)
        mvc.perform(post("/api/receipts/$receiptId/confirm").session(scene.session).with(csrf())).andExpect(status().isOk)
        mvc.perform(post("/api/groups/${scene.groupId}/receipts/paid").session(scene.session).with(csrf())).andExpect(status().isOk)

        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.bobId}").session(scene.session).with(csrf()))
            .andExpect(status().isConflict)
        mvc.perform(delete("/api/groups/${scene.groupId}/members/${scene.aliceId}").session(scene.session).with(csrf()))
            .andExpect(status().isConflict)
    }
}
