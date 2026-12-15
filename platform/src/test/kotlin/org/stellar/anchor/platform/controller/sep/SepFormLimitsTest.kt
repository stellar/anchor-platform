package org.stellar.anchor.platform.controller.sep

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import java.net.URLEncoder
import java.util.Base64
import java.util.Calendar
import java.util.Random
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.stellar.anchor.api.sep.sep10.ValidationRequest as Sep10ValidationRequest
import org.stellar.anchor.api.sep.sep10.ValidationResponse
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.api.sep.sep45.ValidationRequest as Sep45ValidationRequest
import org.stellar.anchor.api.sep.sep45.ValidationResponse as Sep45ValidationResponse
import org.stellar.anchor.api.sep.sep6.StartDepositRequest
import org.stellar.anchor.api.sep.sep6.StartDepositResponse
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.sep12.Sep12Service
import org.stellar.anchor.sep45.Sep45Service
import org.stellar.anchor.sep6.Sep6Service
import org.stellar.sdk.KeyPair
import org.stellar.sdk.MemoId
import org.stellar.sdk.Network
import org.stellar.sdk.Sep10Challenge
import org.stellar.sdk.TimeBounds

/**
 * The form limits live on Tomcat's connector, which MockMvc skips: every case here starts a real
 * Tomcat through [SepFormStack] and talks to it over a raw socket, chunked or with a
 * Content-Length.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SepFormLimitsTest {
  private val sep10 = mockk<Sep10Service>()
  private val sep45 = mockk<Sep45Service>()
  private val sep12 = mockk<Sep12Service>()
  private val sep6 = mockk<Sep6Service>()
  private lateinit var stack: SepFormStack

  private val maxForm = 16384
  private val maxParams = 100

  private val tooLargeBody = """{"error":"The request body is too large."}"""
  private val transactionMissing = """{"error":"The \"transaction\" parameter is missing."}"""
  private val entriesMissing = """{"error":"The \"authorization_entries\" parameter is missing."}"""

  @BeforeAll
  fun start() {
    // PlatformIntegrationHelperTest mocks Calendar statically and never undoes it. Tomcat's cookie
    // processor reads Calendar when it first loads and, with the mock in place, fails for the rest
    // of the JVM, so a Tomcat started in this class must see the real Calendar.
    unmockkStatic(Calendar::class)
    val config =
      SepServerConfig().apply {
        maxRequestBodySize = 1048576
        maxFormBodySize = maxForm.toLong()
        maxParameterCount = maxParams
        maxPartHeaderLines = 8
      }
    stack = SepFormStack(sep10, sep45, sep12, sep6, config)
  }

  @AfterAll fun stop() = stack.close()

  @BeforeEach
  fun reset() {
    clearAllMocks()
    stack.probe.seen.clear()
  }

  private val sep10Request = slot<Sep10ValidationRequest>()
  private val sep45Request = slot<Sep45ValidationRequest>()

  private fun answerSep10() {
    every { sep10.validateChallenge(capture(sep10Request)) } returns ValidationResponse.of("jwt")
  }

  private fun answerSep45() {
    every { sep45.validate(capture(sep45Request)) } returns
      Sep45ValidationResponse.builder().token("jwt").build()
  }

  /** `name=AAAA...` of exactly [total] bytes. */
  private fun form(name: String, total: Int): ByteArray =
    ("$name=" + "A".repeat(total - name.length - 1)).toByteArray()

  private fun post(path: String, body: ByteArray, chunked: Boolean) =
    RawHttp.post(stack.port, path, body, chunked)

  // SEPFORM-05
  @Test
  fun `a chunked auth form of exactly the limit reaches the service`() {
    answerSep10()

    val response = post("/auth", form("transaction", maxForm), chunked = true)

    assertEquals(200, response.status)
    assertTrue(response.body.contains("\"token\":\"jwt\""), response.body)
    assertEquals("A".repeat(maxForm - "transaction=".length), sep10Request.captured.transaction)
  }

  // SEPFORM-05
  @Test
  fun `an auth form of exactly the limit with a Content-Length reaches the service`() {
    answerSep10()

    val response = post("/auth", form("transaction", maxForm), chunked = false)

    assertEquals(200, response.status)
    assertEquals("A".repeat(maxForm - "transaction=".length), sep10Request.captured.transaction)
  }

  // SEPFORM-03, SEPFORM-06
  @Test
  fun `a chunked auth form one byte over the limit is refused and never parsed`() {
    answerSep10()

    val response = post("/auth", form("transaction", maxForm + 1), chunked = true)

    assertEquals(400, response.status)
    assertEquals(transactionMissing, response.body)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-04, SEPFORM-06
  @Test
  fun `an auth form one byte over the limit with a Content-Length is refused and never parsed`() {
    answerSep10()

    val response = post("/auth", form("transaction", maxForm + 1), chunked = false)

    assertEquals(400, response.status)
    assertEquals(transactionMissing, response.body)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-04: inside the 1 MiB filter, the size the probe flooded with
  @Test
  fun `a 1000000 byte auth form with a Content-Length is refused and never parsed`() {
    answerSep10()

    val response = post("/auth", form("transaction", 1_000_000), chunked = false)

    assertEquals(400, response.status)
    assertEquals(transactionMissing, response.body)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-07: the reporter's control body, parsed on develop when chunked
  @Test
  fun `the reporter's 1447699 byte chunked control body is refused and never parsed`() {
    answerSep10()

    val response = post("/auth", form("transaction", 1_447_699), chunked = true)

    assertEquals(400, response.status)
    assertEquals(transactionMissing, response.body)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-20
  @Test
  fun `the reporter's 1447699 byte control body with a Content-Length is still 413`() {
    answerSep10()

    val response = post("/auth", form("transaction", 1_447_699), chunked = false)

    assertEquals(413, response.status)
    assertEquals(tooLargeBody, response.body)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-09
  @Test
  fun `a chunked SEP-45 form of exactly the limit reaches the service`() {
    answerSep45()

    val response = post("/sep45/auth", form("authorization_entries", maxForm), chunked = true)

    assertEquals(200, response.status)
    assertEquals(
      "A".repeat(maxForm - "authorization_entries=".length),
      sep45Request.captured.authorizationEntries
    )
  }

  // SEPFORM-09
  @Test
  fun `a SEP-45 form of exactly the limit with a Content-Length reaches the service`() {
    answerSep45()

    val response = post("/sep45/auth", form("authorization_entries", maxForm), chunked = false)

    assertEquals(200, response.status)
    assertEquals(
      "A".repeat(maxForm - "authorization_entries=".length),
      sep45Request.captured.authorizationEntries
    )
  }

  // SEPFORM-08
  @Test
  fun `a SEP-45 form over the limit is refused and never parsed, chunked or not`() {
    answerSep45()

    listOf(true, false).forEach { chunked ->
      val response = post("/sep45/auth", form("authorization_entries", maxForm + 1), chunked)

      assertEquals(400, response.status, "chunked=$chunked")
      assertEquals(entriesMissing, response.body, "chunked=$chunked")
    }
    verify(exactly = 0) { sep45.validate(any()) }
  }

  private fun manyParameters(count: Int, transactionAt: Int): ByteArray =
    (0 until count)
      .joinToString("&") { if (it == transactionAt) "transaction=TX" else "p$it=1" }
      .toByteArray()

  // SEPFORM-10
  @Test
  fun `a form with exactly the parameter limit and transaction first reaches the service`() {
    answerSep10()

    val response = post("/auth", manyParameters(maxParams, transactionAt = 0), chunked = false)

    assertEquals(200, response.status)
    assertEquals("TX", sep10Request.captured.transaction)
  }

  // SEPFORM-10: the boundary from the other side, transaction is the last parameter allowed
  @Test
  fun `a form with exactly the parameter limit and transaction last reaches the service`() {
    answerSep10()

    val response =
      post("/auth", manyParameters(maxParams, transactionAt = maxParams - 1), chunked = false)

    assertEquals(200, response.status)
    assertEquals("TX", sep10Request.captured.transaction)
  }

  // SEPFORM-11
  @Test
  fun `a form one parameter over the limit with transaction last is refused`() {
    answerSep10()

    val response =
      post("/auth", manyParameters(maxParams + 1, transactionAt = maxParams), chunked = false)

    assertEquals(400, response.status)
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // SEPFORM-11
  @Test
  fun `a form of 150 short parameters under the size limit builds exactly the parameter limit`() {
    val body = manyParameters(150, transactionAt = -1)
    assertTrue(body.size < maxForm, "the body is ${body.size} bytes, it must fit the size limit")

    val response = post("/probe/params", body, chunked = true)

    assertEquals(200, response.status)
    assertEquals(listOf(maxParams), stack.probe.seen)
  }

  // SEPFORM-11: over the size limit Tomcat parses none of the parameters
  @Test
  fun `a form of thousands of parameters over the size limit builds none`() {
    val body = manyParameters(3000, transactionAt = -1)
    assertTrue(body.size > maxForm, "the body is ${body.size} bytes, it must exceed the size limit")

    val response = post("/probe/params", body, chunked = true)

    assertEquals(200, response.status)
    assertEquals(listOf(0), stack.probe.seen)
  }

  // SEPFORM-12
  @Test
  fun `a real SEP-10 challenge with three signatures reaches the service unchanged`() {
    answerSep10()
    val server = KeyPair.random()
    val client = KeyPair.random()
    val clientDomain = KeyPair.random()
    val now = System.currentTimeMillis() / 1000
    val txn =
      Sep10Challenge.newChallenge(
        server,
        Network.TESTNET,
        client.accountId,
        "example.com",
        "auth.example.com",
        TimeBounds(now, now + 900),
        "wallet.example.org",
        clientDomain.accountId,
        MemoId(123),
      )
    txn.sign(client)
    txn.sign(clientDomain)
    val xdr = txn.toEnvelopeXdrBase64()
    val body = "transaction=${URLEncoder.encode(xdr, "UTF-8")}".toByteArray()
    assertTrue(body.size < maxForm, "the fixture is ${body.size} bytes")

    listOf(true, false).forEach { chunked ->
      val response = post("/auth", body, chunked)

      assertEquals(200, response.status, "chunked=$chunked")
      assertEquals(xdr, sep10Request.captured.transaction, "chunked=$chunked")
    }
  }

  // SEPFORM-13
  @Test
  fun `SEP-45 authorization entries of about 3 KiB reach the service unchanged`() {
    answerSep45()
    val entries =
      Base64.getEncoder().encodeToString(ByteArray(2200).also { Random(7).nextBytes(it) })
    val body = "authorization_entries=${URLEncoder.encode(entries, "UTF-8")}".toByteArray()
    assertTrue(body.size < maxForm, "the fixture is ${body.size} bytes")

    listOf(true, false).forEach { chunked ->
      val response = post("/sep45/auth", body, chunked)

      assertEquals(200, response.status, "chunked=$chunked")
      assertEquals(entries, sep45Request.captured.authorizationEntries, "chunked=$chunked")
    }
  }

  // SEPFORM-14
  @Test
  fun `a SEP-12 multipart upload of 61 parts and a 100 KiB file reaches the service`() {
    val request = slot<Sep12PutCustomerRequest>()
    every { sep12.putCustomer(any(), capture(request)) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()
    val boundary = "----form-limits-boundary"
    val file = ByteArray(100 * 1024) { (it % 251).toByte() }
    val out = java.io.ByteArrayOutputStream()
    fun text(name: String, value: String) {
      out.write(
        ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
          .toByteArray()
      )
    }
    text("first_name", "Ada")
    text("last_name", "Lovelace")
    (0 until 58).forEach { text("extra_$it", "v$it") }
    out.write(
      ("--$boundary\r\nContent-Disposition: form-data; name=\"photo_id_front\"; " +
          "filename=\"front.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n")
        .toByteArray()
    )
    out.write(file)
    out.write("\r\n--$boundary--\r\n".toByteArray())

    val response =
      RawHttp.post(
        stack.port,
        "/sep12/customer",
        out.toByteArray(),
        chunked = false,
        contentType = "multipart/form-data; boundary=$boundary",
        method = "PUT",
      )

    assertEquals(202, response.status, response.body)
    assertEquals("Ada", request.captured.firstName)
    assertEquals("Lovelace", request.captured.lastName)
    assertTrue(file.contentEquals(request.captured.photoIdFront))
  }

  // SEPFORM-15
  @Test
  fun `a JSON auth body of 1000000 bytes is not subject to the form limit`() {
    answerSep10()
    val tx = "B".repeat(1_000_000 - """{"transaction":""}""".length)
    val body = """{"transaction":"$tx"}""".toByteArray()
    assertEquals(1_000_000, body.size)

    val response =
      RawHttp.post(stack.port, "/auth", body, chunked = false, contentType = "application/json")

    assertEquals(200, response.status, response.body.take(200))
    assertEquals(tx, sep10Request.captured.transaction)
  }

  // SEPFORM-21
  @Test
  fun `a SEP-6 GET with 15 query parameters binds them as before`() {
    val request = slot<StartDepositRequest>()
    every { sep6.deposit(any(), capture(request)) } returns
      StartDepositResponse.builder().id("tx-1").build()
    val query =
      "asset_code=USDC&account=GABC&memo_type=id&memo=1&email_address=a%40b.co&funding_method=bank" +
        "&type=SEPA&wallet_name=w&wallet_url=https%3A%2F%2Fw.co&lang=en&amount=10&country_code=US" +
        "&claimable_balances_supported=true&extra_1=1&extra_2=2"

    val response = RawHttp.get(stack.port, "/sep6/deposit?$query")

    assertEquals(200, response.status, response.body)
    assertEquals("USDC", request.captured.assetCode)
    assertEquals("10", request.captured.amount)
    assertEquals("US", request.captured.countryCode)
    assertEquals("en", request.captured.lang)
  }
}
