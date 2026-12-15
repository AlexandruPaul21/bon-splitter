package app.receiptshare

import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.FileSystemResource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.nio.file.Files

@RestController
@RequestMapping("/api/share")
class ShareController(
    private val repository: ReceiptRepository,
    private val extraction: ReceiptExtractionService
) {
    @GetMapping("/{token}")
    fun shared(@PathVariable token: String): SharedReceipt {
        val receiptId = repository.receiptIdForShareToken(token) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Not found")
        val receipt = repository.receipt(receiptId)
        if (receipt.status == ReceiptStatus.DRAFT) throw ResponseStatusException(HttpStatus.NOT_FOUND, "Not found")
        val group = repository.group(receipt.groupId)
        val names = repository.members(receipt.groupId).associate { it.id to it.name }
        val itemCharges = receipt.items.map { SplitCalculator.itemCharges(it) }
        fun splitBase(item: ReceiptItem) = if (item.discountMode == DiscountMode.FINAL) item.amount else item.amount - item.discount
        val items = receipt.items.mapIndexed { index, item ->
            val charges = itemCharges[index]
            SharedItem(item.description, item.amount, item.discount, item.discountMode, item.mode,
                item.shares.map { share ->
                    SharedItemParticipant(names.getValue(share.memberId), charges.getValue(share.memberId),
                        if (item.mode == SplitMode.PERCENT) share.value else null)
                })
        }
        val participants = SplitCalculator.charges(receipt, names.keys).map { (id, charge) ->
            SharedParticipant(names.getValue(id), charge, SplitCalculator.percentBp(charge, receipt.total),
                receipt.items.mapIndexedNotNull { index, item ->
                    if (item.shares.none { it.memberId == id }) return@mapIndexedNotNull null
                    val amount = itemCharges[index].getValue(id)
                    val base = splitBase(item)
                    SharedParticipantItem(item.description, amount, base, SplitCalculator.percentBp(amount, base))
                },
                id == receipt.payerId)
        }.sortedWith(compareByDescending<SharedParticipant> { it.amount }.thenBy { it.name })
        return SharedReceipt(group.name, group.currency, receipt.store, receipt.date, receipt.status,
            receipt.subtotal, receipt.wholeDiscount, receipt.tax, receipt.tip, receipt.total,
            names[receipt.payerId], receipt.fileName != null, items, participants)
    }

    @GetMapping("/{token}/file")
    fun file(@PathVariable token: String): ResponseEntity<FileSystemResource> {
        val receiptId = repository.receiptIdForShareToken(token) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Not found")
        val receipt = repository.receipt(receiptId)
        if (receipt.status == ReceiptStatus.DRAFT) throw ResponseStatusException(HttpStatus.NOT_FOUND, "Not found")
        val (storedName, mediaType) = repository.file(receiptId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No file attached")
        val path = extraction.path(storedName)
        if (!Files.isRegularFile(path)) throw ResponseStatusException(HttpStatus.NOT_FOUND, "File missing")
        val type = MediaType.parseMediaType(mediaType)
        val extension = when (mediaType) {
            "application/pdf" -> "pdf"
            "image/png" -> "png"
            else -> "jpg"
        }
        return ResponseEntity.ok().contentType(type).contentLength(Files.size(path))
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"${receipt.id}.$extension\"")
            .header("X-Content-Type-Options", "nosniff")
            .body(FileSystemResource(path))
    }
}

@Controller
class SharePageController {
    @GetMapping("/share/{token}")
    fun page(): ResponseEntity<ClassPathResource> =
        ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(ClassPathResource("static/index.html"))
}
