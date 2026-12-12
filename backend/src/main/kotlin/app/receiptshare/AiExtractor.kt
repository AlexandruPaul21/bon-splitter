package app.receiptshare

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.util.Base64

// Optional "AI mode": sends the receipt text or image to any OpenAI-compatible
// chat-completions endpoint (for example Gemini's /v1beta/openai base URL) and gets a
// draft back. Works for any store, language, and currency, unlike the keyword-driven
// ReceiptParser. Every failure resolves to Outcome.Failure so the caller can fall back
// to the classic local OCR pipeline; AI mode never fails an upload.
@Service
class AiExtractor(
    @Value("\${receipt-share.ai.base-url:}") private val baseUrl: String,
    @Value("\${receipt-share.ai.api-key:}") private val apiKey: String,
    @Value("\${receipt-share.ai.model:gemini-3.5-flash}") val model: String,
    @Value("\${receipt-share.ai.timeout-seconds:60}") private val timeoutSeconds: Long
) {
    val configured: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    sealed interface Input {
        data class Text(val text: String) : Input
        /** Receipt pages as encoded images, most-informative first. */
        data class ImagePart(val bytes: ByteArray, val mediaType: String)
        data class Images(val images: List<ImagePart>) : Input
    }

    sealed interface Outcome {
        data class Success(val edit: ReceiptEdit) : Outcome
        data class Failure(val reason: String) : Outcome
    }

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        // The API key is deliberately never logged.
        log.info("AI extraction {}: base-url='{}', model='{}', timeout={}s",
            if (configured) "ENABLED" else "DISABLED (set RECEIPT_AI_BASE_URL and RECEIPT_AI_API_KEY)",
            baseUrl.ifBlank { "<not set>" }, model, timeoutSeconds)
    }

    private val mapper: ObjectMapper = jacksonObjectMapper()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val client: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }

    fun extract(input: Input): Outcome {
        if (!configured) {
            log.warn("AI extraction requested but this server has no AI provider configured")
            return Outcome.Failure("AI mode is not configured on this server")
        }
        log.debug("AI extraction starting with input: {}", describe(input))
        var failure = Outcome.Failure("the AI model returned no usable data")
        // A second attempt with a stricter reminder covers the usual "sure, here is your
        // JSON" wrapped in prose or markdown fences, without re-billing transport errors.
        for (attempt in 0..1) {
            val (content, transportFailure) = complete(input, strict = attempt > 0)
            if (transportFailure != null) {
                log.warn("AI extraction attempt {} failed: {}", attempt + 1, transportFailure.reason)
                return transportFailure
            }
            if (content != null) log.debug("AI completion ({} chars): {}", content.length, content.take(2_000))
            val edit = content?.let { parseCompletion(it) }
            if (edit != null) {
                log.info("AI extraction succeeded: store='{}', date={}, items={}, subtotal={}, total={}",
                    edit.store, edit.date, edit.items.size, edit.subtotal, edit.total)
                return Outcome.Success(edit)
            }
            log.info("AI completion was not usable receipt JSON; {}",
                if (attempt == 0) "retrying with a stricter prompt" else "giving up, falling back to local OCR")
            failure = Outcome.Failure("the AI model did not return valid receipt JSON")
        }
        return failure
    }

    private fun describe(input: Input): String = when (input) {
        is Input.Text -> "text (${input.text.length} chars)"
        is Input.Images -> "${input.images.size} image(s), ${input.images.sumOf { it.bytes.size }} bytes encoded"
    }

    private fun complete(input: Input, strict: Boolean): Pair<String?, Outcome.Failure?> {
        val body = mapper.createObjectNode()
        body.put("model", model.trim())
        body.put("temperature", 0)
        val messages = body.putArray("messages")
        messages.addObject().put("role", "system").put("content", if (strict) "$SYSTEM_PROMPT\nReturn raw JSON only, with no markdown fences or commentary." else SYSTEM_PROMPT)
        val user = messages.addObject().put("role", "user")
        when (input) {
            is Input.Text -> user.put("content", "Extract this receipt:\n\n${input.text.take(30_000)}")
            is Input.Images -> {
                val parts = user.putArray("content")
                parts.addObject().put("type", "text").put("text", "Extract this receipt from the image.")
                input.images.forEach { part ->
                    parts.addObject().put("type", "image_url")
                        .putObject("image_url")
                        .put("url", "data:${part.mediaType};base64,${Base64.getEncoder().encodeToString(part.bytes)}")
                }
            }
        }
        val payload = body.toString()
        val url = "${baseUrl.trimEnd('/')}/chat/completions"
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSeconds.coerceIn(5, 300)))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        log.debug("POST {} model='{}' temperature=0 payload={} bytes strict={}", url, model.trim(), payload.length, strict)
        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                val excerpt = oneLine(response.body().orEmpty(), 400)
                log.warn("AI chat request to {} (model '{}') returned HTTP {}: {}", url, model.trim(), response.statusCode(), excerpt.ifBlank { "<empty body>" })
                val detail = if (excerpt.isBlank()) "" else ": $excerpt"
                return null to Outcome.Failure("the AI service replied with HTTP ${response.statusCode()} for model \"${model.trim()}\"$detail")
            }
            log.debug("AI chat request to {} returned HTTP {}", url, response.statusCode())
            val content = mapper.readTree(response.body()).path("choices").path(0).path("message").path("content")
            if (!content.isTextual || content.asText().isBlank()) {
                log.warn("AI response contained no message content: {}", oneLine(response.body().orEmpty(), 400).ifBlank { "<empty body>" })
                null to Outcome.Failure("the AI service returned no text")
            } else content.asText() to null
        } catch (error: java.net.http.HttpTimeoutException) {
            log.warn("AI request to {} timed out after {}s", url, timeoutSeconds, error)
            null to Outcome.Failure("the AI service timed out after ${timeoutSeconds.coerceIn(5, 300)}s")
        } catch (error: java.io.IOException) {
            log.warn("AI request to {} could not be delivered: {}", url, error.toString(), error)
            null to Outcome.Failure("the AI service could not be reached (${error.javaClass.simpleName})")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            log.warn("AI request to {} was interrupted", url, error)
            null to Outcome.Failure("the AI request was interrupted")
        } catch (error: Exception) {
            log.error("Unexpected error while calling the AI service at {}", url, error)
            null to Outcome.Failure("the AI response could not be read (${error.javaClass.simpleName})")
        }
    }

    private fun oneLine(value: String, limit: Int): String = value.replace(Regex("\\s+"), " ").trim().take(limit)

    internal fun parseCompletion(raw: String): ReceiptEdit? {
        val json = extractJsonObject(raw) ?: return null
        val root = try { mapper.readTree(json) } catch (_: Exception) { return null }
        if (!root.isObject) return null
        val items = mutableListOf<ReceiptItem>()
        val itemsNode = root.path("items")
        if (itemsNode.isArray) for (node in itemsNode) {
            if (items.size >= 200) break
            val description = text(node.path("description")).trim().take(160)
            val amount = cents(node.path("amount")) ?: continue
            if (description.isBlank() || amount <= 0L) continue
            val discount = (cents(node.path("discount")) ?: 0L).coerceIn(0L, amount)
            items += ReceiptItem(description = description, amount = amount, discount = discount)
        }
        val store = text(root.path("store")).trim().take(160)
        val subtotal = cents(root.path("subtotal")) ?: 0L
        val discount = cents(root.path("discount")) ?: 0L
        val wholeDiscount = cents(root.path("wholeDiscount")) ?: 0L
        val tax = cents(root.path("tax")) ?: 0L
        val tip = cents(root.path("tip")) ?: 0L
        val total = cents(root.path("total")) ?: 0L
        if (items.isEmpty() && store.isBlank() && subtotal + discount + wholeDiscount + tax + tip + total == 0L) return null
        return ReceiptEdit(
            store = store,
            date = text(root.path("date")).trim().take(10).takeIf { it.isNotBlank() }?.let(::parseDate),
            subtotal = subtotal,
            discount = discount,
            wholeDiscount = wholeDiscount,
            tax = tax,
            tip = tip,
            total = total,
            items = items
        )
    }

    private fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }

    // Money must arrive as integers in the smallest currency unit; a decimal like 12.49
    // means the model returned major units, so it is rejected and the draft falls back.
    private fun cents(node: JsonNode): Long? = when {
        node.isIntegralNumber -> node.asLong().takeIf { it in 0..SplitCalculator.MAX_AMOUNT }
        node.isTextual -> node.asText().trim().toLongOrNull()?.takeIf { it in 0..SplitCalculator.MAX_AMOUNT }
        else -> null
    }

    private fun text(node: JsonNode): String = if (node.isTextual) node.asText() else ""

    private fun parseDate(value: String): LocalDate? = try {
        LocalDate.parse(value)
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val SYSTEM_PROMPT = """You extract the purchased items from a shop receipt, in any language, country, or currency.
Respond with a single JSON object and nothing else, using exactly this shape:
{"store": string, "date": "YYYY-MM-DD" or null, "subtotal": integer, "discount": integer, "wholeDiscount": integer, "tax": integer, "tip": integer, "total": integer, "items": [{"description": string, "amount": integer, "discount": integer}]}
Rules:
- Every money value is an integer in the smallest unit of the currency (cents): 12.49 lei becomes 1249, 3.5 euros becomes 350, a price of 120 yen becomes 120.
- "items" lists only purchased products. "amount" is the printed gross price before item discounts; "discount" is the TOTAL saving on that item, 0 when there is none.
- A discount line always belongs to the item printed directly ABOVE it (skipping the item's own quantity/weight/article-code lines), NEVER to the item printed after it. When several discount lines follow one item, add all their amounts together into that item's single "discount". Never emit a discount line as its own item.
- Distinguish two kinds of discount lines under an item:
  (a) A card/loyalty/promo line with an explicit negative amount, like "Kaufland Card XTRA -9,18", "2 la pret de 1 -4,99", "Reducere Lidl Plus", or "Economisire in urma reducerilor 13,60": the printed price is BEFORE the discount, so keep "amount" = printed price and add 918/499/1360 etc. to "discount".
  (b) A "you saved" statement, like "Economisiti 65% sau 42,96 RON!" or "You saved 42,96": the printed price ALREADY includes that saving, so set "amount" = printed price + 4296 and "discount" = 4296, making amount minus discount equal the printed price.
- Ignore loyalty SUMMARY text in the receipt header/footer, such as "You saved 36,16 RON with Kaufland Card" or "Ai economisit cu Kaufland Card XTRA: 36,16 RON": it only repeats savings already listed on the items and is NOT the wholeDiscount. Card lines printed under individual items in the items section, like "Kaufland Card XTRA -9,18", are item discounts of kind (a) and must still be used.
- Example. These receipt lines:
  RIB EYE MANZAT / 0,348 KG 23,13 / Economisiti 65% sau 42,96 RON! / K-FAV ANTRICOT VITA / 0,255 KG 45,87 / Kaufland Card XTRA -9,18
  mean exactly two items, not three or four: {"description":"RIB EYE MANZAT","amount":6609,"discount":4296} (23,13 printed net + 42,96 saving) and {"description":"K-FAV ANTRICOT VITA","amount":4587,"discount":918}. Never move the "Economisiti" saving onto the item printed after it.
- Never list discount summaries, totals, subtotals, tax lines, tender or payment lines, loyalty messages, or change as items.
- "discount" is the sum of the item discounts; "wholeDiscount" holds loyalty or basket discounts printed apart from the products; "subtotal" is the sum of the item amounts minus their discounts (the net goods amount, before whole-receipt discounts, tax, and tip); "total" is the amount actually paid.
- In most countries printed prices already INCLUDE VAT: when the receipt shows the VAT/TVA/IVA only as informational lines, set "tax" to 0. Use a positive "tax" only when it is visibly added on top of the subtotal to reach the total.
- Use 0 for money fields that are not printed, "" or null for unknown text. Never invent items or numbers that are not on the receipt; never add, remove, or adjust a discount just to make the printed totals reconcile."""
    }
}
