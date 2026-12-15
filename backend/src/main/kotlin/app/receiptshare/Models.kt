package app.receiptshare

import java.time.LocalDate

// Every monetary value is in the smallest unit of the group's currency.
data class Member(val id: String, val name: String)
data class Group(val id: String, val name: String, val currency: String, val members: List<Member>)
data class Share(val memberId: String, val value: Long)
data class ReceiptItem(
    val description: String,
    /** Initial (printed) price of the item, always visible; the actual price that is
     * split is [amount] minus the savings tracked in [discount]. */
    val amount: Long,
    val mode: SplitMode = SplitMode.AMOUNT,
    val shares: List<Share> = emptyList(),
    /** Marked savings on this item, never exceeding [amount]. */
    val discount: Long = 0,
    /** PRICE folds the saving into the item's actual price, so only its participants
     * benefit; FINAL charges the full initial price and splits the saving equally among
     * everyone on the receipt at the end. */
    val discountMode: DiscountMode = DiscountMode.PRICE
)
enum class SplitMode { AMOUNT, PERCENT }
enum class DiscountMode { PRICE, FINAL }
// How a discount that applies to the whole receipt (not one product) is split among
// people: MANUAL lets the user assign each person's saving at the end, PRODUCTS
// prorates it across the products (so only their buyers benefit).
enum class ReceiptDiscountMode { MANUAL, PRODUCTS }
enum class ReceiptStatus { DRAFT, CONFIRMED, PAID }
data class Receipt(
    val id: String,
    val groupId: String,
    val status: ReceiptStatus,
    val store: String = "",
    val date: LocalDate? = null,
    val subtotal: Long = 0,
    val discount: Long = 0,
    val wholeDiscount: Long = 0,
    val discountMode: ReceiptDiscountMode = ReceiptDiscountMode.MANUAL,
    val discountShares: List<Share> = emptyList(),
    val tax: Long = 0,
    val tip: Long = 0,
    val total: Long = 0,
    val payerId: String? = null,
    val items: List<ReceiptItem> = emptyList(),
    val extractionNote: String? = null,
    val fileName: String? = null,
    val shareToken: String? = null
)
data class ReceiptEdit(
    val store: String = "",
    val date: LocalDate? = null,
    val subtotal: Long = 0,
    val discount: Long = 0,
    val wholeDiscount: Long = 0,
    val discountMode: ReceiptDiscountMode = ReceiptDiscountMode.MANUAL,
    val discountShares: List<Share> = emptyList(),
    val tax: Long = 0,
    val tip: Long = 0,
    val total: Long = 0,
    val payerId: String? = null,
    val items: List<ReceiptItem> = emptyList()
)
data class MemberBalance(val memberId: String, val name: String, val paid: Long, val owed: Long, val balance: Long)
data class Settlement(val fromId: String, val toId: String, val amount: Long)
data class GroupBalances(val members: List<MemberBalance>, val settlements: List<Settlement>)
data class SharedItemParticipant(val name: String, val amount: Long, val shareBp: Long?)
data class SharedItem(val description: String, val amount: Long, val discount: Long,
    val discountMode: DiscountMode, val mode: SplitMode, val participants: List<SharedItemParticipant>)
data class SharedParticipantItem(val description: String, val amount: Long, val total: Long, val percentBp: Long)
data class SharedParticipant(val name: String, val amount: Long, val percentBp: Long,
    val items: List<SharedParticipantItem>, val isPayer: Boolean)
data class SharedReceipt(val groupName: String, val currency: String, val store: String,
    val date: LocalDate?, val status: ReceiptStatus, val subtotal: Long, val wholeDiscount: Long,
    val tax: Long, val tip: Long, val total: Long, val payerName: String?, val hasFile: Boolean,
    val items: List<SharedItem>, val participants: List<SharedParticipant>)
