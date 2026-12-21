package org.stellar.anchor.platform.data

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import java.util.TreeMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.springframework.web.util.UriComponentsBuilder
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.auth.JwtService
import org.stellar.anchor.auth.MoreInfoUrlJwt.Sep24MoreInfoUrlJwt
import org.stellar.anchor.auth.MoreInfoUrlJwt.Sep6MoreInfoUrlJwt
import org.stellar.anchor.client.DefaultClientService
import org.stellar.anchor.config.SecretConfig
import org.stellar.anchor.platform.config.MoreInfoUrlConfig
import org.stellar.anchor.platform.service.Sep24MoreInfoUrlConstructor
import org.stellar.anchor.platform.service.Sep6MoreInfoUrlConstructor
import org.stellar.anchor.platform.utils.CapturingLogger
import org.stellar.anchor.platform.utils.setupMock
import org.stellar.anchor.sep24.Sep24Helper
import org.stellar.anchor.sep6.Sep6TransactionUtils
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

/**
 * ANCHOR-1669 (HackerOne #4294093, #4294201), SEPLIST-12. The answers the SEP-24 and SEP-6
 * transaction routes build from a stored row are pinned to JSON captured on 794d6733f, before the
 * list path was changed. Each golden file holds the answer (the `token` query parameter of
 * `more_info_url` replaced by `<token>`) and the claims of that token without `exp`, which depends
 * on the clock.
 */
@ExtendWith(LockAndMockTest::class)
@Execution(ExecutionMode.SAME_THREAD)
class SepTransactionAnswerGoldenTest {
  companion object {
    private val gson = GsonUtils.getInstance()
    private val prettyGson = GsonUtils.builder().setPrettyPrinting().create()
    private const val LANG = "en"
    private const val USDC = "GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
    private const val ACCOUNT = "GBLGJA4TUN5XOGTV6WO2BWYUI2OZR5GYQ5PDPCRMQ5XEPJOYWB2X4CJO"
  }

  @MockK(relaxed = true) private lateinit var secretConfig: SecretConfig

  private lateinit var jwtService: JwtService
  private lateinit var clientService: DefaultClientService
  private val assetService = DefaultAssetService.fromJsonResource("test_assets.json")

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    secretConfig.setupMock()
    clientService = DefaultClientService.fromYamlResourceFile("test_clients.yaml")
    jwtService = JwtService(secretConfig)
  }

  private fun config(txnFields: List<String>?) =
    MoreInfoUrlConfig("http://localhost:8080/more_info_url", 600, txnFields)

  private val fields = listOf("kind", "status", "amount_in")

  // ---- rows -------------------------------------------------------------------------------

  private fun sep24Row(
    kind: String,
    change: MutableMap<String, Any?>.() -> Unit = {}
  ): JdbcSep24Transaction = sep24Row(kind, JdbcSep24Transaction::class.java, change)

  private fun <T : JdbcSep24Transaction> sep24Row(
    kind: String,
    type: Class<T>,
    change: MutableMap<String, Any?>.() -> Unit = {}
  ): T {
    val row = linkedMapOf<String, Any?>()
    row["id"] = "123"
    row["version"] = 3
    row["status"] = "pending_anchor"
    row["updated_at"] = "2026-01-02T03:04:05Z"
    row["amount_expected"] = "100"
    row["amount_in"] = "100"
    row["amount_in_asset"] = "stellar:USDC:$USDC"
    row["amount_out"] = "95"
    row["amount_out_asset"] = "iso4217:USD"
    row["amount_fee"] = "5"
    row["amount_fee_asset"] = "iso4217:USD"
    row["fee_details_list"] =
      listOf(mapOf("name" to "Service fee", "description" to "the fee", "amount" to "5"))
    row["started_at"] = "2026-01-01T01:02:03Z"
    row["completed_at"] = "2026-01-03T04:05:06Z"
    row["transfer_received_at"] = "2026-01-02T01:00:00Z"
    row["user_action_required_by"] = "2026-01-09T00:00:00Z"
    row["stellar_transaction_id"] = "stellar_tx_1"
    row["external_transaction_id"] = "external_tx_1"
    row["stellarTransactions"] =
      listOf(
        mapOf(
          "id" to "stellar_tx_1",
          "memo" to "m",
          "memo_type" to "text",
          "created_at" to "2026-01-02T00:00:00Z",
          "envelope" to "AAAA",
          "payments" to listOf<Any>(),
        )
      )
    row["request_client_ip_address"] = "10.0.0.1"
    row["kind"] = kind
    row["status_eta"] = null
    row["transaction_id"] = "txn_123"
    row["message"] = "a message"
    row["refunded"] = null
    row["refunds"] = null
    row["withdraw_anchor_account"] = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    row["memo"] = "memo-1"
    row["memo_type"] = "text"
    row["from_account"] = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    row["to_account"] = "IBAN123"
    row["request_asset_code"] = "USDC"
    row["request_asset_issuer"] = USDC
    row["web_auth_account"] = ACCOUNT
    row["web_auth_account_memo"] = "1234"
    row["client_domain"] = "lobstr.co"
    row["client_name"] = "lobstr"
    row["claimable_balance_supported"] = true
    row["refund_memo"] = "refund-memo"
    row["refund_memo_type"] = "text"
    row["quote_id"] = "quote_1"
    row.change()
    return gson.fromJson(gson.toJson(row), type)
  }

  private fun sep24Payment(id: String, amount: String, fee: String) =
    mapOf("id" to id, "idType" to "stellar", "amount" to amount, "fee" to fee)

  private fun sep6Row(
    kind: String,
    change: MutableMap<String, Any?>.() -> Unit = {}
  ): JdbcSep6Transaction {
    val row = linkedMapOf<String, Any?>()
    row["id"] = "456"
    row["version"] = 2
    row["status"] = "pending_external"
    row["updated_at"] = "2026-01-02T03:04:05Z"
    row["amount_expected"] = "100"
    row["amount_in"] = "100"
    row["amount_in_asset"] = "stellar:USDC:$USDC"
    row["amount_out"] = "95"
    row["amount_out_asset"] = "iso4217:USD"
    row["amount_fee"] = "5"
    row["amount_fee_asset"] = "iso4217:USD"
    row["fee_details_list"] =
      listOf(mapOf("name" to "Service fee", "description" to "the fee", "amount" to "5"))
    row["started_at"] = "2026-01-01T01:02:03Z"
    row["completed_at"] = "2026-01-03T04:05:06Z"
    row["transfer_received_at"] = "2026-01-02T01:00:00Z"
    row["user_action_required_by"] = "2026-01-09T00:00:00Z"
    row["stellar_transaction_id"] = "stellar_tx_6"
    row["external_transaction_id"] = "external_tx_6"
    row["request_client_ip_address"] = "10.0.0.1"
    row["status_eta"] = 30
    row["kind"] = kind
    row["transaction_id"] = "txn_456"
    row["type"] = "SEPA"
    row["request_asset_code"] = "USDC"
    row["request_asset_issuer"] = USDC
    row["web_auth_account"] = ACCOUNT
    row["web_auth_account_memo"] = "1234"
    row["withdraw_anchor_account"] = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    row["from_account"] = "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    row["to_account"] = "IBAN123"
    row["memo"] = "memo-6"
    row["memo_type"] = "text"
    row["client_domain"] = "lobstr.co"
    row["client_name"] = "lobstr"
    row["quote_id"] = "quote_6"
    row["message"] = "a message"
    row["refunds"] = null
    row["refund_memo"] = "refund-memo"
    row["refund_memo_type"] = "text"
    row["required_info_message"] = "needs more"
    row["required_info_updates"] = listOf("first_name", "bank_account_number")
    row["instructions"] =
      mapOf("organization.bank_number" to mapOf("value" to "121122676", "description" to "ABA"))
    row["fields"] = mapOf("a" to "b")
    row.change()
    return gson.fromJson(gson.toJson(row), JdbcSep6Transaction::class.java)
  }

  // ---- conversion + golden comparison -----------------------------------------------------

  private fun sep24Answer(txn: JdbcSep24Transaction, txnFields: List<String>?): JsonElement {
    val constructor =
      Sep24MoreInfoUrlConstructor(assetService, clientService, config(txnFields), jwtService)
    val response = Sep24Helper.fromTxn(assetService, constructor, txn, LANG)
    return withToken(
      gson.toJsonTree(response),
      "more_info_url",
      jwtService.decode(tokenOf(response.moreInfoUrl), Sep24MoreInfoUrlJwt::class.java).claims,
    )
  }

  private fun sep6Answer(txn: JdbcSep6Transaction, txnFields: List<String>?): JsonElement {
    val constructor =
      Sep6MoreInfoUrlConstructor(assetService, clientService, config(txnFields), jwtService)
    val response = Sep6TransactionUtils.fromTxn(txn, constructor, LANG)
    return withToken(
      gson.toJsonTree(response),
      "more_info_url",
      jwtService.decode(tokenOf(response.moreInfoUrl), Sep6MoreInfoUrlJwt::class.java).claims,
    )
  }

  private fun tokenOf(url: String): String =
    UriComponentsBuilder.fromUriString(url).build().queryParams["token"]!![0]

  /** The answer with the token replaced, next to the token's claims minus the clock-bound `exp`. */
  private fun withToken(
    answer: JsonElement,
    urlField: String,
    claims: Map<String, Any?>
  ): JsonElement {
    val obj = answer.asJsonObject
    obj.addProperty(urlField, obj[urlField].asString.replace(Regex("token=[^&]*"), "token=<token>"))
    val sortedClaims = TreeMap(claims)
    sortedClaims.remove("exp")
    val wrapper = com.google.gson.JsonObject()
    wrapper.add("answer", obj)
    wrapper.add("more_info_token_claims", gson.toJsonTree(sortedClaims))
    return wrapper
  }

  private fun assertGolden(name: String, actual: JsonElement) {
    val path = "/golden/anchor-1669/$name.json"
    val expected =
      SepTransactionAnswerGoldenTest::class.java.getResource(path)?.readText()
        ?: error("missing golden file $path")
    assertEquals(
      JsonParser.parseString(expected),
      JsonParser.parseString(prettyGson.toJson(actual)),
      "answer differs from $path",
    )
  }

  // ---- SEP-24 -----------------------------------------------------------------------------

  @Test
  fun `sep24 deposit without refunds`() {
    assertGolden("sep24_deposit_no_refunds", sep24Answer(sep24Row("deposit"), fields))
  }

  @Test
  fun `sep24 deposit with two refund payments that add up to the amount in`() {
    val row =
      sep24Row("deposit") {
        put("status_eta", "30")
        put(
          "refunds",
          mapOf(
            "amount_refunded" to "100",
            "amount_fee" to "2",
            "payments" to listOf(sep24Payment("r1", "60", "1"), sep24Payment("r2", "40", "1")),
          ),
        )
      }
    assertGolden("sep24_deposit_refunds_full", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 deposit with a partial refund and refunded stored true`() {
    val row =
      sep24Row("deposit") {
        put("refunded", true)
        put(
          "refunds",
          mapOf(
            "amount_refunded" to "30",
            "amount_fee" to "1",
            "payments" to listOf(sep24Payment("r1", "30", "1")),
          ),
        )
      }
    assertGolden("sep24_deposit_refunds_partial", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 deposit with refunds that hold an empty payments list`() {
    val row =
      sep24Row("deposit") {
        put(
          "refunds",
          mapOf("amount_refunded" to "0", "amount_fee" to "0", "payments" to listOf<Any>()),
        )
      }
    assertGolden("sep24_deposit_refunds_empty_payments", sep24Answer(row, fields))
  }

  // The amounts differ, so an answer that swaps or drops them differs from the golden
  @Test
  fun `sep24 deposit with refunds that hold an empty payments list and distinct amounts`() {
    val row =
      sep24Row("deposit") {
        put(
          "refunds",
          mapOf("amount_refunded" to "3", "amount_fee" to "1", "payments" to listOf<Any>()),
        )
      }
    assertGolden("sep24_deposit_refunds_empty_payments_distinct_amounts", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 deposit with refunded stored true and no refunds`() {
    val row = sep24Row("deposit") { put("refunded", true) }
    assertGolden("sep24_deposit_refunded_true_no_refunds", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 withdrawal without refunds and a numeric status_eta`() {
    val row = sep24Row("withdrawal") { put("status_eta", "45") }
    assertGolden("sep24_withdrawal_no_refunds", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 withdrawal with two refund payments`() {
    val row =
      sep24Row("withdrawal") {
        put(
          "refunds",
          mapOf(
            "amount_refunded" to "100",
            "amount_fee" to "2",
            "payments" to listOf(sep24Payment("r1", "60", "1"), sep24Payment("r2", "40", "1")),
          ),
        )
      }
    assertGolden("sep24_withdrawal_refunds_full", sep24Answer(row, fields))
  }

  @Test
  fun `sep24 answer carries only the lang when more_info_url has no txn_fields`() {
    assertGolden("sep24_deposit_no_txn_fields", sep24Answer(sep24Row("deposit"), emptyList()))
  }

  @Test
  fun `sep24 non numeric status_eta fails the conversion`() {
    val row = sep24Row("deposit") { put("status_eta", "soon") }
    val ex = org.junit.jupiter.api.assertThrows<Exception> { sep24Answer(row, fields) }
    assertEquals(com.google.gson.JsonSyntaxException::class.java, ex::class.java)
  }

  // SEPLIST-05: the answer is built without serialising the transaction to JSON
  @Test
  fun `sep24 answer is built without serialising the transaction`() {
    val row =
      sep24Row("deposit", UnserializableSep24Transaction::class.java) { put("status_eta", "30") }
    // the row cannot go through Gson: the old round trip failed on it
    org.junit.jupiter.api.assertThrows<UnsupportedOperationException> { gson.toJson(row) }

    val expected = sep24Answer(sep24Row("deposit") { put("status_eta", "30") }, fields)
    assertEquals(expected, sep24Answer(row, fields))
  }

  // SEPLIST-15: no line per row, at any level
  @Test
  @LockAndMockStatic([Log::class])
  fun `sep24 conversion writes no log line per row`() {
    val logger = CapturingLogger()
    every { Log.getLogger() } returns logger

    sep24Answer(sep24Row("deposit"), fields)
    sep24Answer(sep24Row("withdrawal"), fields)

    assertEquals(emptyList<String>(), logger.allLines)
  }

  // SEPLIST-15: the refund payment count is still logged, only for rows that have refunds
  @Test
  @LockAndMockStatic([Log::class])
  fun `sep24 conversion logs only the refund payment count`() {
    val logger = CapturingLogger()
    every { Log.getLogger() } returns logger
    val row =
      sep24Row("deposit") {
        put(
          "refunds",
          mapOf(
            "amount_refunded" to "30",
            "amount_fee" to "1",
            "payments" to listOf(sep24Payment("r1", "30", "1")),
          ),
        )
      }

    sep24Answer(row, fields)

    assertEquals(listOf("1 refund payments found"), logger.allLines)
  }

  // ---- SEP-6 ------------------------------------------------------------------------------

  private fun sep6Amount(amount: String) =
    mapOf("amount" to amount, "asset" to "stellar:USDC:$USDC")

  @Test
  fun `sep6 deposit with refunds`() {
    val row =
      sep6Row("deposit") {
        put(
          "refunds",
          mapOf(
            "amount_refunded" to sep6Amount("60"),
            "amount_fee" to sep6Amount("1"),
            "payments" to
              listOf(
                mapOf(
                  "id" to "r1",
                  "id_type" to "stellar",
                  "amount" to sep6Amount("60"),
                  "fee" to sep6Amount("1"),
                  "requested_at" to "2026-01-04T00:00:00Z",
                  "refunded_at" to "2026-01-05T00:00:00Z",
                )
              ),
          ),
        )
      }
    assertGolden("sep6_deposit_refunds", sep6Answer(row, fields))
  }

  @Test
  fun `sep6 withdrawal without refunds`() {
    assertGolden("sep6_withdrawal_no_refunds", sep6Answer(sep6Row("withdrawal"), fields))
  }

  @Test
  fun `sep6 deposit-exchange without txn_fields`() {
    assertGolden(
      "sep6_deposit_exchange_no_txn_fields",
      sep6Answer(sep6Row("deposit-exchange"), emptyList()),
    )
  }
}

/** A stored row Gson cannot serialise: `Class` fields are refused by Gson's writer. */
class UnserializableSep24Transaction : JdbcSep24Transaction() {
  @Suppress("unused") val unserializable: Class<*> = String::class.java
}
