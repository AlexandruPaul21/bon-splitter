package app.receiptshare

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt

@Service
class ReceiptExtractionService(
    @Value("\${receipt-share.data-dir}") private val dataDir: String,
    @Value("\${receipt-share.tesseract}") private val tesseract: String,
    private val ai: AiExtractor
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val ocrSlots = Semaphore(2)

    data class Extracted(val edit: ReceiptEdit, val note: String)
    data class Saved(val storedName: String, val fileName: String, val mediaType: String, val extracted: Extracted)

    val aiConfigured: Boolean get() = ai.configured

    fun store(file: MultipartFile, mode: String = "classic"): Saved {
        if (file.isEmpty) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a receipt file, or create a blank draft instead")
        if (file.size > 8L * 1024 * 1024) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Receipts must be 8 MB or smaller")
        val bytes = file.bytes
        val pdf = bytes.size >= 5 && bytes.copyOfRange(0, 5).contentEquals("%PDF-".toByteArray())
        val jpeg = bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        val png = bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        val type = when {
            pdf -> "application/pdf"
            jpeg -> "image/jpeg"
            png -> "image/png"
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF, JPEG, and PNG receipts are supported")
        }
        val original = file.originalFilename?.substringAfterLast('/')?.substringAfterLast('\\')?.take(160)?.ifBlank { "Receipt" } ?: "Receipt"
        val dir = Path.of(dataDir).toAbsolutePath().normalize().resolve("files")
        Files.createDirectories(dir)
        val name = java.util.UUID.randomUUID().toString()
        val target = dir.resolve(name)
        Files.write(target, bytes)
        val wantAi = mode.equals("ai", ignoreCase = true)
        log.info("Receipt extraction: file='{}', {} bytes, type={}, mode='{}', aiConfigured={}", original, bytes.size, type, mode, ai.configured)
        val extraction = try {
            when {
                wantAi && ai.configured && pdf -> extractPdfAi(bytes)
                wantAi && ai.configured -> extractImageAi(bytes, type)
                wantAi -> withNotePrefix("AI mode is not configured on this server, so local OCR was used instead. ") {
                    if (pdf) extractPdf(bytes) else extractImage(bytes, type)
                }
                pdf -> extractPdf(bytes)
                else -> extractImage(bytes, type)
            }
        } catch (error: ResponseStatusException) {
            log.warn("Rejected receipt '{}': {}", original, error.reason ?: "HTTP ${error.statusCode.value()}")
            Files.deleteIfExists(target)
            throw error
        } catch (error: Exception) {
            log.error("Unexpected failure extracting receipt '{}' (type={})", original, type, error)
            Extracted(ReceiptEdit(), "Could not read this receipt; enter its details manually. The original is saved privately.")
        }
        log.info("Extraction finished for '{}': {} items, store='{}', total={}", original, extraction.edit.items.size, extraction.edit.store, extraction.edit.total)
        return Saved(name, original, type, extraction)
    }

    fun path(storedName: String): Path {
        require(storedName.matches(Regex("[a-f0-9-]{36}"))) { "Invalid file reference" }
        return Path.of(dataDir).toAbsolutePath().normalize().resolve("files").resolve(storedName)
    }

    private fun extractPdf(bytes: ByteArray): Extracted = Loader.loadPDF(bytes).use { doc ->
        checkPdf(doc)
        val text = pdfText(doc)
        log.debug("PDF text layer: {} pages, {} chars ({} alphanumeric)", doc.numberOfPages, text.length, text.count { it.isLetterOrDigit() })
        if (text.count { it.isLetterOrDigit() } > 40) parse(text, PDF_TEXT_NOTE)
        else {
            log.debug("PDF has no usable text layer; rendering pages for local OCR")
            ocrScanned(renderScannedPages(doc), SCANNED_PDF_NOTE)
        }
    }

    private fun extractPdfAi(bytes: ByteArray): Extracted = Loader.loadPDF(bytes).use { doc ->
        checkPdf(doc)
        val text = pdfText(doc)
        if (text.count { it.isLetterOrDigit() } > 40) {
            log.debug("PDF text layer: {} pages, {} chars; sending text to the AI", doc.numberOfPages, text.length)
            tryAi(AiExtractor.Input.Text(text)) { parse(text, PDF_TEXT_NOTE) }
        } else {
            log.debug("PDF has no usable text layer; rendering pages and sending them to the AI")
            val pages = renderScannedPages(doc)
            tryAi(AiExtractor.Input.Images(pages.map { AiExtractor.Input.ImagePart(toJpeg(it), "image/jpeg") })) { ocrScanned(pages, SCANNED_PDF_NOTE) }
        }
    }

    private fun extractImage(bytes: ByteArray, type: String): Extracted {
        val outcome = ocr(decodeImage(bytes, type))
        return parseOcrText(outcome.text, outcome.tesseractMissing, PHOTO_NOTE)
    }

    private fun extractImageAi(bytes: ByteArray, type: String): Extracted {
        val image = decodeImage(bytes, type)
        // Small photos are sent exactly as uploaded (no re-encode) so the model reads the
        // original detail; large ones are downscaled and recompressed for the request budget.
        val part = if (bytes.size <= 2_400_000 && maxOf(image.width, image.height) <= AI_MAX_EDGE)
            AiExtractor.Input.ImagePart(bytes, type)
        else AiExtractor.Input.ImagePart(toJpeg(image), "image/jpeg")
        log.debug("AI image payload: {} ({}, {}x{} pixels)", part.bytes.size, part.mediaType, image.width, image.height)
        return tryAi(AiExtractor.Input.Images(listOf(part))) {
            val outcome = ocr(image)
            parseOcrText(outcome.text, outcome.tesseractMissing, PHOTO_NOTE)
        }
    }

    // One AI attempt over the given input; any AI failure reuses what was already
    // computed (decoded image or rendered pages) for the classic OCR path instead.
    private fun tryAi(input: AiExtractor.Input, classic: () -> Extracted): Extracted =
        when (val outcome = ai.extract(input)) {
            is AiExtractor.Outcome.Success -> Extracted(outcome.edit, "Extracted with AI (${ai.model.trim()}): works for any receipt type. Check and correct the draft before confirming.")
            is AiExtractor.Outcome.Failure -> withNotePrefix("AI extraction failed (${outcome.reason}); local OCR was used instead. ") { classic() }
        }

    private fun withNotePrefix(prefix: String, source: () -> Extracted): Extracted {
        val extracted = source()
        return Extracted(extracted.edit, prefix + extracted.note)
    }

    private fun checkPdf(doc: PDDocument) {
        if (doc.numberOfPages !in 1..6) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF must contain 1–6 pages")
    }

    private fun pdfText(doc: PDDocument): String =
        PDFTextStripper().getText(doc).take(50_000)

    private fun renderScannedPages(doc: PDDocument): List<BufferedImage> {
        val renderer = PDFRenderer(doc)
        return (0 until doc.numberOfPages.coerceAtMost(2)).map { page ->
            val box = doc.getPage(page).mediaBox
            if (box.width <= 0 || box.height <= 0 || box.width * box.height > 1_500_000f)
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF page is too large to process")
            renderer.renderImageWithDPI(page, 130f)
        }
    }

    private fun ocrScanned(pages: List<BufferedImage>, note: String): Extracted {
        var missing = false
        val text = pages.joinToString("\n") { page ->
            val outcome = ocr(page)
            if (outcome.tesseractMissing) missing = true
            outcome.text
        }
        return parseOcrText(text, missing, note)
    }

    private fun decodeImage(bytes: ByteArray, type: String): BufferedImage {
        val stream = ImageIO.createImageInputStream(ByteArrayInputStream(bytes))
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unable to read image")
        stream.use {
            val readers = ImageIO.getImageReaders(it)
            if (!readers.hasNext()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid $type image")
            val reader = readers.next()
            try {
                reader.input = it
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > 16_000_000)
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Image is too large to process")
                val image = reader.read(0)
                log.debug("Decoded image: {}x{} from {} bytes ({})", image.width, image.height, bytes.size, type)
                return image
            } finally { reader.dispose() }
        }
    }

    private fun toJpeg(image: BufferedImage): ByteArray {
        val scaled = downscale(image, AI_MAX_EDGE)
        val out = java.io.ByteArrayOutputStream()
        val writers = ImageIO.getImageWritersByFormatName("jpg")
        if (!writers.hasNext()) { ImageIO.write(scaled, "jpg", out); return out.toByteArray() }
        val writer = writers.next()
        try {
            ImageIO.createImageOutputStream(out).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam
                params.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                params.compressionQuality = 0.88f
                writer.write(null, javax.imageio.IIOImage(scaled, null, null), params)
            }
        } finally { writer.dispose() }
        log.debug("Encoded AI image payload: {}x{} -> {} jpeg bytes", scaled.width, scaled.height, out.size())
        return out.toByteArray()
    }

    private fun downscale(image: BufferedImage, maxEdge: Int): BufferedImage {
        val longest = maxOf(image.width, image.height)
        if (longest <= maxEdge) return image
        val factor = maxEdge.toDouble() / longest
        val target = BufferedImage(
            (image.width * factor).roundToInt().coerceAtLeast(1),
            (image.height * factor).roundToInt().coerceAtLeast(1),
            BufferedImage.TYPE_INT_RGB
        )
        val graphics = target.createGraphics()
        try {
            graphics.drawImage(image, 0, 0, target.width, target.height, null)
        } finally {
            graphics.dispose()
        }
        return target
    }

    private fun parseOcrText(text: String, tesseractMissing: Boolean, note: String): Extracted {
        val parsed = ReceiptParser.parse(text, note)
        log.info("Local OCR produced {} chars and {} parsed items", text.length, parsed.edit.items.size)
        if (parsed.edit.items.isNotEmpty() || text.isNotBlank()) return Extracted(parsed.edit, parsed.note)
        return if (tesseractMissing) {
            log.warn("Tesseract OCR is unavailable and produced no text; returning a blank draft")
            Extracted(ReceiptEdit(), "Tesseract OCR is not available: the 'tesseract' binary was not found. Set TESSERACT_COMMAND (for example C:\\Program Files\\Tesseract-OCR\\tesseract.exe) in the backend run configuration or add Tesseract to PATH, then re-upload. The original is saved.")
        } else Extracted(ReceiptEdit(), "$note No items recognized; enter them manually.")
    }

    private data class OcrOutcome(val text: String, val tesseractMissing: Boolean)

    private fun ocr(image: BufferedImage): OcrOutcome {
        if (!ocrSlots.tryAcquire()) return OcrOutcome("", false)
        try {
            val tempDir = Path.of(dataDir).toAbsolutePath().normalize().resolve("ocr-temp")
            Files.createDirectories(tempDir)
            val work = Files.createTempFile(tempDir, "receipt-ocr-", ".png")
            try {
                ImageIO.write(image, "png", work.toFile())
                // Page-segmentation mode changes a lot between tesseract versions, so run
                // several modes and keep the text that parses into the most convincing draft.
                var commandMissing = false
                val candidates = listOf(4, 6, 3).mapNotNull { psm ->
                    when (val attempt = runTesseract(work, psm)) {
                        is TesseractAttempt.Text -> score(ReceiptParser.parse(attempt.value, "Scoring pass").edit) to attempt.value
                        TesseractAttempt.CommandMissing -> { commandMissing = true; null }
                        TesseractAttempt.Failed -> null
                    }
                }
                val best = candidates.maxByOrNull { it.first }?.second.orEmpty()
                log.debug("Tesseract best result: {} chars from {} of 3 page-segmentation modes", best.length, candidates.size)
                return OcrOutcome(best, commandMissing && best.isEmpty())
            } finally { Files.deleteIfExists(work) }
        } finally { ocrSlots.release() }
    }

    private sealed interface TesseractAttempt {
        data class Text(val value: String) : TesseractAttempt
        data object CommandMissing : TesseractAttempt
        data object Failed : TesseractAttempt
    }

    private fun runTesseract(work: Path, psm: Int): TesseractAttempt {
        return try {
            val output = Files.createTempFile(work.parent, "receipt-text-", ".txt")
            try {
                val process = ProcessBuilder(tesseract, work.toString(), output.toString().removeSuffix(".txt"), "-l", "eng", "--psm", psm.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
                if (!process.waitFor(12, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(); TesseractAttempt.Failed }
                else if (process.exitValue() == 0) TesseractAttempt.Text(Files.readString(output).take(50_000))
                else TesseractAttempt.Failed
            } finally { Files.deleteIfExists(output) }
        } catch (_: java.io.IOException) {
            TesseractAttempt.CommandMissing
        }
    }

    private fun score(edit: ReceiptEdit): Int {
        var value = edit.items.size * 1000
        if (edit.date != null) value += 500
        if (edit.store.isNotBlank() && edit.store != "Unknown") value += 200
        if (edit.total > 0) value += 100
        return value
    }

    private fun parse(text: String, note: String): Extracted =
        ReceiptParser.parse(text, note).let { Extracted(it.edit, it.note) }

    private companion object {
        const val PDF_TEXT_NOTE = "PDF text was read locally. Check every line before confirming."
        const val SCANNED_PDF_NOTE = "Scanned PDF was read with local OCR (first two pages). Check and correct the draft before confirming."
        const val PHOTO_NOTE = "Photo was read with local OCR. Check and correct the draft before confirming."
        const val AI_MAX_EDGE = 2400
    }
}
