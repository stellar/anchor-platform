package org.stellar.anchor.platform.controller.sep

import io.mockk.*
import io.mockk.impl.annotations.MockK
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.sep.sep31.Sep31GetTransactionResponse
import org.stellar.anchor.api.sep.sep31.Sep31PatchTransactionRequest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest.Sep31TxnFields
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.utils.RequestLoggerFilter.ATTRIBUTE_CLIENT_IP_ADDRESS
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep31.Sep31Service
import org.stellar.anchor.util.Log

// ANCHOR-1540 (HackerOne #4207658): the SEP-31 request lines are written at DEBUG through
// `debugF`, which renders the object with `toString()` and never consults @PII.
@ExtendWith(LockAndMockTest::class)
class Sep31ControllerTest {
  @MockK(relaxed = true) private lateinit var sep31Service: Sep31Service
  @MockK(relaxed = true) private lateinit var rateLimiter: TransactionCreationRateLimiter

  private lateinit var controller: Sep31Controller
  private val logger = CapturingLogger()

  private val receiverFields =
    Sep31TxnFields(
      hashMapOf(
        "receiver_account_number" to "123456789012345678",
        "receiver_routing_number" to "021000021",
        "type" to "SWIFT",
      )
    )

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    controller = Sep31Controller(sep31Service, rateLimiter)
  }

  private fun requestWithToken(clientIp: String? = "203.0.113.9"): HttpServletRequest {
    val request = mockk<HttpServletRequest>(relaxed = true)
    every { request.getAttribute(any()) } returns null
    every { request.getAttribute(JWT_TOKEN) } returns mockk<WebAuthJwt>(relaxed = true)
    every { request.getAttribute(ATTRIBUTE_CLIENT_IP_ADDRESS) } returns clientIp
    return request
  }

  // DBGLOG-01, DBGLOG-02
  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction DEBUG line excludes receiver fields and client IP and keeps diagnostics`() {
    every { Log.getLogger() } returns logger

    val request = Sep31PostTransactionRequest()
    request.amount = "100.4207"
    request.assetCode = "USD"
    request.quoteId = "quote-4207658"
    request.fields = receiverFields

    controller.postTransaction(requestWithToken(), request)

    assertTrue(logger.debugLines.isNotEmpty())
    val allLogged = logger.debugLines.joinToString("\n")
    assertFalse(allLogged.contains("123456789012345678"))
    assertFalse(allLogged.contains("021000021"))
    assertFalse(allLogged.contains("203.0.113.9"))
    assertTrue(allLogged.contains("100.4207"))
    assertTrue(allLogged.contains("USD"))
    assertTrue(allLogged.contains("quote-4207658"))
  }

  private fun controlChars(length: Int): String = String(CharArray(length) { '\u0001' })

  // ANCHOR-1624 (HackerOne #4265236, validation round): LOGV-15, LOGV-17
  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction DEBUG line is the bounded view of the request`() {
    every { Log.getLogger() } returns logger

    val request = Sep31PostTransactionRequest()
    request.amount = "100.4207"
    request.assetCode = "USD"
    request.quoteId = "quote-4207658"
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.receiverId = "RECEIVER-SENTINEL-91c2"
    request.refundMemo = "MEMO-SENTINEL-55d0"
    request.fields = receiverFields

    controller.postTransaction(requestWithToken(), request)

    assertEquals(
      listOf(
        """POST /transactions request:{"values":{"amount":"100.4207","asset_code":"USD","quote_id":"quote-4207658"}}"""
      ),
      logger.debugLines.filter { it.startsWith("POST /transactions request:") },
    )
  }

  // LOGV-16: the reporter's refund_memo and every other free string stay out of the line
  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction DEBUG line does not carry a refund_memo of 1047000 characters`() {
    every { Log.getLogger() } returns logger
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)

    val request = Sep31PostTransactionRequest()
    request.amount = "100.4207"
    request.assetCode = "USD"
    request.refundMemo = reporterValue

    controller.postTransaction(requestWithToken(), request)

    val lines = logger.debugLines.filter { it.startsWith("POST /transactions request:") }
    assertEquals(1, lines.size)
    assertFalse(lines[0].contains("\\u0001"))
    assertTrue(lines[0].length < 12_000, "line of ${lines[0].length} chars")
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction DEBUG line stays under 12000 characters with every string at 1047000`() {
    every { Log.getLogger() } returns logger
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)

    val request = Sep31PostTransactionRequest()
    request.amount = reporterValue
    request.assetCode = reporterValue
    request.assetIssuer = reporterValue
    request.destinationAsset = reporterValue
    request.quoteId = reporterValue
    request.senderId = reporterValue
    request.receiverId = reporterValue
    request.fundingMethod = reporterValue
    request.lang = reporterValue
    request.refundMemo = reporterValue
    request.refundMemoType = reporterValue

    controller.postTransaction(requestWithToken(), request)

    val lines = logger.debugLines.filter { it.startsWith("POST /transactions request:") }
    assertEquals(1, lines.size)
    assertTrue(lines[0].length < 12_000, "line of ${lines[0].length} chars")
    assertEquals(8, Regex("\\.\\.\\.\\(length 1047000\\)").findAll(lines[0]).count())
  }

  // LOGV-16: the cost of the line no longer depends on the size of the request strings
  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction allocation does not grow with the size of the request strings`() {
    every { Log.getLogger() } returns logger
    val mx =
      java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(
      mx.isThreadAllocatedMemorySupported && mx.isThreadAllocatedMemoryEnabled
    )
    fun measure(value: String): Long {
      val request = Sep31PostTransactionRequest()
      request.amount = "100.4207"
      request.assetCode = "USD"
      request.refundMemo = value
      request.destinationAsset = value
      request.fundingMethod = value
      val servletRequest = requestWithToken()
      repeat(5) { controller.postTransaction(servletRequest, request) }
      val tid = Thread.currentThread().id
      val before = mx.getThreadAllocatedBytes(tid)
      controller.postTransaction(servletRequest, request)
      return mx.getThreadAllocatedBytes(tid) - before
    }
    val reporterValue = controlChars(1_047_000)
    assertEquals(1_047_000, reporterValue.length)

    val shortBytes = measure("a".repeat(56))
    val reporterBytes = measure(reporterValue)

    assertTrue(
      reporterBytes - shortBytes < 256 * 1024,
      "short values $shortBytes B, reporter values $reporterBytes B",
    )
  }

  // Edge case: the client IP is null when the request logger is disabled (the shipped default)
  @Test
  @LockAndMockStatic([Log::class])
  fun `test postTransaction with a null client IP logs the line without throwing`() {
    every { Log.getLogger() } returns logger

    val request = Sep31PostTransactionRequest()
    request.amount = "100.4207"
    request.assetCode = "USD"
    request.fields = receiverFields

    controller.postTransaction(requestWithToken(clientIp = null), request)

    assertTrue(logger.debugLines.isNotEmpty())
    val allLogged = logger.debugLines.joinToString("\n")
    assertTrue(allLogged.contains("100.4207"))
    assertFalse(allLogged.contains("123456789012345678"))
  }

  // DBGLOG-03, DBGLOG-04
  @Test
  @LockAndMockStatic([Log::class])
  fun `test patchTransaction DEBUG line excludes receiver fields and keeps the id`() {
    every { Log.getLogger() } returns logger
    every { sep31Service.patchTransaction(any(), any()) } returns
      mockk<Sep31GetTransactionResponse>(relaxed = true)

    val request = Sep31PatchTransactionRequest.builder().fields(receiverFields).build()

    controller.patchTransaction(requestWithToken(), "txn-id-4207658", request)

    assertTrue(logger.debugLines.isNotEmpty())
    val allLogged = logger.debugLines.joinToString("\n")
    assertFalse(allLogged.contains("123456789012345678"))
    assertFalse(allLogged.contains("021000021"))
    assertTrue(allLogged.contains("txn-id-4207658"))
  }

  // DBGLOG-08
  @Test
  @LockAndMockStatic([Log::class])
  fun `test patchTransaction with a null body logs the id without throwing`() {
    every { Log.getLogger() } returns logger
    every { sep31Service.patchTransaction(any(), any()) } returns
      mockk<Sep31GetTransactionResponse>(relaxed = true)

    controller.patchTransaction(requestWithToken(), "txn-id-4207658", null)

    assertTrue(logger.debugLines.isNotEmpty())
    assertTrue(logger.debugLines.joinToString("\n").contains("txn-id-4207658"))
  }

  // DBGLOG-05: the exclusion lives on the DTO, so any JSON-based Log method honors it
  @Test
  @LockAndMockStatic([Log::class])
  fun `test Sep31PatchTransactionRequest fields are excluded by every JSON Log method`() {
    every { Log.getLogger() } returns logger
    val request = Sep31PatchTransactionRequest.builder().id("txn-1").fields(receiverFields).build()

    Log.info("patch:", request)
    Log.debug("patch:", request)
    Log.trace("patch:", request)

    // other threads may share the mocked logger, so look only at this test's own lines
    val ownLines = logger.allLines.filter { it.startsWith("patch:") }
    assertEquals(3, ownLines.size)
    val allLogged = ownLines.joinToString("\n")
    assertTrue(allLogged.contains("txn-1"))
    assertFalse(allLogged.contains("123456789012345678"))
    assertFalse(allLogged.contains("021000021"))
  }
}
