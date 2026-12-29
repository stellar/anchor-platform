package org.stellar.anchor.sep12

import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.sep.sep12.Sep12GetCustomerRequest
import org.stellar.anchor.apiclient.PlatformApiClient
import org.stellar.anchor.auth.AuthHelper
import org.stellar.anchor.auth.Sep10Jwt

/** The SEP-12 `transaction_id` lookup over the real client, against a mock Platform server. */
class Sep12TransactionLookupTest {
  private val account = TestAccounts.USER_ACCOUNT_3
  private val transactionId = "9a0a0f9c-3b1c-4f1e-8d3a-2b6f4f0e7c11"
  private lateinit var server: MockWebServer
  private lateinit var service: Sep12Service

  @BeforeEach
  fun setup() {
    server = MockWebServer()
    server.start()
    service =
      Sep12Service(
        mockk(relaxed = true),
        PlatformApiClient(AuthHelper.forNone(), server.url("/").toString().trimEnd('/')),
        mockk(relaxed = true),
        mockk { every { isClaimed(any()) } returns true },
        mockk(relaxed = true),
      )
  }

  @AfterEach
  fun teardown() {
    server.shutdown()
  }

  private fun lookup(): Sep12GetCustomerRequest {
    val issuedAt = Instant.now().epochSecond
    val token =
      Sep10Jwt.of("http://localhost/auth", account, issuedAt, issuedAt + 60, "", null, null)
    val request = Sep12GetCustomerRequest.builder().transactionId(transactionId).build()
    service.validateGetOrPutRequest(request, token)
    return request
  }

  @Test
  fun `the transaction is read with the get_transaction RPC method`() {
    server.enqueue(
      MockResponse()
        .setBody(
          """[{"jsonrpc":"2.0","id":"1","result":{"id":"$transactionId",
            "creator":{"account":"$account"},
            "customers":{"sender":{"account":"$account","memo":"123"}}}}]"""
        )
    )

    val request = lookup()

    assertEquals(account, request.account)
    assertEquals("123", request.memo)
    val sent = server.takeRequest(5, TimeUnit.SECONDS)!!
    assertEquals("POST /", "${sent.method} ${sent.path}")
    val rpc = JsonParser.parseString(sent.body.readUtf8()).asJsonArray.single().asJsonObject
    assertEquals("get_transaction", rpc["method"].asString)
    assertEquals(transactionId, rpc["params"].asJsonObject["transaction_id"].asString)
  }

  @ParameterizedTest
  @CsvSource(
    delimiter = '|',
    value =
      [
        """200|[{"jsonrpc":"2.0","id":"1","error":{"code":-32603,"message":"not found"}}]""",
        """200|[{"jsonrpc":"2.0","id":"1"}]""",
        "200|[]",
        "200|not json",
        "302|''",
        """403|{"error":"forbidden"}""",
        "500|unavailable",
      ],
  )
  fun `an answer without a transaction is refused`(status: Int, body: String) {
    server.enqueue(MockResponse().setResponseCode(status).setBody(body))

    val ex = assertThrows<SepNotAuthorizedException> { lookup() }

    assertEquals("The transaction specified does not exist", ex.message)
    assertEquals(1, server.requestCount)
  }
}
