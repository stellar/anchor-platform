package org.stellar.anchor.platform.callback

import io.mockk.MockKAnnotations
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.CoreMatchers
import org.hamcrest.MatcherAssert
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.skyscreamer.jsonassert.JSONAssert
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.callback.GetCustomerRequest
import org.stellar.anchor.api.callback.GetCustomerResponse
import org.stellar.anchor.api.callback.PutCustomerRequest
import org.stellar.anchor.api.callback.PutCustomerResponse
import org.stellar.anchor.api.exception.AnchorException
import org.stellar.anchor.api.exception.BadRequestException
import org.stellar.anchor.api.exception.ServerErrorException
import org.stellar.anchor.api.sep.sep12.Field
import org.stellar.anchor.api.sep.sep12.Sep12Status
import org.stellar.anchor.api.shared.CustomerField
import org.stellar.anchor.api.shared.ProvidedCustomerField
import org.stellar.anchor.auth.AuthHelper
import org.stellar.anchor.util.GsonUtils

class RestCustomerIntegrationTest {
  companion object {
    private const val TEST_ACCOUNT = TestAccounts.USER_ACCOUNT_3
  }

  private val httpClient: OkHttpClient =
    OkHttpClient.Builder()
      .connectTimeout(10, TimeUnit.MINUTES)
      .readTimeout(10, TimeUnit.MINUTES)
      .writeTimeout(10, TimeUnit.MINUTES)
      .build()
  private val authHelper = AuthHelper.forNone()
  private val gson = GsonUtils.getInstance()
  private lateinit var mockAnchor: MockWebServer
  private lateinit var mockAnchorUrl: String
  private lateinit var customerIntegration: RestCustomerIntegration

  @BeforeEach
  fun setup() {
    // mock Anchor backend
    mockAnchor = MockWebServer()
    mockAnchor.start()
    mockAnchorUrl = mockAnchor.url("").toString()

    MockKAnnotations.init(this, relaxUnitFun = true)
    customerIntegration = RestCustomerIntegration(mockAnchorUrl, httpClient, authHelper, gson)
  }

  @Test
  fun test_getCustomer() {
    val getCustomerRequest =
      GetCustomerRequest.builder()
        .id("customer-id")
        .account("account")
        .memo("memo")
        .memoType("memoType")
        .type("sending_user")
        .lang("en")
        .build()

    mockAnchor.enqueue(
      MockResponse()
        .setResponseCode(200)
        .setBody(
          """{
            "id": "customer-id",
            "status": "NEEDS_INFO",
            "message": "foo bar",
            "fields": {
              "email_address": {
                "description": "email address of the customer",
                "type": "STRING",
                "optional": false
              }
            },
            "provided_fields": {
              "last_name": {
                "description": "The customer's last name",
                "type": "STRING",
                "status": "ACCEPTED"
              }
            }
        }"""
            .trimMargin()
        )
    )

    val wantResponse = GetCustomerResponse()
    wantResponse.id = "customer-id"
    wantResponse.status = Sep12Status.NEEDS_INFO.name
    wantResponse.message = "foo bar"
    val emailField = CustomerField()
    emailField.description = "email address of the customer"
    emailField.type = Field.Type.STRING.name
    emailField.optional = false
    wantResponse.fields = mapOf("email_address" to emailField)
    val lastNameProvidedField = ProvidedCustomerField()
    lastNameProvidedField.description = "The customer's last name"
    lastNameProvidedField.type = Field.Type.STRING.name
    lastNameProvidedField.status = Sep12Status.ACCEPTED.name
    wantResponse.providedFields = mapOf("last_name" to lastNameProvidedField)

    val gotResponse = customerIntegration.getCustomer(getCustomerRequest)

    assertEquals(wantResponse, gotResponse)

    val request = mockAnchor.takeRequest()
    assertEquals("GET", request.method)
    assertEquals("application/json", request.headers["Content-Type"])
    assertNull(request.headers["Authorization"])
    val wantEndpoint =
      """/customer
        ?id=customer-id
        &account=account
        &memo=memo
        &memo_type=memoType
        &type=sending_user
        &lang=en
        """
        .replace("\n        ", "")
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
    assertEquals("", request.body.readUtf8())
  }

  // CLK-10
  @Test
  fun test_getCustomer_refuses_a_1MB_memo_without_a_request() {
    val request =
      GetCustomerRequest.builder()
        .account(TEST_ACCOUNT)
        .memo("\u0001".repeat(1_000_000))
        .memoType("id")
        .build()
    repeat(2) {
      mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))
    }
    val refused = {
      val ex = assertThrows<BadRequestException> { customerIntegration.getCustomer(request) }
      assertEquals("invalid customer lookup parameter", ex.message)
    }
    refused() // warm up class loading
    val allocated = allocatedBytes { refused() }

    assertTrue(allocated < 1_048_576, "allocated $allocated bytes")
    assertEquals(0, mockAnchor.requestCount)
  }

  // CLK-11
  @Test
  fun test_getCustomer_ceiling_is_1024_characters() {
    val value = "a".repeat(1024)
    val atLimit =
      GetCustomerRequest.builder()
        .id(value)
        .account(value)
        .memo(value)
        .transactionId(value)
        .memoType(value)
        .type(value)
        .lang(value)
        .build()
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))
    val call = { assertThrows<AnchorException> { customerIntegration.getCustomer(atLimit) } }
    call() // warm up class loading
    val allocated = allocatedBytes { call() }

    assertTrue(allocated < 1_048_576, "allocated $allocated bytes")
    assertEquals(2, mockAnchor.requestCount)
  }

  // CLK-11: every field has the ceiling
  @ParameterizedTest
  @ValueSource(strings = ["id", "account", "memo", "transactionId", "memoType", "type", "lang"])
  fun test_getCustomer_refuses_1025_characters_in_any_field(field: String) {
    val builder = GetCustomerRequest.builder()
    builder.javaClass.getMethod(field, String::class.java).invoke(builder, "a".repeat(1025))
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))

    val ex = assertThrows<BadRequestException> { customerIntegration.getCustomer(builder.build()) }

    assertEquals("invalid customer lookup parameter", ex.message)
    assertEquals(0, mockAnchor.requestCount)
  }

  // CLK-13
  @Test
  fun test_getCustomer_sends_special_characters_in_declared_order() {
    val values = listOf("id & 1", "acc=2", "m\u0001 3", "tx?4", "mt+5", "t/é6", "l#7")
    val request =
      GetCustomerRequest.builder()
        .id(values[0])
        .account(values[1])
        .memo(values[2])
        .transactionId(values[3])
        .memoType(values[4])
        .type(values[5])
        .lang(values[6])
        .build()
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))

    assertThrows<AnchorException> { customerIntegration.getCustomer(request) }

    val url = mockAnchor.takeRequest().requestUrl!!
    assertEquals(
      listOf("id", "account", "memo", "transaction_id", "memo_type", "type", "lang"),
      (0 until url.querySize).map { url.queryParameterName(it) },
    )
    assertEquals(values, (0 until url.querySize).map { url.queryParameterValue(it) })
  }

  // CLK-14
  @Test
  fun test_getCustomer_leaves_out_null_fields() {
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))

    assertThrows<AnchorException> {
      customerIntegration.getCustomer(GetCustomerRequest.builder().memo("12345").lang("en").build())
    }

    val url = mockAnchor.takeRequest().requestUrl!!
    assertEquals(listOf("memo", "lang"), (0 until url.querySize).map { url.queryParameterName(it) })
  }

  // CLK-15
  @Test
  fun test_getCustomer_sends_every_field_of_GetCustomerRequest() {
    val builder = GetCustomerRequest.builder()
    val names = mutableListOf<String>()
    GetCustomerRequest::class
      .java
      .declaredFields
      .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
      .forEach {
        val name =
          it.getAnnotation(com.google.gson.annotations.SerializedName::class.java)?.value ?: it.name
        names.add(name)
        builder.javaClass.getMethod(it.name, String::class.java).invoke(builder, "v-$name")
      }
    mockAnchor.enqueue(MockResponse().setResponseCode(404).setBody("""{"error": "not found"}"""))

    assertThrows<AnchorException> { customerIntegration.getCustomer(builder.build()) }

    val url = mockAnchor.takeRequest().requestUrl!!
    assertEquals(
      names.toSet(),
      (0 until url.querySize).map { url.queryParameterName(it) }.toSet(),
    )
    names.forEach { assertEquals("v-$it", url.queryParameter(it)) }
  }

  private fun allocatedBytes(block: () -> Unit): Long {
    val mx =
      java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    org.junit.jupiter.api.Assumptions.assumeTrue(mx != null && mx.isThreadAllocatedMemorySupported)
    mx!!.isThreadAllocatedMemoryEnabled = true
    val id = Thread.currentThread().id
    val before = mx.getThreadAllocatedBytes(id)
    block()
    return mx.getThreadAllocatedBytes(id) - before
  }

  @Test
  fun test_getCustomer_failure() {
    val getCustomerRequest = GetCustomerRequest.builder().id("customer-id").build()

    mockAnchor.enqueue(MockResponse().setResponseCode(200).setBody("{}".trimMargin()))

    var ex: AnchorException = assertThrows { customerIntegration.getCustomer(getCustomerRequest) }
    assertInstanceOf(ServerErrorException::class.java, ex)
    assertEquals("internal server error: result from Anchor backend is invalid", ex.message)

    val request = mockAnchor.takeRequest()
    assertEquals("GET", request.method)
    assertEquals("application/json", request.headers["Content-Type"])
    assertNull(request.headers["Authorization"])
    val wantEndpoint = "/customer?id=customer-id"
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
    assertEquals("", request.body.readUtf8())

    // invalid response status code
    mockAnchor.enqueue(
      MockResponse()
        .setResponseCode(400)
        .setBody("""{"error": "foo bar went wrong"}""".trimMargin())
    )
    ex = assertThrows { customerIntegration.getCustomer(getCustomerRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("foo bar went wrong", ex.message)
  }

  @Test
  fun test_putCustomer() {
    val putCustomerRequest =
      PutCustomerRequest.builder()
        .id("customer-id")
        .account(TEST_ACCOUNT)
        .memo("memo")
        .firstName("John")
        .lastName("Doe")
        .build()

    mockAnchor.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "customer-id"}"""))

    val wantResponse = PutCustomerResponse()
    wantResponse.id = "customer-id"

    val gotResponse = customerIntegration.putCustomer(putCustomerRequest)
    assertEquals(wantResponse, gotResponse)

    val request = mockAnchor.takeRequest()
    assertEquals("PUT", request.method)
    assertEquals("application/json; charset=utf-8", request.headers["Content-Type"])
    assertNull(request.headers["Authorization"])
    val wantEndpoint = "/customer"
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
    val wantBody =
      """{
      "id": "customer-id",
      "account": "$TEST_ACCOUNT",
      "memo": "memo",
      "first_name": "John",
      "last_name": "Doe"
    }"""
        .trimMargin()
    JSONAssert.assertEquals(wantBody, request.body.readUtf8(), true)
  }

  @Test
  fun test_putCustomerBinaryFields() {
    val putCustomerRequest =
      PutCustomerRequest.builder()
        .id("customer-id")
        .account(TEST_ACCOUNT)
        .memo("memo")
        .firstName("John")
        .lastName("Doe")
        .photoIdFront("value_photo_id_front".toByteArray())
        .build()

    mockAnchor.enqueue(MockResponse().setResponseCode(200).setBody("""{"id": "customer-id"}"""))

    val wantResponse = PutCustomerResponse()
    wantResponse.id = "customer-id"

    val gotResponse = customerIntegration.putCustomer(putCustomerRequest)
    assertEquals(wantResponse, gotResponse)

    val request = mockAnchor.takeRequest()
    assertEquals("PUT", request.method)
    assertEquals("multipart/form-data", request.headers["Content-Type"]?.split(';')?.get(0))
    assertNull(request.headers["Authorization"])
    val wantEndpoint = "/customer"
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
  }

  @Test
  fun test_putCustomer_failure() {
    val putCustomerRequest =
      PutCustomerRequest.builder().id("customer-id").account(TEST_ACCOUNT).build()

    // invalid response status code
    mockAnchor.enqueue(
      MockResponse()
        .setResponseCode(400)
        .setBody("""{"error": "foo bar went wrong"}""".trimMargin())
    )
    val ex: AnchorException = assertThrows { customerIntegration.putCustomer(putCustomerRequest) }
    assertInstanceOf(BadRequestException::class.java, ex)
    assertEquals("foo bar went wrong", ex.message)

    val request = mockAnchor.takeRequest()
    assertEquals("PUT", request.method)
    assertEquals("application/json; charset=utf-8", request.headers["Content-Type"])
    assertNull(request.headers["Authorization"])
    val wantEndpoint = "/customer"
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
    val wantBody =
      """{
      "id": "customer-id",
      "account": "$TEST_ACCOUNT"
    }"""
        .trimMargin()
    JSONAssert.assertEquals(wantBody, request.body.readUtf8(), true)
  }

  @Test
  fun test_deleteCustomer() {
    mockAnchor.enqueue(MockResponse().setResponseCode(204))

    assertDoesNotThrow { customerIntegration.deleteCustomer("customer-id") }

    val request = mockAnchor.takeRequest()
    assertEquals("DELETE", request.method)
    assertEquals("application/json", request.headers["Content-Type"])
    assertNull(request.headers["Authorization"])
    val wantEndpoint = "/customer/customer-id"
    MatcherAssert.assertThat(request.path, CoreMatchers.endsWith(wantEndpoint))
    assertEquals("", request.body.readUtf8())
  }
}
