package com.tune2ai.sdk.services.ingest

import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** One debit or credit read from a bank, card, UPI or FASTag SMS. [paise] is the amount in hundredths of a rupee. */
class BankTransaction(
    val timeMillis: Long,
    val paise: Long,
    val credit: Boolean,
    val merchant: String?,
    /** Last digits of the card or account, when the message gives them. */
    val account: String?,
)

/** A month of transactions written as a document that search can find and a small model can read. */
class BankSummaryDoc(val id: String, val name: String, val text: String, val transactions: Int)

/**
 * Reads transactions out of bank SMS and adds them up per month, because a language model cannot reliably total
 * dozens of messages: the sum is computed here and written into the document, with the lines behind it.
 *
 * Recognised: "Rs. 90 paid at X", "Spent Rs. 706 On Card 1234 At X", "UPI Mandate: Sent Rs. 99.00 … To X",
 * "Txn Rs. 40.00 … At X", "Rs 500 debited from A/c 1234", "Received Rs. 500 from X", "… credited to your card".
 * Not counted: one-time-password messages (they repeat an amount the payment message already carries), failed or
 * declined payments, bills and dues, balance-only alerts and promotions. Cash and messages in other layouts are
 * missed, and the document says so.
 * ponytail: regex rules tuned on Indian bank formats (HDFC, ICICI, SBI, UPI, FASTag); other regions or banks may
 * need more rules, or a small on-device classifier if misses are common.
 */
object BankSms {
    private val AMOUNT = Regex("(?i)(?:rs\\.?|inr|₹)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
    private val BALANCE_BEFORE = Regex("(?i)(?:bal(?:ance)?|limit|avl|available|min(?:imum)?|due)[^0-9]{0,12}$")
    private val OTP = Regex("(?i)\\b(?:otp|one[- ]time[- ]password|verification code|cvv)\\b")
    private val NOT_A_PAYMENT = Regex("(?i)\\b(?:failed|declined|unsuccessful|insufficient|reversed|will be debited|to be debited|due (?:on|by|date)|minimum due|total due|statement|request(?:ed)? (?:for|from))\\b")
    private val DEBIT = Regex("(?i)\\b(?:paid|spent|debited|sent|withdrawn|purchase|txn|transferred)\\b")
    private val CREDIT = Regex("(?i)\\b(?:credited|received|refund(?:ed)?|deposited)\\b")
    private val MERCHANT_TO = Regex("(?i)\\b(?:at|to)\\s+([A-Za-z0-9*@][A-Za-z0-9 .*@&_'-]{1,38}?)(?=\\s+(?:on|for|with|by|ref|via|using|from|not|if)\\b|\\s+\\d{2}[-/]\\d{2}|[.,;]|\\s*$)")
    private val MERCHANT_FROM = Regex("(?i)\\bfrom\\s+([A-Za-z0-9*@][A-Za-z0-9 .*@&_'-]{1,38}?)(?=\\s+(?:on|for|with|by|ref|via|using|not|if)\\b|\\s+\\d{2}[-/]\\d{2}|[.,;]|\\s*$)")
    private val ACCOUNT = Regex("(?i)(?:a/c|acct?|account|card)(?:\\s+(?:no\\.?|ending|number))?\\s*(?:x+|\\*+)?\\s*(\\d{3,4})\\b")
    private val NOT_A_NAME = Regex("(?i)^(?:your|you|a/c|account|card|my|the)\\b")

    /** The transaction a message describes, or null when it is not one. */
    @JvmStatic
    fun parse(body: String, timeMillis: Long): BankTransaction? {
        if (OTP.containsMatchIn(body) || NOT_A_PAYMENT.containsMatchIn(body)) return null
        val amount = AMOUNT.findAll(body).firstOrNull { m -> !BALANCE_BEFORE.containsMatchIn(body.substring(0, m.range.first).takeLast(14)) } ?: return null
        val paise = amount.groupValues[1].replace(",", "").let { runCatching { java.math.BigDecimal(it).movePointRight(2).toLong() }.getOrNull() } ?: return null
        if (paise <= 0) return null
        // Whichever of the debit and credit words comes first says what happened: "debited … credited to merchant" is a debit.
        val debit = DEBIT.find(body)?.range?.first
        val credit = CREDIT.find(body)?.range?.first
        if (debit == null && credit == null) return null
        val isCredit = debit == null || (credit != null && credit < debit)
        val merchantMatch = (if (isCredit) MERCHANT_FROM.find(body) ?: MERCHANT_TO.find(body) else MERCHANT_TO.find(body))
        val merchant = merchantMatch?.groupValues?.get(1)?.trim()?.takeIf { it.length >= 2 && !NOT_A_NAME.containsMatchIn(it) }
        return BankTransaction(timeMillis, paise, isCredit, merchant, ACCOUNT.find(body)?.groupValues?.get(1))
    }

    /** One summary document per calendar month that has transactions, newest month first. */
    @JvmStatic
    fun monthlyDocuments(transactions: List<BankTransaction>, zone: ZoneId): List<BankSummaryDoc> {
        val byMonth = transactions.groupBy { Instant.ofEpochMilli(it.timeMillis).atZone(zone).let { d -> d.year * 100 + d.monthValue } }
        return byMonth.entries.sortedByDescending { it.key }.map { (key, list) ->
            val year = key / 100
            val month = key % 100
            val full = java.time.Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH)
            val short = java.time.Month.of(month).getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
            val spends = list.filter { !it.credit }
            val receipts = list.filter { it.credit }
            val top = spends.groupBy { it.merchant ?: "Unknown" }.mapValues { (_, v) -> v.sumOf { it.paise } to v.size }
                .entries.sortedByDescending { it.value.first }.take(5)
            val text = buildString {
                append("# Bank SMS transactions: $full $year\n\n")
                append("Month: $full $year ($short $year, ${"%02d".format(month)}/$year)\n")
                append("Total spent in $full $year: ${rupees(spends.sumOf { it.paise })} across ${spends.size} ${plural(spends.size)}\n")
                append("Total received in $full $year: ${rupees(receipts.sumOf { it.paise })} across ${receipts.size} ${plural(receipts.size)}\n")
                if (top.isNotEmpty()) append("Biggest spends: " + top.joinToString("; ") { "${it.key} ${rupees(it.value.first)} (${it.value.second})" } + "\n")
                append("Counted from ${list.size} bank SMS messages the phone recognised as transactions (card, UPI, FASTag, account debits and credits). ")
                append("Cash, and messages in other layouts, are not counted, so the real total may be higher.\n\n")
                append("## Transactions\n")
                list.sortedBy { it.timeMillis }.forEach { t ->
                    val d = Instant.ofEpochMilli(t.timeMillis).atZone(zone)
                    append("- ${"%02d".format(d.dayOfMonth)} $short $year · ${if (t.credit) "received" else "spent"} ${rupees(t.paise)}")
                    t.merchant?.let { append(" · $it") }
                    t.account?.let { append(" · account $it") }
                    append("\n")
                }
            }
            BankSummaryDoc("conn:sms-txn:$year-${"%02d".format(month)}", "Bank SMS transactions: $full $year", text.trim(), list.size)
        }
    }

    private fun plural(n: Int) = if (n == 1) "transaction" else "transactions"

    /** "Rs 1,23,456.50": Indian digit grouping (last three digits, then pairs). */
    @JvmStatic
    fun rupees(paise: Long): String {
        val whole = paise / 100
        val digits = whole.toString()
        val grouped = if (digits.length <= 3) digits else {
            val head = digits.dropLast(3)
            head.reversed().chunked(2).joinToString(",").reversed() + "," + digits.takeLast(3)
        }
        return "Rs $grouped.${"%02d".format(paise % 100)}"
    }
}
