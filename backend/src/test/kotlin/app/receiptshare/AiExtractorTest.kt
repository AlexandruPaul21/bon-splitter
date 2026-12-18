package app.receiptshare

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import javax.imageio.ImageIO

class AiExtractorTest {
    private val receiptJson = """
        {"store":"Carrefour","date":"2026-11-02","subtotal":2450,"discount":200,"wholeDiscount":100,
         "tax":0,"tip":0,"total":2150,
         "items":[{"description":"Croissants 4x","amount":1800,"discount":200},{"description":"Orange juice 1L","amount":650,"discount":0}]}
    """.trimIndent()

    @Test
    fun `clean json completion becomes a draft in cents`() {
        val edit = AiExtractor("http://example.invalid", "key", "gemini-test", 10).parseCompletion(receiptJson)!!
        assertEquals("Carrefour", edit.store)
        assertEquals("2026-11-02", edit.date.toString())
        assertEquals(2450, edit.subtotal)
        assertEquals(200, edit.discount)
        assertEquals(100, edit.wholeDiscount)
        assertEquals(2150, edit.total)
        assertEquals(2, edit.items.size)
        assertEquals("Croissants 4x", edit.items[0].description)
        assertEquals(1800, edit.items[0].amount)
        assertEquals(200, edit.items[0].discount)
        assertEquals(emptyList<Any>(), edit.items[0].shares)
        assertNull(edit.payerId)
    }

    @Test
    fun `prose and markdown fences around the json are stripped`() {
        val wrapped = "Sure, here is the receipt:\n```json\n$receiptJson\n```\nEnjoy!"
        val edit = AiExtractor("http://example.invalid", "key", "gemini-test", 10).parseCompletion(wrapped)!!
        assertEquals("Carrefour", edit.store)
        assertEquals(2, edit.items.size)
    }

    @Test
    fun `decimal money in major units is rejected`() {
        val extractor = AiExtractor("http://example.invalid", "key", "gemini-test", 10)
        assertNull(extractor.parseCompletion("""{"items":[{"description":"Milk","amount":12.49}]}"""))
        assertNull(extractor.parseCompletion("""{"total":21.50}"""))
    }

    @Test
    fun `string amounts are accepted and item discounts are clamped`() {
        val edit = AiExtractor("http://example.invalid", "key", "gemini-test", 10)
            .parseCompletion("""{"store":"A","items":[{"description":"Milk","amount":"1249","discount":5000},{"description":"Bad","amount":0}]}""")!!
        assertEquals(1, edit.items.size)
        assertEquals(1249, edit.items[0].amount)
        assertEquals(1249, edit.items[0].discount)
    }

    @Test
    fun `garbage completions are rejected`() {
        val extractor = AiExtractor("http://example.invalid", "key", "gemini-test", 10)
        assertNull(extractor.parseCompletion("I could not read this receipt."))
        assertNull(extractor.parseCompletion("{}"))
        assertNull(extractor.parseCompletion("[]"))
        assertNull(extractor.parseCompletion(""))
    }

    @Test
    fun `unconfigured extractor fails without touching the network`() {
        val outcome = AiExtractor("", "", "gemini-test", 10).extract(AiExtractor.Input.Text("receipt text"))
        assertTrue(outcome is AiExtractor.Outcome.Failure)
        assertTrue((outcome as AiExtractor.Outcome.Failure).reason.contains("not configured"))
    }

    @Test
    fun `configured extractor posts the openai chat shape and reads the completion`() = withServer(200, completionOf(receiptJson)) { request ->
        val extractor = AiExtractor("http://localhost:${request.port}/v1beta/openai/", "secret-key", "gemini-3.5-flash-lite", 15)
        val outcome = extractor.extract(AiExtractor.Input.Text("receipt text"))
        assertTrue(outcome is AiExtractor.Outcome.Success, "expected success, got $outcome")
        assertEquals("Carrefour", (outcome as AiExtractor.Outcome.Success).edit.store)
        assertEquals(1, request.bodies.size)
        assertEquals("Bearer secret-key", request.authorization())
        assertTrue(request.bodies[0].contains("\"model\":\"gemini-3.5-flash-lite\""))
        assertTrue(request.bodies[0].contains("\"role\":\"system\""))
        assertTrue(request.bodies[0].contains("\"role\":\"user\""))
        assertTrue(request.bodies[0].contains("receipt text"))
    }

    @Test
    fun `image inputs are sent as base64 data uris`() = withServer(200, completionOf(receiptJson)) { request ->
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
        val outcome = AiExtractor("http://localhost:${request.port}", "key", "model", 15)
            .extract(AiExtractor.Input.Images(listOf(AiExtractor.Input.ImagePart(jpeg, "image/jpeg"))))
        assertTrue(outcome is AiExtractor.Outcome.Success)
        assertTrue(request.bodies[0].contains("\"type\":\"image_url\""))
        assertTrue(request.bodies[0].contains("data:image/jpeg;base64,"))
    }

    @Test
    fun `http errors fail fast without a retry`() = withServer(401, """{"error":"invalid api key"}""") { request ->
        val outcome = AiExtractor("http://localhost:${request.port}", "bad-key", "model", 15)
            .extract(AiExtractor.Input.Text("text"))
        assertTrue(outcome is AiExtractor.Outcome.Failure)
        assertTrue((outcome as AiExtractor.Outcome.Failure).reason.contains("401"))
        assertEquals(1, request.bodies.size)
    }

    @Test
    fun `slow providers hit the clamped request timeout and fail with the configured reason`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            Thread.sleep(9_000)
            val bytes = completionOf(receiptJson).toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val outcome = AiExtractor("http://localhost:${server.address.port}", "key", "model", 1)
                .extract(AiExtractor.Input.Text("text"))
            assertTrue(outcome is AiExtractor.Outcome.Failure)
            assertTrue((outcome as AiExtractor.Outcome.Failure).reason.contains("timed out after 5s"), "got ${outcome.reason}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `unparseable completions are retried once with a stricter prompt`() = withServer(200, completionOf("totally not json")) { request ->
        val outcome = AiExtractor("http://localhost:${request.port}", "key", "model", 15)
            .extract(AiExtractor.Input.Text("text"))
        assertTrue(outcome is AiExtractor.Outcome.Failure)
        assertTrue((outcome as AiExtractor.Outcome.Failure).reason.contains("valid receipt JSON"))
        assertEquals(2, request.bodies.size)
        assertTrue(request.bodies[1].contains("Return raw JSON only"))
    }

    private class CapturedRequest(val port: Int, val bodies: MutableList<String>, private val auth: Array<String?>) {
        fun authorization(): String? = auth[0]
    }

    private fun completionOf(content: String): String {
        val root = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().createObjectNode()
        root.putArray("choices").addObject().putObject("message")
            .put("role", "assistant").put("content", content)
        return root.toString()
    }

    private fun withServer(status: Int, response: String, assert: (CapturedRequest) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bodies = mutableListOf<String>()
        val auth = arrayOfNulls<String>(1)
        server.createContext("/") { exchange ->
            bodies += exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            auth[0] = exchange.requestHeaders.getFirst("Authorization")
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            assert(CapturedRequest(server.address.port, bodies, auth))
        } finally {
            server.stop(0)
        }
    }
}
