package org.stellar.anchor.platform.data

import io.mockk.Called
import io.mockk.MockKAnnotations
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jakarta.persistence.Tuple
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.domain.Pageable
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest
import org.stellar.anchor.util.TransactionQueryLimits

class JdbcSep24TransactionStoreTest {

  @MockK(relaxed = true) private lateinit var txnRepo: JdbcSep24TransactionRepo

  private lateinit var store: JdbcSep24TransactionStore

  /** A list row the query selected no column of: the store maps it onto an empty transaction. */
  private fun rowWithoutColumns(): Tuple =
    mockk<Tuple> {
      every { elements } returns emptyList()
      every { toArray() } returns emptyArray()
    }

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    store = JdbcSep24TransactionStore(txnRepo)
  }

  @Test
  fun `findTransactions uses database-level pagination with default limit`() {
    val request = GetTransactionsRequest.of("USDC", null, null, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT"),
        eq("USDC"),
        isNull(),
        isNull(),
        any(),
        any(),
        capture(pageableSlot)
      )
    }
    assertEquals(TransactionQueryLimits.DEFAULT_LIMIT, pageableSlot.captured.pageSize)
    assertEquals(0, pageableSlot.captured.pageNumber)
  }

  @Test
  fun `findTransactions respects provided limit`() {
    val request = GetTransactionsRequest.of("USDC", null, 50, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        capture(pageableSlot)
      )
    }
    assertEquals(50, pageableSlot.captured.pageSize)
  }

  @Test
  fun `findTransactions caps limit at MAX_LIMIT`() {
    val request = GetTransactionsRequest.of("USDC", null, 50000, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        capture(pageableSlot)
      )
    }
    assertEquals(TransactionQueryLimits.MAX_LIMIT, pageableSlot.captured.pageSize)
  }

  @Test
  fun `findTransactions passes kind filter to query`() {
    val request = GetTransactionsRequest.of("USDC", "deposit", 10, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT"),
        eq("USDC"),
        isNull(),
        eq("deposit"),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions passes date filters to query`() {
    val request = GetTransactionsRequest.of("USDC", null, 10, "2024-01-01T00:00:00Z", null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val noOlderThanSlot = slot<Instant>()
    verify {
      txnRepo.findTransactionsWithFilters(
        any(),
        any(),
        any(),
        any(),
        capture(noOlderThanSlot),
        any(),
        any()
      )
    }
    assertEquals(Instant.parse("2024-01-01T00:00:00Z"), noOlderThanSlot.captured)
  }

  @Test
  fun `findTransactions with accountMemo uses memo query`() {
    val request = GetTransactionsRequest.of("USDC", null, 10, null, null, null)

    every {
      txnRepo.findTransactionsWithMemoAndFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns listOf(rowWithoutColumns())

    store.findTransactions("GACCOUNT", "12345", "USDC", null, request)

    verify {
      txnRepo.findTransactionsWithMemoAndFilters(
        eq("GACCOUNT"),
        eq("12345"),
        eq("USDC"),
        isNull(),
        any(),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions with accountMemo falls back to legacy format when empty`() {
    val request = GetTransactionsRequest.of("USDC", null, 10, null, null, null)

    every {
      txnRepo.findTransactionsWithMemoAndFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns emptyList()

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", "12345", "USDC", null, request)

    // First tries with memo
    verify {
      txnRepo.findTransactionsWithMemoAndFilters(
        eq("GACCOUNT"),
        eq("12345"),
        eq("USDC"),
        isNull(),
        any(),
        any(),
        any(),
        any()
      )
    }
    // Falls back to legacy account:memo format
    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT:12345"),
        eq("USDC"),
        isNull(),
        any(),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions with paging_id resolves olderThan from transaction`() {
    val pagingTxn = JdbcSep24Transaction()
    val pagingTime = Instant.parse("2024-06-15T12:00:00Z")
    pagingTxn.startedAt = pagingTime
    pagingTxn.webAuthAccount = "GACCOUNT"

    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn
    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    val request = GetTransactionsRequest.of("USDC", null, 10, null, "paging-txn-id", null)
    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val olderThanSlot = slot<Instant>()
    verify {
      txnRepo.findTransactionsWithFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        capture(olderThanSlot),
        any()
      )
    }
    assertEquals(pagingTime, olderThanSlot.captured)
  }

  @Test
  fun `findTransactions with invalid noOlderThan throws SepValidationException`() {
    val request = GetTransactionsRequest.of("USDC", null, 10, "not-a-date", null, null)

    assertThrows<SepValidationException> {
      store.findTransactions("GACCOUNT", null, "USDC", null, request)
    }
  }

  @Test
  fun `findTransactions with zero or negative limit uses default`() {
    val request = GetTransactionsRequest.of("USDC", null, 0, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        capture(pageableSlot)
      )
    }
    assertEquals(TransactionQueryLimits.DEFAULT_LIMIT, pageableSlot.captured.pageSize)
  }

  @Test
  fun `findTransactions forwards the issuer and ignores the raw asset code of the request`() {
    // The service hands over the parsed code and issuer; the request still carries the raw form.
    val request = GetTransactionsRequest.of("stellar:USDC:GISSUER", null, 10, null, null, null)

    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", null, "USDC", "GISSUER", request)

    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT"),
        eq("USDC"),
        eq("GISSUER"),
        any(),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions forwards the issuer to the memo query and its legacy fallback`() {
    // The request still carries the raw stellar: form; only the explicit arguments may reach the
    // repo.
    val request = GetTransactionsRequest.of("stellar:USDC:GISSUER", null, 10, null, null, null)

    every {
      txnRepo.findTransactionsWithMemoAndFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns emptyList()
    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    store.findTransactions("GACCOUNT", "12345", "USDC", "GISSUER", request)

    verify {
      txnRepo.findTransactionsWithMemoAndFilters(
        eq("GACCOUNT"),
        eq("12345"),
        eq("USDC"),
        eq("GISSUER"),
        any(),
        any(),
        any(),
        any()
      )
    }
    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT:12345"),
        eq("USDC"),
        eq("GISSUER"),
        any(),
        any(),
        any(),
        any()
      )
    }
  }

  private fun pagingTxn(account: String?, memo: String?) =
    JdbcSep24Transaction().apply {
      webAuthAccount = account
      webAuthAccountMemo = memo
      startedAt = Instant.parse("2024-06-15T12:00:00Z")
    }

  private fun assertPagingRejected(accountId: String, accountMemo: String?) {
    val request = GetTransactionsRequest.of("USDC", null, 10, null, "paging-txn-id", null)

    val ex =
      assertThrows<SepValidationException> {
        store.findTransactions(accountId, accountMemo, "USDC", null, request)
      }

    assertEquals("invalid paging_id field: paging-txn-id", ex.message)
  }

  /** Acceptance is proven by the `olderThan` the repo receives, not by the absence of an error. */
  private fun assertPagingAccepted(
    accountId: String,
    accountMemo: String?,
    txn: JdbcSep24Transaction
  ) {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns txn
    every {
      txnRepo.findTransactionsWithMemoAndFilters(
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any(),
        any()
      )
    } returns emptyList()
    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()
    val request = GetTransactionsRequest.of("USDC", null, 10, null, "paging-txn-id", null)

    store.findTransactions(accountId, accountMemo, "USDC", null, request)

    val olderThanSlot = slot<Instant>()
    if (accountMemo == null) {
      verify {
        txnRepo.findTransactionsWithFilters(
          any(),
          any(),
          any(),
          any(),
          any(),
          capture(olderThanSlot),
          any()
        )
      }
    } else {
      verify {
        txnRepo.findTransactionsWithMemoAndFilters(
          any(),
          any(),
          any(),
          any(),
          any(),
          any(),
          capture(olderThanSlot),
          any()
        )
      }
    }
    assertEquals(txn.startedAt, olderThanSlot.captured)
  }

  @Test
  fun `findTransactions with paging_id accepts a memo caller's own memo-column row`() {
    assertPagingAccepted("GACCOUNT", "12345", pagingTxn("GACCOUNT", "12345"))
  }

  @Test
  fun `findTransactions with paging_id rejects another account's legacy account-memo row`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns
      pagingTxn("GOTHER:12345", null)

    assertPagingRejected("GACCOUNT", "12345")
  }

  @Test
  fun `findTransactions with paging_id accepts a muxed caller's own row`() {
    assertPagingAccepted("MMUXEDACCOUNT", null, pagingTxn("MMUXEDACCOUNT", null))
  }

  @Test
  fun `findTransactions with paging_id accepts the legacy account-memo row for its memo caller`() {
    assertPagingAccepted("GACCOUNT", "12345", pagingTxn("GACCOUNT:12345", null))
  }

  @Test
  fun `findTransactions with paging_id rejects another account's transaction like a missing one`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn("GOTHER", null)

    assertPagingRejected("GACCOUNT", null)
  }

  @Test
  fun `findTransactions with paging_id rejects another memo's transaction on the same account`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn("GACCOUNT", "99999")
    assertPagingRejected("GACCOUNT", "12345")

    // a memo-less caller must not page a memo-scoped row either
    assertPagingRejected("GACCOUNT", null)
  }

  @Test
  fun `findTransactions with paging_id rejects a G-stored transaction for a muxed caller`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn("GACCOUNT", null)

    assertPagingRejected("MMUXEDACCOUNT", null)
  }

  @Test
  fun `findTransactions with paging_id rejects a transaction that does not exist`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns null

    assertPagingRejected("GACCOUNT", null)
  }

  @Test
  fun `findTransactions with paging_id rejects a memo-less row of the same account for a memo caller`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn("GACCOUNT", null)

    assertPagingRejected("GACCOUNT", "12345")
  }

  @Test
  fun `findTransactions with paging_id rejects a legacy account-memo row that also has a memo column`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns
      pagingTxn("GACCOUNT:12345", "99999")

    assertPagingRejected("GACCOUNT", "12345")
  }

  @Test
  fun `findTransactions with paging_id rejects a legacy account-memo row of another memo`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns
      pagingTxn("GACCOUNT:99999", null)
    assertPagingRejected("GACCOUNT", "12345")

    // a memo that is only a prefix of the caller's memo is still another memo
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns
      pagingTxn("GACCOUNT:1234", null)
    assertPagingRejected("GACCOUNT", "12345")
  }

  @Test
  fun `findTransactions with paging_id rejects a row without an owner`() {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn(null, null)

    assertPagingRejected("GACCOUNT", null)
    assertPagingRejected("GACCOUNT", "12345")
  }

  // ---- HackerOne #4265645 / ANCHOR-1628: bound the paging_id and no_older_than echo ----------

  // 69 characters; the longest plausible zoned date (a long region id and nanoseconds).
  private val longZonedDate =
    "2023-12-31T23:00:00.123456789+01:00[America/Argentina/ComodRivadavia]"

  private val noRow = null as JdbcSep24Transaction?

  private fun listWith(pagingId: String?, noOlderThan: String?) {
    val request = GetTransactionsRequest.of("USDC", null, 10, noOlderThan, pagingId, null)
    store.findTransactions("GACCOUNT", null, "USDC", null, request)
  }

  /** Runs a listing that reaches the query and returns the `noOlderThan` the repo received. */
  private fun noOlderThanReceived(noOlderThan: String): Instant {
    clearMocks(txnRepo, answers = false)
    every {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()
    listWith(null, noOlderThan)
    val slot = slot<Instant>()
    verify {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), capture(slot), any(), any())
    }
    return slot.captured
  }

  @Test
  fun `regression an unknown paging_id is echoed within the bound`() {
    for (id in listOf("paging-txn-id", "3c1d2a40-7a63-4f0e-9d6b-1f2e3a4b5c6d", "")) {
      every { txnRepo.findOneByTransactionId(id) } returns noRow
      val ex = assertThrows<SepValidationException> { listWith(id, null) }
      assertEquals("invalid paging_id field: $id", ex.message)
      verify(exactly = 1) { txnRepo.findOneByTransactionId(id) }
    }
    verify(exactly = 0) {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any(), any())
    }
  }

  // Values over the bound: just over it, and the reporter's 1,000,000 characters (letters and the
  // control character Gson writes as six).
  private fun overBoundValues(): List<String> =
    listOf("A".repeat(256), "A".repeat(1_000_000), "\u0001".repeat(1_000_000)).onEach {
      assertTrue(it.length == 256 || it.length == 1_000_000)
    }

  private fun assertNoPartOfValue(message: String?, value: String) {
    assertNotNull(message)
    assertFalse(message!!.contains(value.take(20)), "the message repeats part of the value")
    assertTrue(message.length < 100, "the message is ${message.length} characters")
  }

  @Test
  fun `findTransactions refuses a paging_id over the bound before any repository call`() {
    for (value in overBoundValues()) {
      val ex = assertThrows<SepValidationException> { listWith(value, null) }
      assertEquals("invalid paging_id field", ex.message)
      assertNoPartOfValue(ex.message, value)
    }
    verify { txnRepo wasNot Called }
  }

  @Test
  fun `findTransactions refuses a no_older_than over the bound before any repository call`() {
    for (value in overBoundValues()) {
      val ex = assertThrows<SepValidationException> { listWith(null, value) }
      assertEquals("invalid no_older_than field", ex.message)
      assertNoPartOfValue(ex.message, value)
    }
    verify { txnRepo wasNot Called }
  }

  @Test
  fun `findTransactions refuses an over-bound value from a memo caller before any repository call`() {
    val value = "\u0001".repeat(1_000_000)
    val request = GetTransactionsRequest.of("USDC", null, 10, null, value, null)

    val ex =
      assertThrows<SepValidationException> {
        store.findTransactions("GACCOUNT", "12345", "USDC", null, request)
      }

    assertEquals("invalid paging_id field", ex.message)
    verify { txnRepo wasNot Called }
  }

  @Test
  fun `findTransactions looks up a paging_id of exactly 255 characters once`() {
    val id = "b".repeat(255)
    assertEquals(255, id.length)
    every { txnRepo.findOneByTransactionId(id) } returns noRow

    val ex = assertThrows<SepValidationException> { listWith(id, null) }

    assertEquals("invalid paging_id field: $id", ex.message)
    verify(exactly = 1) { txnRepo.findOneByTransactionId(id) }
  }

  @Test
  fun `findTransactions parses a no_older_than of exactly 255 characters`() {
    val value = "c".repeat(255)
    assertEquals(255, value.length)

    val ex = assertThrows<SepValidationException> { listWith(null, value) }

    assertEquals("invalid no_older_than field: $value", ex.message)
  }

  @Test
  fun `regression a no_older_than that does not parse is echoed within the bound`() {
    val ex = assertThrows<SepValidationException> { listWith(null, "not-a-date") }
    assertEquals("invalid no_older_than field: not-a-date", ex.message)
  }

  @Test
  fun `regression valid no_older_than dates parse to the same instant`() {
    assertEquals(Instant.parse("2024-01-01T00:00:00Z"), noOlderThanReceived("2024-01-01T00:00:00Z"))
    assertEquals(69, longZonedDate.length)
    assertEquals(
      Instant.parse("2023-12-31T22:00:00.123456789Z"),
      noOlderThanReceived(longZonedDate)
    )
  }
}
