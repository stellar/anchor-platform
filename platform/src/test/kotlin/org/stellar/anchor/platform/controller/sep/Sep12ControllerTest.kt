package org.stellar.anchor.platform.controller.sep

import io.mockk.*
import io.mockk.impl.annotations.MockK
import jakarta.servlet.http.HttpServletRequest
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.Logger
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.multipart.MultipartHttpServletRequest
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.sep.sep12.Sep12CustomerRequestBase
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.sep12.Sep12Service
import org.stellar.anchor.util.Log

@ExtendWith(LockAndMockTest::class)
class Sep12ControllerTest {
  @MockK(relaxed = true) private lateinit var sep12Service: Sep12Service
  @MockK(relaxed = true) private lateinit var logger: Logger

  private lateinit var controller: Sep12Controller

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    controller = Sep12Controller(sep12Service)
  }

  private fun requestWithToken(): HttpServletRequest {
    val request = mockk<HttpServletRequest>(relaxed = true)
    every { request.getAttribute(any()) } returns null
    every { request.getAttribute(JWT_TOKEN) } returns mockk<WebAuthJwt>(relaxed = true)
    return request
  }

  // ANCHOR-1395 (HackerOne #4107899 follow-up): PUT /customer logs the whole request at DEBUG;
  // bank/KYC fields must never appear, even though this is the JSON path and was always capable
  // of honoring @PII -- nothing on the DTO was annotated until now.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test putCustomer does not log bank or KYC fields`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isDebugEnabled } returns true
    every { logger.debug(capture(loggedLines)) } answers {}

    every { sep12Service.putCustomer(any(), any()) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()

    val putCustomerRequest =
      Sep12PutCustomerRequest.builder()
        .account("GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO")
        .type("sep31-sender")
        .firstName("Jamie")
        .bankAccountNumber("123456789")
        .bankName("Bank of Stellar")
        .idNumber("P1234567")
        .emailAddress("jamie@example.com")
        .build()

    controller.putCustomer(requestWithToken(), putCustomerRequest)

    assertTrue(loggedLines.isNotEmpty())
    val allLogged = loggedLines.joinToString("\n")
    assertFalse(allLogged.contains("Jamie"))
    assertFalse(allLogged.contains("123456789"))
    assertFalse(allLogged.contains("Bank of Stellar"))
    assertFalse(allLogged.contains("P1234567"))
    assertFalse(allLogged.contains("jamie@example.com"))
    assertTrue(allLogged.contains("sep31-sender"))
  }

  // Same finding, the multipart variant: the raw parameter map used to be logged directly, which
  // @PII cannot reach at all (a Map has no declared fields) -- now it logs the typed, annotated
  // DTO built from that same map instead.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test putCustomerMultipart does not log bank or KYC fields`() {
    every { Log.getLogger() } returns logger
    val loggedLines = mutableListOf<String>()
    every { logger.isDebugEnabled } returns true
    every { logger.debug(capture(loggedLines)) } answers {}

    every { sep12Service.putCustomer(any(), any()) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()

    val request = mockk<MultipartHttpServletRequest>(relaxed = true)
    every { request.getAttribute(any()) } returns null
    every { request.getAttribute(JWT_TOKEN) } returns mockk<WebAuthJwt>(relaxed = true)
    every { request.parameterMap } returns
      mapOf(
        "account" to arrayOf("GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO"),
        "type" to arrayOf("sep31-sender"),
        "first_name" to arrayOf("Jamie"),
        "bank_account_number" to arrayOf("987654321"),
      )
    every { request.multiFileMap } returns org.springframework.util.LinkedMultiValueMap()

    controller.putCustomerMultipart(request)

    assertTrue(loggedLines.isNotEmpty())
    val allLogged = loggedLines.joinToString("\n")
    assertFalse(allLogged.contains("Jamie"))
    assertFalse(allLogged.contains("987654321"))
    assertTrue(allLogged.contains("sep31-sender"))
  }

  // ANCHOR-1626 (HackerOne #4265617): the multipart text parameters are copied into the request
  // DTO. These tests pin what that copy delivers to the service; they were written and run on the
  // unchanged controller first.

  private fun serializedName(field: java.lang.reflect.Field): String =
    field.getAnnotation(com.google.gson.annotations.SerializedName::class.java)?.value ?: field.name

  private fun requestFields(): List<java.lang.reflect.Field> =
    (Sep12PutCustomerRequest::class.java.declaredFields.toList() +
        Sep12CustomerRequestBase::class.java.declaredFields.toList())
      .filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
      .onEach { it.isAccessible = true }

  private fun multipartRequest(
    parameters: Map<String, Array<String>>,
    files: MultiValueMap<String, MultipartFile> = LinkedMultiValueMap(),
    token: WebAuthJwt = mockk(relaxed = true),
  ): MultipartHttpServletRequest {
    val request = mockk<MultipartHttpServletRequest>(relaxed = true)
    every { request.getAttribute(any()) } returns null
    every { request.getAttribute(JWT_TOKEN) } returns token
    every { request.parameterMap } returns parameters
    every { request.multiFileMap } returns files
    return request
  }

  private fun putMultipart(request: MultipartHttpServletRequest): Sep12PutCustomerRequest {
    val captured = slot<Sep12PutCustomerRequest>()
    every { sep12Service.putCustomer(any(), capture(captured)) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()
    controller.putCustomerMultipart(request)
    return captured.captured
  }

  private fun file(bytes: ByteArray): MultipartFile {
    val file = mockk<MultipartFile>(relaxed = true)
    every { file.bytes } returns bytes
    return file
  }

  // SEP12MP-02
  @Test
  fun `test putCustomerMultipart passes a first_name of control characters unchanged`() {
    val firstName = "\u0001".repeat(1_040_000)
    val result =
      putMultipart(
        multipartRequest(
          mapOf("type" to arrayOf("sep31-sender"), "first_name" to arrayOf(firstName))
        )
      )

    assertEquals(firstName, result.firstName)
    assertEquals("sep31-sender", result.type)
  }

  // SEP12MP-03: every String field, own and inherited, arrives under its serialized name
  @Test
  fun `test putCustomerMultipart maps every text field to the field of the same serialized name`() {
    val textFields = requestFields().filter { it.type == String::class.java }
    // Every field is either text or one of the byte[] photo fields; a new type would go unchecked.
    assertTrue(
      requestFields().all { it.type == String::class.java || it.type == ByteArray::class.java }
    )
    assertTrue(textFields.isNotEmpty())
    val values =
      textFields.associate { serializedName(it) to "v-${serializedName(it)}-\"<&\u00e9\u0001" }

    val result = putMultipart(multipartRequest(values.mapValues { arrayOf(it.value) }))

    for (field in textFields) {
      assertEquals(values[serializedName(field)], field.get(result), serializedName(field))
    }
  }

  // SEP12MP-04
  @Test
  fun `test putCustomerMultipart ignores a parameter that is not a request field`() {
    val result =
      putMultipart(
        multipartRequest(
          mapOf(
            "type" to arrayOf("sep31-sender"),
            "not_a_sep12_field" to arrayOf("x"),
            "first_name" to arrayOf("Jamie"),
          )
        )
      )

    assertEquals("sep31-sender", result.type)
    assertEquals("Jamie", result.firstName)
    assertNull(result.lastName)
  }

  // SEP12MP-05
  @Test
  fun `test putCustomerMultipart uses the first value of a repeated parameter`() {
    val result =
      putMultipart(multipartRequest(mapOf("first_name" to arrayOf("first", "second", "third"))))

    assertEquals("first", result.firstName)
  }

  // SEP12MP-06
  @Test
  fun `test putCustomerMultipart fills a byte array field from its file part`() {
    val bytes = byteArrayOf(0, 1, 2, 127, -128, -1)
    val files = LinkedMultiValueMap<String, MultipartFile>()
    files.add("photo_id_front", file(bytes))

    val result = putMultipart(multipartRequest(mapOf("type" to arrayOf("sep31-sender")), files))

    assertArrayEquals(bytes, result.photoIdFront)
    assertNull(result.photoIdBack)
    assertEquals("sep31-sender", result.type)
  }

  // SEP12MP-07
  @Test
  fun `test putCustomerMultipart decodes a text part on a byte array field from Base64`() {
    val bytes = byteArrayOf(5, 4, 3, 2, 1)
    val result =
      putMultipart(
        multipartRequest(
          mapOf("photo_id_back" to arrayOf(Base64.getEncoder().encodeToString(bytes)))
        )
      )

    assertArrayEquals(bytes, result.photoIdBack)
  }

  // SEP12MP-08
  @Test
  fun `test putCustomerMultipart hands the SEP-10 token to the service with the request`() {
    val token = mockk<WebAuthJwt>(relaxed = true)
    val request = multipartRequest(mapOf("type" to arrayOf("sep31-sender")), token = token)
    val captured = slot<Sep12PutCustomerRequest>()
    val tokenSlot = slot<WebAuthJwt>()
    every { sep12Service.putCustomer(capture(tokenSlot), capture(captured)) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()

    val response = controller.putCustomerMultipart(request)

    assertSame(token, tokenSlot.captured)
    assertEquals("sep31-sender", captured.captured.type)
    assertEquals("customer-1", response.id)
  }

  // SEP12MP-01 (HackerOne #4265617): a 1 MiB control-character value used to cost 27.2 MiB because
  // the parameters were written out as one JSON string and parsed back (each char below 0x20 is
  // written as six). Allocation on the calling thread is the only observable: the value arrives
  // equal either way.
  @Test
  fun `test putCustomerMultipart does not amplify a 1 MiB first_name of control characters`() {
    val threadMXBean =
      java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    assumeTrue(threadMXBean != null && threadMXBean.isThreadAllocatedMemorySupported)
    every { sep12Service.putCustomer(any(), any()) } returns
      Sep12PutCustomerResponse.builder().id("customer-1").build()
    val request =
      multipartRequest(
        mapOf(
          "type" to arrayOf("sep31-sender"),
          "first_name" to arrayOf("\u0001".repeat(1_040_000)),
        )
      )
    // Warm up so class loading is not counted.
    repeat(3) { controller.putCustomerMultipart(request) }

    val threadId = Thread.currentThread().id
    val before = threadMXBean!!.getThreadAllocatedBytes(threadId)
    controller.putCustomerMultipart(request)
    val allocated = threadMXBean.getThreadAllocatedBytes(threadId) - before

    assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes for a 1 MiB first_name")
  }

  // Edge case of the spec: no text parts, no file parts -> nothing is defaulted or injected.
  @Test
  fun `test putCustomerMultipart without any part passes a request with every field null`() {
    val result = putMultipart(multipartRequest(emptyMap()))

    for (field in requestFields()) {
      assertNull(field.get(result), serializedName(field))
    }
  }
}
