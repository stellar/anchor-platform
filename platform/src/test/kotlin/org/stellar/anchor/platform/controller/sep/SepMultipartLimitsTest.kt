package org.stellar.anchor.platform.controller.sep

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import java.net.Socket
import java.util.Calendar
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.sep12.Sep12Service
import org.stellar.anchor.sep24.Sep24Service

/**
 * HackerOne #4298512: the part header line limit and the route scope of multipart parsing, on a
 * real Tomcat through [SepFormStack] (the valve wraps Tomcat's own input buffer, which MockMvc
 * skips). The stack's token filter lets every request through.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SepMultipartLimitsTest {
  private val sep10 = mockk<Sep10Service>(relaxed = true)
  private val sep12 = mockk<Sep12Service>(relaxed = true)
  private val sep24 = mockk<Sep24Service>(relaxed = true)
  private lateinit var stack: SepFormStack
  private lateinit var strict: SepFormStack
  private lateinit var logged: SepFormStack

  private val max = 8
  private val refused = """{"error":"The multipart request could not be read."}"""
  private val type = "multipart/form-data; boundary=B"

  private fun config(lines: Int) =
    SepServerConfig().apply {
      maxRequestBodySize = 1048576
      maxFormBodySize = 16384
      maxParameterCount = 100
      maxPartHeaderLines = lines
    }

  @BeforeAll
  fun start() {
    // See SepFormLimitsTest: a Tomcat started here must see the real Calendar.
    unmockkStatic(Calendar::class)
    stack = SepFormStack(sep10, mockk(), sep12, mockk(), config(max), sep24Service = sep24)
    strict = SepFormStack(sep10, mockk(), sep12, mockk(), config(3), sep24Service = sep24)
    logged =
      SepFormStack(
        sep10,
        mockk(),
        sep12,
        mockk(),
        config(max),
        sep24Service = sep24,
        requestLogger = true,
      )
  }

  @AfterAll
  fun stop() {
    stack.close()
    strict.close()
    logged.close()
  }

  @BeforeEach
  fun reset() {
    clearAllMocks()
  }

  private val putRequest = slot<Sep12PutCustomerRequest>()

  private fun answerPut() {
    every { sep12.putCustomer(any(), capture(putRequest)) } returns
      Sep12PutCustomerResponse.builder().id("c1").build()
  }

  /** `a`, `b`, … `z`, `aa`, …: the shortest distinct header names. */
  private fun name(i: Int): String {
    var h = i
    var s = ""
    do {
      s = ('a' + h % 26) + s
      h = h / 26 - 1
    } while (h >= 0)
    return s
  }

  /** A text part with [lines] header lines in all, `Content-Disposition` first. */
  private fun part(field: String, value: String, lines: Int, boundary: String = "B") = buildString {
    append("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"\r\n")
    repeat(lines - 1) { append("${name(it)}:\r\n") }
    append("\r\n$value\r\n")
  }

  private fun body(vararg parts: String, boundary: String = "B") =
    (parts.joinToString("") + "--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)

  /** 100 parts of [lines] lines; the first is `first_name`, the last `last_name`. */
  private fun hundredParts(lines: Int): ByteArray {
    val parts =
      (0 until 100).map {
        when (it) {
          0 -> part("first_name", "Alice", lines)
          99 -> part("last_name", "Zed", lines)
          else -> part("p$it", "x", lines)
        }
      }
    return body(*parts.toTypedArray())
  }

  private fun put(body: ByteArray, contentType: String = type, target: SepFormStack = stack) =
    RawHttp.post(target.port, "/sep12/customer", body, false, contentType, method = "PUT")

  // MPHDR-01
  @Test
  fun `a part with one header line over the limit is refused before the handler`() {
    answerPut()

    val response = put(body(part("first_name", "Alice", 1), part("last_name", "Zed", max + 1)))

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
    verify(exactly = 0) { sep12.putCustomer(any(), any()) }
  }

  @Test
  fun `the reporter's 100 parts of 55 headers are refused`() {
    val parts =
      (0 until 100).joinToString("") { p ->
        "--B\r\nContent-Disposition: form-data; name=\"p$p\"\r\n" +
          (0 until 55).joinToString("") { "X$it: b\r\n" } +
          "\r\nx\r\n"
      }
    val response = put((parts + "--B--\r\n").toByteArray(Charsets.ISO_8859_1))

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
    verify(exactly = 0) { sep12.putCustomer(any(), any()) }
  }

  // MPHDR-02 (L-025: the exact limit is accepted)
  @Test
  fun `100 parts of exactly the limit reach the handler`() {
    answerPut()

    val response = put(hundredParts(max))

    assertEquals(202, response.status, response.body)
    assertEquals("Alice", putRequest.captured.firstName)
    assertEquals("Zed", putRequest.captured.lastName)
  }

  // MPHDR-02 and MPROUTE-03 on the SEP-24 interactive routes
  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdraw"])
  fun `a SEP-24 interactive multipart request at the limit reaches the handler`(kind: String) {
    val seen = slot<Map<String, String>>()
    if (kind == "deposit") every { sep24.deposit(any(), capture(seen)) } returns null
    else every { sep24.withdraw(any(), capture(seen)) } returns null

    val response =
      RawHttp.post(
        stack.port,
        "/sep24/transactions/$kind/interactive",
        body(part("asset_code", "USDC", max), part("lang", "en", max)),
        false,
        type,
      )

    assertTrue(response.status in 200..299, "${response.status} ${response.body}")
    assertEquals("USDC", seen.captured["asset_code"])
    assertEquals("en", seen.captured["lang"])
  }

  @ParameterizedTest
  @ValueSource(strings = ["deposit", "withdraw"])
  fun `a SEP-24 interactive multipart request over the limit is refused`(kind: String) {
    val response =
      RawHttp.post(
        stack.port,
        "/sep24/transactions/$kind/interactive",
        body(part("asset_code", "USDC", max + 1)),
        false,
        type,
      )

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
    verify(exactly = 0) { sep24.deposit(any(), any()) }
    verify(exactly = 0) { sep24.withdraw(any(), any()) }
  }

  // MPHDR-03
  @ParameterizedTest
  @ValueSource(strings = ["multipart/mixed", "MULTIPART/MIXED", "Multipart/Mixed"])
  fun `a part that nests multipart mixed is refused`(nested: String) {
    val inner =
      (0 until 3).joinToString("") {
        "--C\r\nContent-Disposition: attachment; filename=\"f$it\"\r\n\r\nd\r\n"
      } + "--C--\r\n"
    val text =
      "--B\r\nContent-Disposition: form-data; name=\"photo_id_front\"\r\n" +
        "Content-Type: $nested; boundary=C\r\n\r\n" +
        inner +
        "\r\n--B--\r\n"

    val response = put(text.toByteArray(Charsets.ISO_8859_1))

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
    verify(exactly = 0) { sep12.putCustomer(any(), any()) }
  }

  // MPHDR-06
  @Test
  fun `a quoted boundary is followed as Tomcat follows it`() {
    answerPut()
    val boundary = "q;b,c"
    val quoted = "multipart/form-data; boundary=\"$boundary\""

    val over =
      put(body(part("first_name", "Alice", max + 1, boundary), boundary = boundary), quoted)
    val atLimit = put(body(part("first_name", "Alice", max, boundary), boundary = boundary), quoted)

    assertEquals(400, over.status, over.body)
    assertEquals(refused, over.body)
    assertEquals(202, atLimit.status, atLimit.body)
    assertEquals("Alice", putRequest.captured.firstName)
  }

  // MPHDR-07
  @Test
  fun `header lines sent one byte per write are refused the same`() {
    val bytes = body(part("first_name", "Alice", max + 1))
    Socket("127.0.0.1", stack.port).use { socket ->
      socket.tcpNoDelay = true
      socket.soTimeout = 30_000
      val out = socket.getOutputStream()
      out.write(
        ("PUT /sep12/customer HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" +
            "Content-Type: $type\r\nContent-Length: ${bytes.size}\r\n\r\n")
          .toByteArray()
      )
      out.flush()
      try {
        for (b in bytes) {
          out.write(b.toInt())
          out.flush()
        }
      } catch (e: java.io.IOException) {
        // The server may answer before the last byte.
      }
      val answer = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
      assertTrue(answer.startsWith("HTTP/1.1 400"), answer)
      assertTrue(answer.contains(refused), answer)
    }
    verify(exactly = 0) { sep12.putCustomer(any(), any()) }
  }

  /** Reads one HTTP/1.1 response, chunked or with a Content-Length, from [input]. */
  private fun readResponse(input: java.io.InputStream): Pair<Int, String> {
    fun line(): String {
      val text = StringBuilder()
      while (!text.endsWith("\r\n")) {
        val b = input.read()
        check(b >= 0) { "connection closed after: $text" }
        text.append(b.toChar())
      }
      return text.removeSuffix("\r\n").toString()
    }
    fun bytes(count: Int): ByteArray {
      val out = ByteArray(count)
      var read = 0
      while (read < count) read += input.read(out, read, count - read).also { check(it >= 0) }
      return out
    }
    val status = line().split(" ")[1].toInt()
    val headers = generateSequence { line().ifEmpty { null } }.toList()
    val length =
      headers.firstOrNull { it.startsWith("content-length:", true) }?.substringAfter(":")?.trim()
    val body =
      if (length != null) bytes(length.toInt())
      else {
        var all = ByteArray(0)
        while (true) {
          val size = line().substringBefore(";").trim().toInt(16)
          if (size == 0) break
          all += bytes(size)
          line()
        }
        line()
        all
      }
    return status to body.toString(Charsets.ISO_8859_1)
  }

  @Test
  fun `the rest of a refused body is never read as a request`() {
    answerPut()
    // The part after the refused one carries a whole request in its value.
    val smuggledBody = body(part("first_name", "Mallory", 1))
    val smuggled =
      "PUT /sep12/customer HTTP/1.1\r\nHost: x\r\nContent-Type: $type\r\n" +
        "Content-Length: ${smuggledBody.size}\r\n\r\n" +
        smuggledBody.toString(Charsets.ISO_8859_1)
    val refusedBody = body(part("first_name", "Alice", max + 1), part("last_name", smuggled, 1))

    Socket("127.0.0.1", stack.port).use { socket ->
      socket.soTimeout = 30_000
      val out = socket.getOutputStream()
      val input = java.io.BufferedInputStream(socket.getInputStream())
      out.write(
        ("PUT /sep12/customer HTTP/1.1\r\nHost: localhost\r\n" +
            "Content-Type: $type\r\nContent-Length: ${refusedBody.size}\r\n\r\n")
          .toByteArray() + refusedBody
      )
      out.flush()

      val (status, answer) = readResponse(input)
      assertEquals(400, status, answer)
      assertEquals(refused, answer)
      // Whatever follows on this connection is not a second answer: Tomcat closes it.
      assertEquals(-1, input.read(), "the connection is closed after the refusal")
    }
    verify(exactly = 0) { sep12.putCustomer(any(), any()) }
  }

  // MPHDR-08
  @Test
  fun `a header section after a delimiter ended by a lone LF is counted the same`() {
    val text =
      "--B\nContent-Disposition: form-data; name=\"first_name\"\r\n" +
        (0 until max).joinToString("") { "${name(it)}:\r\n" } +
        "\r\nAlice\r\n--B--\r\n"

    val response = put(text.toByteArray(Charsets.ISO_8859_1))

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
  }

  // MPHDR-08 (L-025: the exact limit after a lone-LF delimiter is accepted)
  @Test
  fun `a header section of exactly the limit after a lone LF delimiter reaches the handler`() {
    answerPut()
    val text =
      "--B\nContent-Disposition: form-data; name=\"first_name\"\r\n" +
        (0 until max - 1).joinToString("") { "${name(it)}:\r\n" } +
        "\r\nAlice\r\n--B--\r\n"

    val response = put(text.toByteArray(Charsets.ISO_8859_1))

    assertEquals(202, response.status, response.body)
    assertEquals("Alice", putRequest.captured.firstName)
  }

  // MPHDR-10
  @Test
  fun `a multipart body with no boundary is refused by Tomcat's own parser`() {
    val response = put(body(part("first_name", "Alice", 1)), "multipart/form-data")

    assertEquals(400, response.status, response.body)
    assertEquals(refused, response.body)
  }

  // MPCFG-03
  @Test
  fun `a configured limit of 3 refuses 4 lines and accepts 3`() {
    answerPut()

    val over = put(body(part("first_name", "Alice", 4)), target = strict)
    val atLimit = put(body(part("first_name", "Bob", 3)), target = strict)

    assertEquals(400, over.status, over.body)
    assertEquals(refused, over.body)
    assertEquals(202, atLimit.status, atLimit.body)
    assertEquals("Bob", putRequest.captured.firstName)
  }

  // MPROUTE-01
  @Test
  fun `POST auth with the reporter's body is answered without parsing the parts`() {
    val parts =
      (0 until 100).joinToString("") { p ->
        "--B\r\nContent-Disposition: form-data; name=\"p$p\"\r\n" +
          (0 until 55).joinToString("") { "X$it: b\r\n" } +
          "\r\nx\r\n"
      }

    val response =
      RawHttp.post(
        stack.port,
        "/auth",
        (parts + "--B--\r\n").toByteArray(),
        false,
        "multipart/form-data;boundary=B"
      )

    assertEquals(415, response.status, response.body)
    assertEquals(
      """{"error":"Content-Type 'multipart/form-data;boundary=B' is not supported."}""",
      response.body
    )
    verify(exactly = 0) { sep10.validateChallenge(any()) }
  }

  // MPROUTE-02
  @Test
  fun `GET auth with a multipart body answers as without a body`() {
    val account = TestAccounts.BAD_CHECKSUM_USER_ACCOUNT_2
    val parts =
      (0 until 100).joinToString("") { p ->
        "--B\r\nContent-Disposition: form-data; name=\"p$p\"\r\n" +
          (0 until 55).joinToString("") { "X$it: b\r\n" } +
          "\r\nx\r\n"
      } + "--B--\r\n"

    val plain = RawHttp.get(stack.port, "/auth?account=$account")
    val withBody =
      RawHttp.post(
        stack.port,
        "/auth?account=$account",
        parts.toByteArray(),
        false,
        type,
        method = "GET"
      )

    assertEquals(plain.status, withBody.status, withBody.body)
    assertEquals(plain.body, withBody.body)
    assertTrue(withBody.body != refused, withBody.body)
  }

  // MPROUTE-03
  @Test
  fun `DELETE customer with a multipart body hands its memo to the handler`() {
    val account = TestAccounts.BAD_CHECKSUM_USER_ACCOUNT_2

    val response =
      RawHttp.post(
        stack.port,
        "/sep12/customer/$account",
        body(part("memo", "123", 2), part("memo_type", "id", 1)),
        false,
        type,
        method = "DELETE",
      )

    assertEquals(200, response.status, response.body)
    verify(exactly = 1) { sep12.deleteCustomer(any(), account, "123", "id") }
  }

  @Test
  fun `a 7 part SEP-12 PUT like the end to end test still passes`() {
    answerPut()
    val fields =
      listOf(
        "first_name" to "John",
        "last_name" to "Doe",
        "address" to "123 Washington Street",
        "email_address" to "john@example.com",
        "mobile_number" to "+14155552671",
        "bank_account_number" to "1234",
        "bank_number" to "5678",
      )
    val parts = fields.map { (k, v) -> part(k, v, 2) }.toTypedArray()

    val response = put(body(*parts))

    assertEquals(202, response.status, response.body)
    assertEquals("John", putRequest.captured.firstName)
    assertEquals("5678", putRequest.captured.bankNumber)
  }

  // RLOG-01, RLOG-02 (#4299136): with the request logger on, bodies still reach the handlers
  @Test
  fun `with the request logger on a JSON and a multipart body still reach the handler`() {
    val challenge = slot<org.stellar.anchor.api.sep.sep10.ValidationRequest>()
    every { sep10.validateChallenge(capture(challenge)) } returns
      org.stellar.anchor.api.sep.sep10.ValidationResponse.of("jwt")
    answerPut()

    val auth =
      RawHttp.post(
        logged.port,
        "/auth",
        """{"transaction":"AAAA"}""".toByteArray(),
        false,
        "application/json",
      )
    val customer = put(body(part("first_name", "Alice", 1)), target = logged)
    val refusedPart = put(body(part("first_name", "Alice", max + 1)), target = logged)

    assertEquals(200, auth.status, auth.body)
    assertEquals("AAAA", challenge.captured.transaction)
    assertEquals(202, customer.status, customer.body)
    assertEquals("Alice", putRequest.captured.firstName)
    assertEquals(400, refusedPart.status, refusedPart.body)
    assertEquals(refused, refusedPart.body)
  }
}
