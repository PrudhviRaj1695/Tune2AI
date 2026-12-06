package com.tune2ai.sdk

import com.tune2ai.sdk.core.InMemoryStorage
import com.tune2ai.sdk.services.ingest.BankSms
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Message layouts follow real bank SMS; every name, number and amount here is made up. */
class BankSmsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun at(month: Int, day: Int) = LocalDateTime.of(2026, month, day, 12, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun readsTheCommonDebitLayouts() {
        val fastag = BankSms.parse("Rs. 90 paid at TollPlazaOne for AB12CD3456 on 07-12-2026 00:40:48 with Example Bank FASTag. Bal Rs. 902. Call 1800000000 for dispute", at(12, 7))!!
        assertEquals(9000L, fastag.paise); assertFalse(fastag.credit); assertEquals("TollPlazaOne", fastag.merchant)

        val upi = BankSms.parse("UPI Mandate: Sent Rs. 99.00 from Example Bank A/c 1234 To Play Store 07/12/26 Ref 7011 Not You? Call 1800000000", at(12, 7))!!
        assertEquals(9900L, upi.paise); assertEquals("Play Store", upi.merchant); assertEquals("1234", upi.account)

        val txn = BankSms.parse("Txn Rs. 40.00 On Example Bank Card 0565 At *5979@ybl by UPI 232700340464 On 06-12 Not You? Call 1800000000", at(12, 6))!!
        assertEquals(4000L, txn.paise); assertEquals("*5979@ybl", txn.merchant); assertEquals("0565", txn.account)

        val spent = BankSms.parse("Spent Rs. 706 On Example Bank Card 8185 At GROCERYSHOP On 2026-12-06:17:43:02.Not You? To Block+Reissue Call 1800000000", at(12, 6))!!
        assertEquals(70600L, spent.paise); assertEquals("GROCERYSHOP", spent.merchant); assertEquals("8185", spent.account)
    }

    @Test
    fun readsCredits() {
        val card = BankSms.parse("Online Payment of Rs. 5475 vide Ref# PPVVUB186 was credited to your card ending 8185 On 05/DEC/2026", at(12, 5))!!
        assertTrue(card.credit); assertEquals(547500L, card.paise); assertNull(card.merchant)
        val friend = BankSms.parse("Received Rs. 1,250.50 from Asha Rao on 03-12-2026 in A/c 1234", at(12, 3))!!
        assertTrue(friend.credit); assertEquals(125050L, friend.paise); assertEquals("Asha Rao", friend.merchant)
    }

    @Test
    fun ignoresMessagesThatAreNotPayments() {
        // The OTP message repeats the amount of the payment that follows: counting it would double the spend.
        assertNull(BankSms.parse("OTP is 123456 for txn of INR 706.00 at GROCERYSHOP on Example Bank card ending 8185. Valid till 05:45.", at(12, 6)))
        assertNull(BankSms.parse("Txn of Rs. 500 on your card 1234 was declined due to insufficient funds", at(12, 6)))
        assertNull(BankSms.parse("Your card statement: total due Rs. 12,000 by 20-12-2026", at(12, 6)))
        assertNull(BankSms.parse("Available balance in A/c 1234 is Rs. 9,000", at(12, 6)))
        assertNull(BankSms.parse("Hey! Get flat 50% off up to Rs. 200 on your next order", at(12, 6)))
    }

    @Test
    fun totalsAreComputedPerMonthWithTheLinesBehindThem() {
        val txns = listOfNotNull(
            BankSms.parse("Spent Rs. 706 On Example Bank Card 8185 At GROCERYSHOP On 2026-11-06", at(11, 6)),
            BankSms.parse("Rs. 90 paid at TollPlazaOne for AB12CD3456 on 07-11-2026 with Example Bank FASTag. Bal Rs. 902.", at(11, 7)),
            BankSms.parse("Spent Rs. 294 On Example Bank Card 8185 At GROCERYSHOP On 2026-11-20", at(11, 20)),
            BankSms.parse("Online Payment of Rs. 5475 was credited to your card ending 8185 On 05/NOV/2026", at(11, 5)),
            BankSms.parse("Spent Rs. 1,00,000 On Example Bank Card 8185 At JewelleryStore On 2026-12-02", at(12, 2)),
        )
        val docs = BankSms.monthlyDocuments(txns, zone)
        assertEquals(listOf("Bank SMS transactions: December 2026", "Bank SMS transactions: November 2026"), docs.map { it.name })
        val nov = docs[1].text
        assertTrue(nov.contains("Total spent in November 2026: Rs 1,090.00 across 3 transactions"))
        assertTrue(nov.contains("Total received in November 2026: Rs 5,475.00 across 1 transaction"))
        assertTrue(nov.contains("GROCERYSHOP Rs 1,000.00 (2)"))
        assertTrue(docs[0].text.contains("Rs 1,00,000.00"))
        assertTrue(nov.contains("real total may be higher"))
    }

    @Test
    fun aQuestionAboutTotalSpendFindsTheMonthSummary() = runBlocking {
        val rag = RagEngine(InMemoryStorage(), null)
        val txns = listOfNotNull(
            BankSms.parse("Spent Rs. 706 On Example Bank Card 8185 At GROCERYSHOP On 2026-11-06", at(11, 6)),
            BankSms.parse("Spent Rs. 294 On Example Bank Card 8185 At CAFE On 2026-11-20", at(11, 20)),
            BankSms.parse("Spent Rs. 500 On Example Bank Card 8185 At CAFE On 2026-10-20", at(10, 20)),
        )
        BankSms.monthlyDocuments(txns, zone).forEach { rag.add(it.id, it.name, it.text) }
        rag.add("other", "Playbook.docx", "Interview questions about agentic systems and retrieval.")
        val hit = rag.retrieve("Can you give total spent for month of nov", 2).first()
        assertEquals("Bank SMS transactions: November 2026", hit.sourceName)
        assertTrue(hit.text.contains("Rs 1,000.00"))
        assertNotNull(hit.text)
    }
}
