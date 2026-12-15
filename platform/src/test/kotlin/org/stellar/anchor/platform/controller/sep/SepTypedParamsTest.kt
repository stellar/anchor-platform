package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.RequestParam
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.sep.sep24.GetTransactionsRequest as Sep24GetTransactionsRequest
import org.stellar.anchor.api.sep.sep24.GetTransactionsResponse as Sep24GetTransactionsResponse
import org.stellar.anchor.api.sep.sep6.GetTransactionsRequest as Sep6GetTransactionsRequest
import org.stellar.anchor.api.sep.sep6.GetTransactionsResponse as Sep6GetTransactionsResponse
import org.stellar.anchor.api.sep.sep6.StartDepositExchangeRequest
import org.stellar.anchor.api.sep.sep6.StartDepositRequest
import org.stellar.anchor.api.sep.sep6.StartDepositResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep24.Sep24Service
import org.stellar.anchor.sep6.Sep6Service
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

/**
 * S10LOG-20..22 (#4289029, #4289281): SEP-6 and SEP-24 `limit` and SEP-6
 * `claimable_balances_supported` are bound as Strings, so Spring never converts them, and our
 * parsing reaches the services.
 */
@ExtendWith(LockAndMockTest::class)
class SepTypedParamsTest {
  private val sep6Service = mockk<Sep6Service>(relaxed = true)
  private val sep24Service = mockk<Sep24Service>(relaxed = true)
  private val token = mockk<WebAuthJwt>(relaxed = true)
  private val sigma = "Σ".repeat(40_000)
  private val longLimit = "a".repeat(100_000)

  private val mvc: MockMvc =
    MockMvcBuilders.standaloneSetup(
        Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true)),
        Sep24Controller(sep24Service, mockk<TransactionCreationRateLimiter>(relaxed = true)),
      )
      .setControllerAdvice(SepControllerExceptionHandler())
      .setMessageConverters(GsonHttpMessageConverter(GsonUtils.getInstance()))
      .build()

  private fun perform(path: String, vararg params: Pair<String, String>): MvcResult {
    val request = get(path).requestAttr(JWT_TOKEN, token)
    params.forEach { (name, value) -> request.param(name, value) }
    return mvc.perform(request).andReturn()
  }

  private fun depositFlag(vararg flag: Pair<String, String>): Boolean? {
    val captured = slot<StartDepositRequest>()
    every { sep6Service.deposit(any(), capture(captured)) } returns
      StartDepositResponse.builder().build()
    val result = perform("/sep6/deposit", "asset_code" to "USDC", *flag)
    assertEquals(200, result.response.status)
    return captured.captured.claimableBalancesSupported
  }

  private fun depositExchangeFlag(vararg flag: Pair<String, String>): Boolean? {
    val captured = slot<StartDepositExchangeRequest>()
    every { sep6Service.depositExchange(any(), capture(captured)) } returns
      StartDepositResponse.builder().build()
    val result =
      perform(
        "/sep6/deposit-exchange",
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        *flag,
      )
    assertEquals(200, result.response.status)
    return captured.captured.claimableBalancesSupported
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "depositExchange", "sep6Transactions", "sep24Transactions"])
  fun `the typed parameters are declared as String`(route: String) {
    val (type, name) =
      when (route) {
        "deposit" -> Sep6Controller::class.java to "deposit"
        "depositExchange" -> Sep6Controller::class.java to "depositExchange"
        "sep6Transactions" -> Sep6Controller::class.java to "getTransactions"
        else -> Sep24Controller::class.java to "getTransactions"
      }
    val wanted = if (route.startsWith("deposit")) "claimable_balances_supported" else "limit"
    val parameter =
      type.methods
        .filter { it.name == name }
        .flatMap { it.parameters.toList() }
        .single { it.getAnnotation(RequestParam::class.java)?.value == wanted }

    assertEquals(String::class.java, parameter.type)
  }

  @Test
  fun `deposit reads 40000 sigma characters as false without lower-casing them`() {
    val start = System.nanoTime()
    val flag = depositFlag("claimable_balances_supported" to sigma)
    val millis = (System.nanoTime() - start) / 1_000_000

    assertEquals(false, flag)
    assertTrue(millis < 1000, "took $millis ms")
  }

  @Test
  fun `deposit-exchange reads 40000 sigma characters as false without lower-casing them`() {
    val start = System.nanoTime()
    val flag = depositExchangeFlag("claimable_balances_supported" to sigma)
    val millis = (System.nanoTime() - start) / 1_000_000

    assertEquals(false, flag)
    assertTrue(millis < 1000, "took $millis ms")
  }

  @Test
  fun `both deposit routes read TRUE as true and an absent flag as null`() {
    assertEquals(true, depositFlag("claimable_balances_supported" to "TRUE"))
    assertNull(depositFlag())
    assertEquals(true, depositExchangeFlag("claimable_balances_supported" to "TRUE"))
    assertNull(depositExchangeFlag())
  }

  @Test
  fun `SEP-6 transactions passes a valid limit and refuses a long one with the fixed text`() {
    val captured = slot<Sep6GetTransactionsRequest>()
    every { sep6Service.findTransactions(any(), capture(captured)) } returns
      Sep6GetTransactionsResponse(listOf())

    val ok = perform("/sep6/transactions", "asset_code" to "USDC", "limit" to "5")
    assertEquals(200, ok.response.status)
    assertEquals(5, captured.captured.limit)

    val bad = perform("/sep6/transactions", "asset_code" to "USDC", "limit" to longLimit)
    assertEquals(400, bad.response.status)
    assertTrue(bad.response.contentAsString.contains("parameter is invalid."))
    assertTrue(bad.response.contentAsString.contains("limit"))
    assertFalse(bad.response.contentAsString.contains("a".repeat(20)))
    verify(exactly = 1) { sep6Service.findTransactions(any(), any()) }
  }

  @Test
  fun `SEP-24 transactions passes a valid limit and refuses a long one with the fixed text`() {
    val captured = slot<Sep24GetTransactionsRequest>()
    every { sep24Service.findTransactions(any(), capture(captured)) } returns
      Sep24GetTransactionsResponse()

    val ok = perform("/sep24/transactions", "asset_code" to "USDC", "limit" to "5")
    assertEquals(200, ok.response.status)
    assertEquals(5, captured.captured.limit)

    val bad = perform("/sep24/transactions", "asset_code" to "USDC", "limit" to longLimit)
    assertEquals(400, bad.response.status)
    assertTrue(bad.response.contentAsString.contains("parameter is invalid."))
    assertTrue(bad.response.contentAsString.contains("limit"))
    assertFalse(bad.response.contentAsString.contains("a".repeat(20)))
    verify(exactly = 1) { sep24Service.findTransactions(any(), any()) }
  }

  // S10LOG-27: the /transactions DEBUG lines log the parsed limit and cut the other values
  @ParameterizedTest
  @ValueSource(strings = ["/sep6/transactions", "/sep24/transactions"])
  @LockAndMockStatic([Log::class])
  fun `the transactions DEBUG line logs the parsed limit and cuts a long paging_id`(path: String) {
    val logger = CapturingLogger()
    every { Log.getLogger() } returns logger
    every { sep6Service.findTransactions(any(), any()) } returns
      Sep6GetTransactionsResponse(listOf())
    every { sep24Service.findTransactions(any(), any()) } returns Sep24GetTransactionsResponse()

    perform(path, "asset_code" to "USDC", "limit" to "5", "paging_id" to "p".repeat(100_000))

    val line = logger.debugLines.single { it.startsWith("/transactions asset_code=") }
    assertTrue(line.contains("limit=5"), line)
    assertTrue(line.contains("...(length=100000)"), line)
    assertFalse(line.contains("p".repeat(254)))
  }

  @ParameterizedTest
  @ValueSource(strings = ["/sep6/transactions", "/sep24/transactions"])
  @LockAndMockStatic([Log::class])
  fun `an invalid limit is refused before the transactions DEBUG line`(path: String) {
    val logger = CapturingLogger()
    every { Log.getLogger() } returns logger

    val result = perform(path, "asset_code" to "USDC", "limit" to longLimit)

    assertEquals(400, result.response.status)
    assertTrue(logger.debugLines.none { it.startsWith("/transactions asset_code=") })
    assertFalse(logger.allLines.any { it.contains("a".repeat(20)) })
  }
}
