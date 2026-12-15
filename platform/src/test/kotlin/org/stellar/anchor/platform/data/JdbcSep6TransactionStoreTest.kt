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
import org.stellar.anchor.api.sep.sep6.GetTransactionsRequest
import org.stellar.anchor.util.TransactionQueryLimits

class JdbcSep6TransactionStoreTest {

  @MockK(relaxed = true) private lateinit var txnRepo: JdbcSep6TransactionRepo

  private lateinit var store: JdbcSep6TransactionStore

  /** A list row the query selected no column of: the store maps it onto an empty transaction. */
  private fun rowWithoutColumns(): Tuple =
    mockk<Tuple> {
      every { elements } returns emptyList()
      every { toArray() } returns emptyArray()
    }

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    store = JdbcSep6TransactionStore(txnRepo)
  }

  @Test
  fun `findTransactions uses database-level pagination with default limit`() {
    val request = GetTransactionsRequest.builder().assetCode("USDC").build()

    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()

    store.findTransactions("GACCOUNT", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT"),
        eq("USDC"),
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
  fun `findTransactions with zero or negative limit uses default`() {
    val request = GetTransactionsRequest.builder().assetCode("USDC").limit(0).build()

    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()

    store.findTransactions("GACCOUNT", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), capture(pageableSlot))
    }
    assertEquals(TransactionQueryLimits.DEFAULT_LIMIT, pageableSlot.captured.pageSize)
  }

  @Test
  fun `findTransactions caps limit at MAX_LIMIT`() {
    val request = GetTransactionsRequest.builder().assetCode("USDC").limit(50000).build()

    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()

    store.findTransactions("GACCOUNT", null, request)

    val pageableSlot = slot<Pageable>()
    verify {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), capture(pageableSlot))
    }
    assertEquals(TransactionQueryLimits.MAX_LIMIT, pageableSlot.captured.pageSize)
  }

  @Test
  fun `findTransactions passes kind filter to query`() {
    val request =
      GetTransactionsRequest.builder().assetCode("USDC").kind("deposit").limit(10).build()

    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()

    store.findTransactions("GACCOUNT", null, request)

    verify {
      txnRepo.findTransactionsWithFilters(
        eq("GACCOUNT"),
        eq("USDC"),
        eq("deposit"),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions with accountMemo uses memo query`() {
    val request = GetTransactionsRequest.builder().assetCode("USDC").limit(10).build()

    every {
      txnRepo.findTransactionsWithMemoAndFilters(any(), any(), any(), any(), any(), any(), any())
    } returns listOf(rowWithoutColumns())

    store.findTransactions("GACCOUNT", "12345", request)

    verify {
      txnRepo.findTransactionsWithMemoAndFilters(
        eq("GACCOUNT"),
        eq("12345"),
        eq("USDC"),
        any(),
        any(),
        any(),
        any()
      )
    }
  }

  @Test
  fun `findTransactions with paging_id resolves olderThan from transaction`() {
    val pagingTxn = JdbcSep6Transaction()
    val pagingTime = Instant.parse("2024-06-15T12:00:00Z")
    pagingTxn.startedAt = pagingTime
    pagingTxn.webAuthAccount = "GACCOUNT"

    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns pagingTxn
    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()

    val request =
      GetTransactionsRequest.builder().assetCode("USDC").limit(10).pagingId("paging-txn-id").build()
    store.findTransactions("GACCOUNT", null, request)

    val olderThanSlot = slot<Instant>()
    verify {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), capture(olderThanSlot), any())
    }
    assertEquals(pagingTime, olderThanSlot.captured)
  }

  @Test
  fun `findTransactions with invalid paging_id throws SepValidationException`() {
    every { txnRepo.findOneByTransactionId("bad-id") } returns null

    val request = GetTransactionsRequest.builder().assetCode("USDC").pagingId("bad-id").build()

    assertThrows<SepValidationException> { store.findTransactions("GACCOUNT", null, request) }
  }

  private fun pagingRow(owner: String?, memo: String?, startedAt: Instant): JdbcSep6Transaction =
    JdbcSep6Transaction().apply {
      webAuthAccount = owner
      webAuthAccountMemo = memo
      this.startedAt = startedAt
    }

  /**
   * The caller's `accountId`/`accountMemo` page with `row`; returns the `olderThan` it was given.
   */
  private fun pageWith(row: JdbcSep6Transaction, accountId: String, accountMemo: String?): Instant {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns row
    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()
    every {
      txnRepo.findTransactionsWithMemoAndFilters(any(), any(), any(), any(), any(), any(), any())
    } returns emptyList()

    val request =
      GetTransactionsRequest.builder().assetCode("USDC").pagingId("paging-txn-id").build()
    store.findTransactions(accountId, accountMemo, request)

    val olderThanSlot = slot<Instant>()
    if (accountMemo == null) {
      verify {
        txnRepo.findTransactionsWithFilters(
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
          capture(olderThanSlot),
          any()
        )
      }
    }
    return olderThanSlot.captured
  }

  /** Every ownership mismatch must answer exactly like a nonexistent id, and run no listing. */
  private fun assertPagingRejected(
    row: JdbcSep6Transaction?,
    accountId: String,
    accountMemo: String?
  ) {
    every { txnRepo.findOneByTransactionId("paging-txn-id") } returns row

    val request =
      GetTransactionsRequest.builder().assetCode("USDC").pagingId("paging-txn-id").build()
    val ex =
      assertThrows<SepValidationException> {
        store.findTransactions(accountId, accountMemo, request)
      }

    assertEquals("invalid paging_id field: paging-txn-id", ex.message)
    verify(exactly = 0) {
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any())
    }
    verify(exactly = 0) {
      txnRepo.findTransactionsWithMemoAndFilters(any(), any(), any(), any(), any(), any(), any())
    }
  }

  @Test
  fun `findTransactions pages from an own no-memo row`() {
    val time = Instant.parse("2024-06-15T12:00:00Z")

    assertEquals(time, pageWith(pagingRow("GACCOUNT", null, time), "GACCOUNT", null))
  }

  @Test
  fun `findTransactions pages from an own memo row`() {
    val time = Instant.parse("2024-06-16T12:00:00Z")

    assertEquals(time, pageWith(pagingRow("GACCOUNT", "111", time), "GACCOUNT", "111"))
  }

  @Test
  fun `findTransactions pages from an own muxed row`() {
    val time = Instant.parse("2024-06-17T12:00:00Z")

    assertEquals(time, pageWith(pagingRow("MMUXED", null, time), "MMUXED", null))
  }

  @Test
  fun `findTransactions rejects a paging_id owned by a different account`() {
    assertPagingRejected(pagingRow("GOTHER", null, Instant.now()), "GACCOUNT", null)
  }

  @Test
  fun `findTransactions rejects a paging_id owned by a different memo`() {
    assertPagingRejected(pagingRow("GACCOUNT", "111", Instant.now()), "GACCOUNT", "222")
  }

  @Test
  fun `findTransactions rejects a memo row for a caller without a memo`() {
    assertPagingRejected(pagingRow("GACCOUNT", "111", Instant.now()), "GACCOUNT", null)
  }

  @Test
  fun `findTransactions rejects a no-memo row for a caller with a memo`() {
    assertPagingRejected(pagingRow("GACCOUNT", null, Instant.now()), "GACCOUNT", "111")
  }

  @Test
  fun `findTransactions rejects a G row for a muxed caller`() {
    assertPagingRejected(pagingRow("GACCOUNT", null, Instant.now()), "MMUXED", null)
  }

  @Test
  fun `findTransactions rejects a muxed row for a G caller`() {
    assertPagingRejected(pagingRow("MMUXED", null, Instant.now()), "GACCOUNT", null)
  }

  @Test
  fun `findTransactions rejects a nonexistent paging_id with the same message`() {
    assertPagingRejected(null, "GACCOUNT", null)
  }

  @Test
  fun `findTransactions rejects a paging_id of a row without an owner`() {
    assertPagingRejected(pagingRow(null, null, Instant.now()), "GACCOUNT", null)
    assertPagingRejected(pagingRow(null, null, Instant.now()), "GACCOUNT", "111")
  }

  @Test
  fun `findTransactions with invalid noOlderThan throws SepValidationException`() {
    val request =
      GetTransactionsRequest.builder().assetCode("USDC").noOlderThan("not-a-date").build()

    assertThrows<SepValidationException> { store.findTransactions("GACCOUNT", null, request) }
  }

  // ---- HackerOne #4265645 / ANCHOR-1628: bound the paging_id and no_older_than echo ----------

  // 69 characters; the longest plausible zoned date (a long region id and nanoseconds).
  private val longZonedDate =
    "2023-12-31T23:00:00.123456789+01:00[America/Argentina/ComodRivadavia]"

  private val noRow = null as JdbcSep6Transaction?

  private fun listWith(pagingId: String?, noOlderThan: String?) {
    val request =
      GetTransactionsRequest.builder()
        .assetCode("USDC")
        .limit(10)
        .pagingId(pagingId)
        .noOlderThan(noOlderThan)
        .build()
    store.findTransactions("GACCOUNT", null, request)
  }

  /** Runs a listing that reaches the query and returns the `noOlderThan` the repo received. */
  private fun noOlderThanReceived(noOlderThan: String): Instant {
    clearMocks(txnRepo, answers = false)
    every { txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any()) } returns
      emptyList()
    listWith(null, noOlderThan)
    val slot = slot<Instant>()
    verify { txnRepo.findTransactionsWithFilters(any(), any(), any(), capture(slot), any(), any()) }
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
      txnRepo.findTransactionsWithFilters(any(), any(), any(), any(), any(), any())
    }
  }

  // Values over the bound: just over it, and 1,000,000 characters (letters and the control
  // character Gson writes as six).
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
    val request = GetTransactionsRequest.builder().assetCode("USDC").pagingId(value).build()

    val ex =
      assertThrows<SepValidationException> { store.findTransactions("GACCOUNT", "12345", request) }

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
