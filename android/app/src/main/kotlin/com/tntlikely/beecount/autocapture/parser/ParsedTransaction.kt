package com.tntlikely.beecount.autocapture.parser

data class ParsedTransaction(
    val type: String = TYPE_EXPENSE,
    val amount: Double = 0.0,
    val merchant: String = "",
    val accountHint: String = "",
    val toAccountHint: String = "",
    val categoryHint: String = DEFAULT_CATEGORY,
    val note: String = "",
    val tags: List<String> = emptyList(),
    val confidence: Float = 0.0f,
) {
    fun toChannelMap(): Map<String, Any> = mapOf(
        "type" to type,
        "amount" to amount,
        "merchant" to merchant,
        "categoryName" to categoryHint,
        "accountName" to accountHint,
        "toAccountName" to toAccountHint,
        "note" to note,
        "tags" to tags,
        "confidence" to confidence,
    )

    companion object {
        const val TYPE_EXPENSE = "expense"
        const val TYPE_INCOME = "income"
        const val TYPE_TRANSFER = "transfer"
        const val DEFAULT_CATEGORY = "其他"
        const val TRANSFER_CATEGORY = "转账"
    }
}
