package org.stellar.anchor.platform.integrationtest

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import io.ktor.http.Url
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.skyscreamer.jsonassert.JSONAssert
import org.skyscreamer.jsonassert.JSONCompareMode
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepNotFoundException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.platform.PatchTransactionRequest
import org.stellar.anchor.api.platform.PatchTransactionsRequest
import org.stellar.anchor.api.platform.PlatformTransactionData
import org.stellar.anchor.api.platform.PlatformTransactionData.builder
import org.stellar.anchor.api.rpc.RpcRequest
import org.stellar.anchor.api.rpc.RpcResponse
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.sep.SepTransactionStatus.PENDING_TRANSACTION_INFO_UPDATE
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.api.sep.sep38.Sep38Context
import org.stellar.anchor.api.sep.sep38.Sep38QuoteResponse
import org.stellar.anchor.apiclient.PlatformApiClient
import org.stellar.anchor.auth.AuthHelper
import org.stellar.anchor.client.Sep12Client
import org.stellar.anchor.client.Sep38Client
import org.stellar.anchor.client.Sep6Client
import org.stellar.anchor.platform.IntegrationTestBase
import org.stellar.anchor.platform.TestConfig
import org.stellar.anchor.platform.TestSecrets.CLIENT_WALLET_SECRET
import org.stellar.anchor.platform.TestnetAccounts
import org.stellar.anchor.platform.gson
import org.stellar.anchor.util.Log
import org.stellar.reference.client.AnchorReferenceServerClient
import org.stellar.sdk.KeyPair
import org.stellar.walletsdk.anchor.auth
import org.stellar.walletsdk.horizon.SigningKeyPair

@Order(RUN_AFTER_PLATFORM_API_TESTS)
class Sep6Tests : IntegrationTestBase(TestConfig()) {
  private val sep6Client = Sep6Client(toml.getString("TRANSFER_SERVER"), token.token)
  private val sep38Client = Sep38Client(toml.getString("ANCHOR_QUOTE_SERVER"), this.token.token)
  private val clientWalletAccount = KeyPair.fromSecretSeed(CLIENT_WALLET_SECRET).accountId
  private val platformApiClient =
    PlatformApiClient(AuthHelper.forNone(), config.env["platform.server.url"]!!)
  private val anchorReferenceServerClient =
    AnchorReferenceServerClient(Url(config.env["reference.server.url"]!!))

  private fun authenticateWithMemo(keyPair: SigningKeyPair, memoId: ULong): String {
    return runBlocking { anchor.auth().authenticate(keyPair, memoId = memoId) }.token
  }

  private fun authenticateWithoutMemo(keyPair: SigningKeyPair): String {
    return runBlocking { anchor.auth().authenticate(keyPair) }.token
  }

  /**
   * Creates a fresh, isolated keypair, authenticates it, and issues [count] deposits for it -- so
   * count/order/filter assertions run against an account with an exact, deterministic transaction
   * set instead of the shared `sep6Client` wallet used by other tests in this file.
   */
  private fun createAccountWithDeposits(count: Int): Pair<Sep6Client, List<String>> {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val ids =
      (1..count).map {
        client.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!
      }
    return client to ids
  }

  private data class DepositWithdrawFixture(
    val client: Sep6Client,
    val depositId: String,
    val withdrawId: String,
    val depositExchangeId: String,
  )

  /**
   * Creates a fresh, isolated keypair, authenticates it, and issues one deposit, one withdrawal,
   * and one deposit-exchange for it -- so kind-filter assertions run against an account holding
   * `deposit`, `withdrawal`, and `deposit-exchange` with a deterministic id for each, proving the
   * `kind` filter distinguishes `deposit` from the similarly-named `deposit-exchange` rather than
   * matching it as a prefix.
   */
  private fun createAccountWithDepositAndWithdrawal(): DepositWithdrawFixture {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val depositId =
      client.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!
    val withdrawId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    val depositExchangeId =
      client
        .deposit(
          mapOf(
            "destination_asset" to "USDC",
            "source_asset" to "iso4217:USD",
            "amount" to "1",
            "account" to keyPair.address,
            "type" to "SWIFT",
          ),
          exchange = true,
        )
        .id!!
    return DepositWithdrawFixture(client, depositId, withdrawId, depositExchangeId)
  }

  /**
   * Fetches GET /transactions as a raw JSON array, bypassing [Sep6Client.getTransactions]'s parsed
   * response -- Gson silently nulls absent fields on a parsed object, which would hide a missing
   * required field from schema assertions.
   */
  private fun getTransactionsRawArray(client: Sep6Client, query: Map<String, String>): JsonArray {
    val urlBuilder = "${toml.getString("TRANSFER_SERVER")}/transactions".toHttpUrl().newBuilder()
    query.forEach { (key, value) -> urlBuilder.addQueryParameter(key, value) }
    val rawJson = client.httpGet(urlBuilder.build().toString(), client.jwt)!!
    return JsonParser.parseString(rawJson).asJsonObject.getAsJsonArray("transactions")
  }

  /**
   * Fetches GET /transaction as a raw JSON object, bypassing [Sep6Client.getTransaction]'s parsed
   * response -- Gson silently nulls absent fields on a parsed object, which would hide a missing
   * required field from schema assertions. Returns the whole response body, including its top-level
   * wrapper, so callers can assert the wrapper's key set as well as the nested `transaction`
   * object.
   */
  private fun getTransactionRaw(client: Sep6Client, id: String): JsonObject {
    val url =
      "${toml.getString("TRANSFER_SERVER")}/transaction"
        .toHttpUrl()
        .newBuilder()
        .addQueryParameter("id", id)
        .build()
        .toString()
    val rawJson = client.httpGet(url, client.jwt)!!
    return JsonParser.parseString(rawJson).asJsonObject
  }

  /**
   * Fetches GET /info as a raw JSON object, bypassing [Sep6Client.getInfo]'s parsed response --
   * Gson silently re-serializes the DTO, which would hide a malformed or extra raw field from the
   * per-asset field-metadata assertions.
   */
  private fun getInfoRaw(): JsonObject {
    val rawJson = sep6Client.httpGet("${toml.getString("TRANSFER_SERVER")}/info")!!
    return JsonParser.parseString(rawJson).asJsonObject
  }

  /**
   * SEP-6's own transaction status enum (sep-0006.md, "Transaction History" -> "`status` should be
   * one of:"). Deliberately NOT `org.stellar.anchor.api.sep.SepTransactionStatus` -- that enum is
   * shared across SEP-6/24/31, so it also accepts SEP-31-only values (`pending_sender`,
   * `pending_receiver`) and matches case-insensitively; a SEP-6 response must use exactly one of
   * these lowercase, snake_case strings.
   */
  private val sep6Statuses =
    setOf(
      "completed",
      "pending_external",
      "pending_anchor",
      "on_hold",
      "pending_stellar",
      "pending_trust",
      "pending_user",
      "pending_user_transfer_start",
      "pending_user_transfer_complete",
      "pending_customer_info_update",
      "pending_transaction_info_update",
      "incomplete",
      "expired",
      "no_market",
      "too_small",
      "too_large",
      "error",
      "refunded",
    )

  // Every other field sep-0006.md's transaction object table defines, by JSON type -- present only
  // to say "if this field is present, it must have this shape"; none of these are required.
  private val sep6OptionalStringFields =
    setOf(
      "more_info_url",
      "amount_in",
      "amount_in_asset",
      "amount_out",
      "amount_out_asset",
      "amount_fee",
      "amount_fee_asset",
      "quote_id",
      "from",
      "to",
      "external_extra",
      "external_extra_text",
      "deposit_memo",
      "deposit_memo_type",
      "withdraw_anchor_account",
      "withdraw_memo",
      "withdraw_memo_type",
      "stellar_transaction_id",
      "external_transaction_id",
      "message",
      "required_info_message",
      "claimable_balance_id",
    )
  private val sep6OptionalInstantFields =
    setOf("updated_at", "completed_at", "user_action_required_by")
  private val sep6OptionalNumberFields = setOf("status_eta")
  private val sep6OptionalBooleanFields = setOf("refunded")
  private val sep6OptionalObjectFields =
    setOf("fee_details", "refunds", "instructions", "required_info_updates")

  private fun assertJsonString(obj: JsonObject, field: String, required: Boolean) {
    val value = obj.get(field)
    if (value == null || value.isJsonNull) {
      Assertions.assertFalse(required) { "expected '$field' to be present and non-null in $obj" }
      return
    }
    Assertions.assertTrue(value.isJsonPrimitive && value.asJsonPrimitive.isString) {
      "expected '$field' to be a JSON string in $obj, was $value"
    }
  }

  private fun assertOptionalInstant(obj: JsonObject, field: String) {
    val value = obj.get(field)
    if (value == null || value.isJsonNull) return
    assertJsonString(obj, field, required = true)
    assertDoesNotThrow({ "expected '$field' ($value) to parse as an ISO-8601 instant" }) {
      Instant.parse(value.asString)
    }
  }

  private fun assertOptionalNumber(obj: JsonObject, field: String) {
    val value = obj.get(field)
    if (value == null || value.isJsonNull) return
    Assertions.assertTrue(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
      "expected '$field' to be a JSON number in $obj, was $value"
    }
  }

  private fun assertOptionalBoolean(obj: JsonObject, field: String) {
    val value = obj.get(field)
    if (value == null || value.isJsonNull) return
    Assertions.assertTrue(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) {
      "expected '$field' to be a JSON boolean in $obj, was $value"
    }
  }

  /**
   * `Amount` objects (`org.stellar.anchor.api.shared.Amount`) are `{amount, asset}` -- used
   * wherever sep-0006.md's schema text describes a plain amount *string* for a refund-related field
   * (`refunds.amount_refunded`/`amount_fee`, `refunds.payments[].amount`/`fee`). Confirmed against
   * `Refunds`/`RefundPayment`/`Amount` (api-schema) and the real fixture in
   * `Sep6TransactionUtilsTest.kt`, not assumed from the spec text alone.
   */
  private fun assertAmountObject(obj: JsonObject, field: String, required: Boolean) {
    val value = obj.get(field)
    if (value == null || value.isJsonNull) {
      Assertions.assertFalse(required) { "expected '$field' to be present and non-null in $obj" }
      return
    }
    Assertions.assertTrue(value.isJsonObject) {
      "expected '$field' to be a JSON object ({amount, asset}) in $obj, was $value"
    }
    val amountObj = value.asJsonObject
    assertJsonString(amountObj, "amount", required = true)
    assertJsonString(amountObj, "asset", required = false)
    val unknown = amountObj.keySet() - setOf("amount", "asset")
    Assertions.assertTrue(unknown.isEmpty()) {
      "unexpected field(s) $unknown in '$field': $amountObj"
    }
  }

  /** Fee Details Object Schema (sep-0006.md), incl. Fee Details Details Object Schema. */
  private fun assertValidFeeDetails(feeDetails: JsonObject) {
    assertJsonString(feeDetails, "total", required = true)
    assertJsonString(feeDetails, "asset", required = true)
    feeDetails
      .get("details")
      ?.takeIf { !it.isJsonNull }
      ?.let { details ->
        Assertions.assertTrue(details.isJsonArray) {
          "expected 'fee_details.details' to be a JSON array, was $details"
        }
        details.asJsonArray.forEach { entry ->
          Assertions.assertTrue(entry.isJsonObject) {
            "expected each 'fee_details.details' entry to be a JSON object, was $entry"
          }
          val detail = entry.asJsonObject
          assertJsonString(detail, "name", required = true)
          assertJsonString(detail, "amount", required = true)
          // `FeeDescription.description` (api-schema) is a real, optional field -- not in
          // sep-0006.md's own "Fee Details Details Object Schema" table, but present in this
          // codebase's actual response shape, so it must be accepted, not rejected as unknown.
          assertJsonString(detail, "description", required = false)
          val unknownDetailFields = detail.keySet() - setOf("name", "amount", "description")
          Assertions.assertTrue(unknownDetailFields.isEmpty()) {
            "unexpected field(s) $unknownDetailFields in a 'fee_details.details' entry: $detail"
          }
        }
      }
    val unknown = feeDetails.keySet() - setOf("total", "asset", "details")
    Assertions.assertTrue(unknown.isEmpty()) {
      "unexpected field(s) $unknown in 'fee_details': $feeDetails"
    }
  }

  /** Refunds Object Schema + Refund Payment Object Schema (sep-0006.md). */
  private fun assertValidRefunds(refunds: JsonObject) {
    assertAmountObject(refunds, "amount_refunded", required = true)
    assertAmountObject(refunds, "amount_fee", required = true)
    val payments = refunds.get("payments")
    Assertions.assertTrue(payments != null && !payments.isJsonNull && payments.isJsonArray) {
      "expected 'refunds.payments' to be a JSON array in $refunds"
    }
    payments!!.asJsonArray.forEach { entry ->
      Assertions.assertTrue(entry.isJsonObject) {
        "expected each 'refunds.payments' entry to be a JSON object, was $entry"
      }
      val payment = entry.asJsonObject
      assertJsonString(payment, "id", required = true)
      assertJsonString(payment, "id_type", required = true)
      assertAmountObject(payment, "amount", required = true)
      assertAmountObject(payment, "fee", required = true)
      Assertions.assertTrue(payment.get("id_type").asString in setOf("stellar", "external")) {
        "expected 'refunds.payments[].id_type' to be 'stellar' or 'external', was ${payment.get("id_type")}"
      }
      // `RefundPayment` (api-schema) also carries `requested_at`/`refunded_at` -- not in
      // sep-0006.md's own Refund Payment Object Schema table, but a real, optional part of this
      // codebase's actual response shape, so they must be accepted, not rejected as unknown.
      assertOptionalInstant(payment, "requested_at")
      assertOptionalInstant(payment, "refunded_at")
      val unknownPaymentFields =
        payment.keySet() - setOf("id", "id_type", "amount", "fee", "requested_at", "refunded_at")
      Assertions.assertTrue(unknownPaymentFields.isEmpty()) {
        "unexpected field(s) $unknownPaymentFields in a 'refunds.payments' entry: $payment"
      }
    }
    val unknown = refunds.keySet() - setOf("amount_refunded", "amount_fee", "payments")
    Assertions.assertTrue(unknown.isEmpty()) {
      "unexpected field(s) $unknown in 'refunds': $refunds"
    }
  }

  /**
   * `instructions` is a map of SEP-9 financial-account-field name -> `{value, description}` (SEP-9
   * financial account fields section). Field names are caller/anchor-defined, so only the shape of
   * each entry is checked, not a fixed key set.
   */
  private fun assertValidInstructions(instructions: JsonObject) {
    instructions.entrySet().forEach { (fieldName, value) ->
      Assertions.assertTrue(value.isJsonObject) {
        "expected instructions.'$fieldName' to be a JSON object, was $value"
      }
      val field = value.asJsonObject
      assertJsonString(field, "value", required = true)
      assertJsonString(field, "description", required = false)
      val unknown = field.keySet() - setOf("value", "description")
      Assertions.assertTrue(unknown.isEmpty()) {
        "unexpected field(s) $unknown in instructions.'$fieldName': $field"
      }
    }
  }

  /**
   * `required_info_updates` is documented in sep-0006.md as "described in the same format as /info"
   * -- a map of field name -> `{description, choices, optional}`, the same `AssetInfo.Field` shape
   * `/info`'s own fields use. Field names are caller/anchor-defined, so only the shape of each
   * entry is checked, not a fixed key set. `description` is treated as required, matching every
   * real per-field entry this codebase's response actually produces (a humanized version of the
   * field name, since SEP-6 has no richer per-field metadata store); `choices` and `optional` are
   * optional/defaultable per `AssetInfo.Field`.
   */
  private fun assertValidRequiredInfoUpdates(requiredInfoUpdates: JsonObject) {
    requiredInfoUpdates.entrySet().forEach { (fieldName, value) ->
      Assertions.assertTrue(value.isJsonObject) {
        "expected required_info_updates.'$fieldName' to be a JSON object, was $value"
      }
      val field = value.asJsonObject
      assertJsonString(field, "description", required = true)
      field
        .get("choices")
        ?.takeIf { !it.isJsonNull }
        ?.let { choices ->
          Assertions.assertTrue(choices.isJsonArray) {
            "expected required_info_updates.'$fieldName'.choices to be a JSON array, was $choices"
          }
          choices.asJsonArray.forEach { entry ->
            Assertions.assertTrue(entry.isJsonPrimitive && entry.asJsonPrimitive.isString) {
              "expected each entry of required_info_updates.'$fieldName'.choices to be a JSON string, was $entry"
            }
          }
        }
      assertOptionalBoolean(field, "optional")
      val unknown = field.keySet() - setOf("description", "choices", "optional")
      Assertions.assertTrue(unknown.isEmpty()) {
        "unexpected field(s) $unknown in required_info_updates.'$fieldName': $field"
      }
    }
  }

  /**
   * Validates a single SEP-6 transaction object from raw JSON, exhaustively, against every field
   * `sep-0006.md`'s "Transaction History" response schema defines: `id`/`kind`/`status` plus a
   * caller-specified extra field (`to` for deposit, `from` for withdrawal) are required; every
   * other documented field is checked for the correct JSON shape *if present*; and any field name
   * not in the schema at all fails the assertion, so a stray SEP-24/31-only field can't slip
   * through unnoticed.
   */
  private fun assertValidSep6TransactionSchema(txn: JsonObject, requiredField: String) {
    listOf("id", "kind", requiredField).forEach { field -> assertJsonString(txn, field, true) }

    assertJsonString(txn, "status", required = true)
    val status = txn.get("status").asString
    Assertions.assertTrue(sep6Statuses.contains(status)) {
      "expected 'status' ($status) to be one of SEP-6's defined status values: $sep6Statuses"
    }

    // `started_at` is optional per the spec's general schema, but every code path exercised by this
    // test suite always populates it -- so it's required here, as a stricter check on our own
    // reference server's actual behavior, not a spec violation.
    assertJsonString(txn, "started_at", required = true)
    assertDoesNotThrow({
      "expected 'started_at' (${txn.get("started_at")}) to parse as an ISO-8601 instant"
    }) {
      Instant.parse(txn.get("started_at").asString)
    }

    sep6OptionalStringFields.forEach { field -> assertJsonString(txn, field, required = false) }
    sep6OptionalInstantFields.forEach { field -> assertOptionalInstant(txn, field) }
    sep6OptionalNumberFields.forEach { field -> assertOptionalNumber(txn, field) }
    sep6OptionalBooleanFields.forEach { field -> assertOptionalBoolean(txn, field) }

    txn
      .get("fee_details")
      ?.takeIf { !it.isJsonNull }
      ?.let { assertValidFeeDetails(it.asJsonObject) }
    txn.get("refunds")?.takeIf { !it.isJsonNull }?.let { assertValidRefunds(it.asJsonObject) }
    txn
      .get("instructions")
      ?.takeIf { !it.isJsonNull }
      ?.let { assertValidInstructions(it.asJsonObject) }
    txn
      .get("required_info_updates")
      ?.takeIf { !it.isJsonNull }
      ?.let { assertValidRequiredInfoUpdates(it.asJsonObject) }

    val knownFields =
      setOf("id", "kind", "status", "started_at", requiredField) +
        sep6OptionalStringFields +
        sep6OptionalInstantFields +
        sep6OptionalNumberFields +
        sep6OptionalBooleanFields +
        sep6OptionalObjectFields
    val unknownFields = txn.keySet() - knownFields
    Assertions.assertTrue(unknownFields.isEmpty()) {
      "unexpected field(s) $unknownFields not defined by the SEP-6 transaction schema in $txn"
    }
  }

  @Test
  fun `test Sep6 info endpoint`() {
    val info = sep6Client.getInfo()
    JSONAssert.assertEquals(expectedSep6Info, gson.toJson(info), JSONCompareMode.STRICT)
  }

  @Test
  fun `test sep6 deposit`() {
    val request =
      mapOf(
        "asset_code" to "USDC",
        "account" to clientWalletAccount,
        "amount" to "1",
        "type" to "SWIFT",
      )
    val response = sep6Client.deposit(request)
    Log.info("GET /deposit response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6DepositResponse,
      gson.toJson(savedDepositTxn),
      JSONCompareMode.LENIENT,
    )
    Assertions.assertNotNull(savedDepositTxn.transaction.moreInfoUrl)
  }

  @Test
  fun `test sep6 deposit from a wallet supporting claimable balances proceeds normally`() {
    // This anchor doesn't support claimable balances (sep6.features.claimable_balances is false --
    // see the existing `/info` assertion, "claimable_balances": false). Per sep-0006.md, a wallet
    // may still send `claimable_balances_supported=true`; the anchor must fall back to the ordinary
    // deposit flow rather than reject the request or otherwise misbehave.
    val request =
      mapOf(
        "asset_code" to "USDC",
        "account" to clientWalletAccount,
        "amount" to "1",
        "type" to "SWIFT",
        "claimable_balances_supported" to "true",
      )
    val response = sep6Client.deposit(request)
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn =
      getTransactionRaw(sep6Client, response.id!!).getAsJsonObject("transaction")
    Assertions.assertFalse(savedDepositTxn.has("claimable_balance_id")) {
      "expected no claimable_balance_id on a deposit from an anchor that doesn't support claimable balances, got: $savedDepositTxn"
    }
  }

  @Test
  fun `test sep6 deposit-exchange from a wallet supporting claimable balances proceeds normally`() {
    // Same non-support as the plain-deposit case above, exercised through /deposit-exchange.
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "1",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "claimable_balances_supported" to "true",
      )
    val response = sep6Client.deposit(request, exchange = true)
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn =
      getTransactionRaw(sep6Client, response.id!!).getAsJsonObject("transaction")
    Assertions.assertFalse(savedDepositTxn.has("claimable_balance_id")) {
      "expected no claimable_balance_id on a deposit-exchange from an anchor that doesn't support claimable balances, got: $savedDepositTxn"
    }
  }

  @Test
  fun `test sep6 GET transactions does not leak another memo's transactions on a shared account`() {
    val sharedKeyPair = SigningKeyPair(KeyPair.random())
    val noMemoJwt = authenticateWithoutMemo(sharedKeyPair)
    val memoAJwt = authenticateWithMemo(sharedKeyPair, 111UL)
    val memoBJwt = authenticateWithMemo(sharedKeyPair, 222UL)

    val noMemoClient = Sep6Client(toml.getString("TRANSFER_SERVER"), noMemoJwt)
    val memoAClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoAJwt)
    val memoBClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoBJwt)

    fun depositRequest() =
      mapOf(
        "asset_code" to "USDC",
        "account" to sharedKeyPair.address,
        "amount" to "1",
        "type" to "SWIFT",
      )

    val noMemoTxnId = noMemoClient.deposit(depositRequest()).id!!
    val memoATxnId = memoAClient.deposit(depositRequest()).id!!
    val memoBTxnId = memoBClient.deposit(depositRequest()).id!!

    val listedIds =
      noMemoClient
        .getTransactions(mapOf("asset_code" to "USDC", "account" to sharedKeyPair.address))
        .transactions
        .map { it.id }

    Assertions.assertTrue(listedIds.contains(noMemoTxnId)) {
      "caller's own no-memo transaction should be visible in its own list"
    }
    Assertions.assertFalse(listedIds.contains(memoATxnId)) {
      "GET /transactions leaked another memo's transaction ($memoATxnId) to a bare-account caller sharing the same Stellar account"
    }
    Assertions.assertFalse(listedIds.contains(memoBTxnId)) {
      "GET /transactions leaked another memo's transaction ($memoBTxnId) to a bare-account caller sharing the same Stellar account"
    }
  }

  @Test
  fun `test sep6 GET transactions rejects account param that does not match the JWT`() {
    assertThrows<SepNotAuthorizedException> {
      sep6Client.getTransactions(
        mapOf("asset_code" to "USDC", "account" to KeyPair.random().accountId)
      )
    }
  }

  @Test
  fun `test sep6 GET transactions with account omitted stays scoped to the JWT's own memo on a shared account`() {
    val sharedKeyPair = SigningKeyPair(KeyPair.random())
    val memoAJwt = authenticateWithMemo(sharedKeyPair, 111UL)
    val memoBJwt = authenticateWithMemo(sharedKeyPair, 222UL)

    val memoAClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoAJwt)
    val memoBClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoBJwt)

    fun depositRequest() =
      mapOf(
        "asset_code" to "USDC",
        "account" to sharedKeyPair.address,
        "amount" to "1",
        "type" to "SWIFT",
      )

    val memoATxnId = memoAClient.deposit(depositRequest()).id!!
    val memoBTxnId = memoBClient.deposit(depositRequest()).id!!

    val listedIds =
      memoAClient.getTransactions(mapOf("asset_code" to "USDC")).transactions.map { it.id }

    Assertions.assertTrue(listedIds.contains(memoATxnId)) {
      "expected memo A's own transaction to be visible when account is omitted"
    }
    Assertions.assertFalse(listedIds.contains(memoBTxnId)) {
      "GET /transactions leaked memo B's transaction ($memoBTxnId) to memo A's JWT when account was omitted"
    }
  }

  @Test
  fun `test sep6 deposit appears in transactions listing with valid schema`() {
    val depositId =
      sep6Client
        .deposit(
          mapOf(
            "asset_code" to "USDC",
            "account" to clientWalletAccount,
            "amount" to "1",
            "type" to "SWIFT",
          )
        )
        .id!!

    val transactions =
      getTransactionsRawArray(
        sep6Client,
        mapOf("asset_code" to "USDC", "account" to clientWalletAccount),
      )
    val depositTxn =
      transactions.map { it.asJsonObject }.find { it.get("id").asString == depositId }

    Assertions.assertNotNull(depositTxn) {
      "expected deposit ($depositId) to be present in the transactions listing"
    }
    assertValidSep6TransactionSchema(depositTxn!!, "to")
  }

  @Test
  fun `test sep6 withdrawal appears in transactions listing with valid schema`() {
    val withdrawId =
      sep6Client
        .withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1"))
        .id!!

    val transactions =
      getTransactionsRawArray(
        sep6Client,
        mapOf("asset_code" to "USDC", "account" to clientWalletAccount),
      )
    val withdrawTxn =
      transactions.map { it.asJsonObject }.find { it.get("id").asString == withdrawId }

    Assertions.assertNotNull(withdrawTxn) {
      "expected withdrawal ($withdrawId) to be present in the transactions listing"
    }
    assertValidSep6TransactionSchema(withdrawTxn!!, "from")
  }

  @Test
  fun `test sep6 GET transactions returns empty list for account with no history`() {
    val freshKeyPair = SigningKeyPair(KeyPair.random())
    val freshJwt = authenticateWithoutMemo(freshKeyPair)
    val freshClient = Sep6Client(toml.getString("TRANSFER_SERVER"), freshJwt)

    val response = freshClient.getTransactions(mapOf("asset_code" to "USDC"))

    Assertions.assertNotNull(response.transactions)
    Assertions.assertEquals(0, response.transactions.size)
  }

  @Test
  fun `test sep6 GET transactions honors limit parameter exactly`() {
    val (client, _) = createAccountWithDeposits(3)

    val response = client.getTransactions(mapOf("asset_code" to "USDC", "limit" to "1"))

    Assertions.assertEquals(1, response.transactions.size)
  }

  @Test
  fun `test sep6 GET transactions are ordered by started_at descending`() {
    val (client, depositIds) = createAccountWithDeposits(3)

    val startedAts =
      client.getTransactions(mapOf("asset_code" to "USDC")).transactions.map {
        Instant.parse(it.startedAt)
      }

    Assertions.assertEquals(depositIds.size, startedAts.size) {
      "expected all ${depositIds.size} fixture deposits to be returned before checking their order" +
        " -- got ${startedAts.size}, which would make the pairwise check below vacuous"
    }

    for (i in 0 until startedAts.size - 1) {
      Assertions.assertTrue(startedAts[i] >= startedAts[i + 1]) {
        "expected started_at[$i] (${startedAts[i]}) to be >= started_at[${i + 1}] (${startedAts[i + 1]})"
      }
    }
  }

  @Test
  fun `test sep6 GET transactions no_older_than filters strictly newer records`() {
    val (client, _) = createAccountWithDeposits(3)

    val transactions = client.getTransactions(mapOf("asset_code" to "USDC")).transactions
    val oldest = transactions.minByOrNull { Instant.parse(it.startedAt) }!!

    val response =
      client.getTransactions(mapOf("asset_code" to "USDC", "no_older_than" to oldest.startedAt))
    val ids = response.transactions.map { it.id }

    Assertions.assertEquals(2, ids.size)
    Assertions.assertFalse(ids.contains(oldest.id)) {
      "expected the boundary record (${oldest.id}) to be excluded by no_older_than"
    }
  }

  @Test
  fun `test sep6 GET transactions kind=deposit returns only the deposit`() {
    val (client, depositId, withdrawId, depositExchangeId) = createAccountWithDepositAndWithdrawal()

    val ids =
      client.getTransactions(mapOf("asset_code" to "USDC", "kind" to "deposit")).transactions.map {
        it.id
      }

    Assertions.assertTrue(ids.contains(depositId)) {
      "expected kind=deposit to return the deposit ($depositId)"
    }
    Assertions.assertFalse(ids.contains(withdrawId)) {
      "expected kind=deposit to exclude the withdrawal ($withdrawId)"
    }
    Assertions.assertFalse(ids.contains(depositExchangeId)) {
      "expected kind=deposit to exclude the deposit-exchange ($depositExchangeId)"
    }
  }

  @Test
  fun `test sep6 GET transactions kind=withdrawal returns only the withdrawal`() {
    val (client, depositId, withdrawId, depositExchangeId) = createAccountWithDepositAndWithdrawal()

    val ids =
      client
        .getTransactions(mapOf("asset_code" to "USDC", "kind" to "withdrawal"))
        .transactions
        .map { it.id }

    Assertions.assertTrue(ids.contains(withdrawId)) {
      "expected kind=withdrawal to return the withdrawal ($withdrawId)"
    }
    Assertions.assertFalse(ids.contains(depositId)) {
      "expected kind=withdrawal to exclude the deposit ($depositId)"
    }
    Assertions.assertFalse(ids.contains(depositExchangeId)) {
      "expected kind=withdrawal to exclude the deposit-exchange ($depositExchangeId)"
    }
  }

  @Test
  fun `test sep6 GET transactions rejects unsupported asset_code`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.getTransactions(mapOf("asset_code" to "NOPE"))
      }
    assert(ex.message!!.contains("asset code NOPE not supported")) {
      "Expected an unsupported-asset error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 GET transactions rejects request without asset_code`() {
    val ex = assertThrows<SepException> { sep6Client.getTransactions(mapOf()) }
    assert(ex.message!!.contains("asset_code")) {
      "Expected a missing 'asset_code' parameter error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 GET transactions rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.getTransactions(mapOf("asset_code" to "USDC"))
    }
  }

  /**
   * The owner pages with its own id: proves the id exists and is usable, so a 400 for another
   * caller can only mean "hidden", never "never created".
   */
  private fun assertOwnerCanPage(ownerClient: Sep6Client, pagingId: String) {
    ownerClient.getTransactions(mapOf("asset_code" to "USDC", "paging_id" to pagingId))
  }

  private fun assertPagingRejected(client: Sep6Client, pagingId: String) {
    val ex =
      assertThrows<SepValidationException> {
        client.getTransactions(mapOf("asset_code" to "USDC", "paging_id" to pagingId))
      }
    Assertions.assertEquals("invalid paging_id field: $pagingId", errorMessage(ex))
  }

  @Test
  fun `test sep6 GET transactions rejects a paging_id belonging to a different account`() {
    val (ownerClient, ownerIds) = createAccountWithDeposits(1)
    assertOwnerCanPage(ownerClient, ownerIds[0])

    val (strangerClient, _) = createAccountWithDeposits(1)

    assertPagingRejected(strangerClient, ownerIds[0])
  }

  @Test
  fun `test sep6 GET transactions rejects a paging_id belonging to a different memo on the same account`() {
    val sharedKeyPair = SigningKeyPair(KeyPair.random())
    val memoAClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithMemo(sharedKeyPair, 111UL))
    val memoBClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithMemo(sharedKeyPair, 222UL))
    val memoATxnId =
      memoAClient
        .deposit(
          mapOf(
            "asset_code" to "USDC",
            "account" to sharedKeyPair.address,
            "amount" to "1",
            "type" to "SWIFT",
          )
        )
        .id!!
    assertOwnerCanPage(memoAClient, memoATxnId)

    assertPagingRejected(memoBClient, memoATxnId)
  }

  @Test
  fun `test sep6 GET transactions rejects a paging_id that does not exist`() {
    val (client, _) = createAccountWithDeposits(1)

    assertPagingRejected(client, UUID.randomUUID().toString())
  }

  @Test
  fun `test sep6 GET transactions pages from the caller's own paging_id`() {
    val (client, ids) = createAccountWithDeposits(3)
    val newest = ids[2]

    val pagedIds =
      client
        .getTransactions(mapOf("asset_code" to "USDC", "paging_id" to newest))
        .transactions
        .map { it.id }

    Assertions.assertEquals(listOf(ids[1], ids[0]), pagedIds) {
      "paging from the newest of 3 deposits must return exactly the 2 older ones, newest first," +
        " and not the paging transaction itself ($newest)"
    }
  }

  @Test
  fun `test sep6 GET transaction rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> { noAuthClient.getTransaction(mapOf("id" to "any-id")) }
  }

  @Test
  fun `test sep6 GET transaction rejects request naming no transaction`() {
    val ex = assertThrows<SepValidationException> { sep6Client.getTransaction(mapOf()) }
    assert(
      ex.message!!.contains(
        "One of id, stellar_transaction_id, or external_transaction_id is required"
      )
    ) {
      "Expected a missing-identifier error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 GET transaction returns 404 for an unknown id`() {
    val ex =
      assertThrows<SepNotFoundException> {
        sep6Client.getTransaction(mapOf("id" to UUID.randomUUID().toString()))
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 GET transaction returns 404 for an unknown external_transaction_id`() {
    val ex =
      assertThrows<SepNotFoundException> {
        sep6Client.getTransaction(
          mapOf("external_transaction_id" to "unknown-${UUID.randomUUID()}")
        )
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 GET transaction returns 404 for an unknown stellar_transaction_id`() {
    val ex =
      assertThrows<SepNotFoundException> {
        sep6Client.getTransaction(mapOf("stellar_transaction_id" to "unknown-${UUID.randomUUID()}"))
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 GET transaction hides a transaction belonging to a different account`() {
    val ownerKeyPair = SigningKeyPair(KeyPair.random())
    val ownerJwt = authenticateWithoutMemo(ownerKeyPair)
    val ownerClient = Sep6Client(toml.getString("TRANSFER_SERVER"), ownerJwt)
    val depositId =
      ownerClient.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!

    val strangerKeyPair = SigningKeyPair(KeyPair.random())
    val strangerJwt = authenticateWithoutMemo(strangerKeyPair)
    val strangerClient = Sep6Client(toml.getString("TRANSFER_SERVER"), strangerJwt)

    val ex =
      assertThrows<SepNotFoundException> { strangerClient.getTransaction(mapOf("id" to depositId)) }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 GET transaction hides a transaction belonging to a different memo on the same account`() {
    val sharedKeyPair = SigningKeyPair(KeyPair.random())
    val memoAJwt = authenticateWithMemo(sharedKeyPair, 111UL)
    val memoAClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoAJwt)
    val depositId =
      memoAClient.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!

    val memoBJwt = authenticateWithMemo(sharedKeyPair, 222UL)
    val memoBClient = Sep6Client(toml.getString("TRANSFER_SERVER"), memoBJwt)

    val ex =
      assertThrows<SepNotFoundException> { memoBClient.getTransaction(mapOf("id" to depositId)) }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 GET transaction resolves a transaction by external_transaction_id`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val depositId =
      client.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!

    val externalTransactionId = "sep6-404s-external-${UUID.randomUUID()}"
    val rpcActionRequestsJson =
      SEP6_EXTERNAL_TRANSACTION_ID_FLOW_ACTION_REQUESTS.replace("%TX_ID%", depositId)
        .replace("%EXTERNAL_TRANSACTION_ID%", externalTransactionId)
    val rpcActionRequestsType = object : TypeToken<List<RpcRequest>>() {}.type
    val rpcActionRequests: List<RpcRequest> =
      gson.fromJson(rpcActionRequestsJson, rpcActionRequestsType)
    platformApiClient.sendRpcRequest(rpcActionRequests).use { response ->
      Assertions.assertTrue(response.isSuccessful) { "RPC setup failed with HTTP ${response.code}" }
    }

    val found = client.getTransaction(mapOf("external_transaction_id" to externalTransactionId))
    Assertions.assertEquals(depositId, found.transaction.id)
  }

  @Test
  fun `test sep6 deposit-exchange without quote`() {
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "1",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
      )

    val response = sep6Client.deposit(request, exchange = true)
    Log.info("GET /deposit-exchange response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6DepositExchangeResponse,
      gson.toJson(savedDepositTxn),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test sep6 deposit-exchange with quote`() {
    val quoteId =
      postQuote(
        "iso4217:USD",
        "10",
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
      )
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "quote_id" to quoteId,
      )

    val response = sep6Client.deposit(request, exchange = true)
    Log.info("GET /deposit-exchange response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6DepositExchangeWithQuoteResponse,
      gson.toJson(savedDepositTxn),
      JSONCompareMode.LENIENT,
    )
    Assertions.assertNotNull(savedDepositTxn.transaction.moreInfoUrl)
  }

  @Test
  fun `test sep6 deposit-exchange rejects a funding method that conflicts with the quote`() {
    val quoteId =
      postQuote(
        "iso4217:USD",
        "10",
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
        sellDeliveryMethod = "WIRE",
      )
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        "account" to clientWalletAccount,
        "funding_method" to "SWIFT",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.deposit(request, exchange = true) }
    Assertions.assertEquals(
      "funding_method(SWIFT) does not match quote sell delivery method(WIRE)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 deposit-exchange rejects an unknown quote_id`() {
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "quote_id" to "not-a-real-quote-id",
      )

    val ex = assertThrows<SepException> { sep6Client.deposit(request, exchange = true) }
    Assertions.assertEquals("Quote not found", errorMessage(ex))
  }

  @Test
  fun `test sep6 deposit-exchange rejects a source asset that conflicts with the quote`() {
    val quoteId =
      postQuote(
        "iso4217:USD",
        "10",
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
      )
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:CAD",
        "amount" to "10",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.deposit(request, exchange = true) }
    Assertions.assertEquals(
      "source asset(iso4217:CAD) does not match quote sell asset(iso4217:USD)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 deposit-exchange rejects a destination asset that conflicts with the quote`() {
    // destination_asset always resolves to the SEP-6-enabled USDC issuer (GDQO -- the only USDC
    // asset with a sep6 block), so a mismatch can't be reached by naming a second issuer. Instead,
    // the quote is firmed for a different buy asset (native) than the request's destination_asset
    // (USDC) will ever resolve to.
    val quoteId = postQuote("iso4217:USD", "10", "stellar:native")
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.deposit(request, exchange = true) }
    Assertions.assertEquals(
      "destination asset(stellar:USDC:${TestnetAccounts.USDC_ISSUER}) " +
        "does not match quote buy asset(stellar:native)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 deposit-exchange rejects an amount that conflicts with the quote, then accepts a matching request with the same quote_id`() {
    val quoteId =
      postQuote(
        "iso4217:USD",
        "10",
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
      )
    val mismatchedRequest =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "5",
        "account" to clientWalletAccount,
        "type" to "SWIFT",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.deposit(mismatchedRequest, exchange = true) }
    Assertions.assertEquals(
      "amount(5) does not match quote sell amount(10)",
      errorMessage(ex),
    )

    // The rejection above must not have consumed the quote -- a subsequent request with the same
    // quote_id and the matching amount succeeds.
    val matchingRequest = mismatchedRequest + ("amount" to "10")
    val response = sep6Client.deposit(matchingRequest, exchange = true)
    assert(!response.id.isNullOrEmpty())
  }

  @Test
  fun `test sep6 deposit falls back to the JWT's own account when account param is omitted`() {
    val request = mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")
    val response = sep6Client.deposit(request)
    Log.info("GET /deposit response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    Assertions.assertEquals(clientWalletAccount, savedDepositTxn.transaction.to)
  }

  @Test
  fun `test sep6 deposit-exchange falls back to the JWT's own account when account param is omitted`() {
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "1",
        "type" to "SWIFT",
      )
    val response = sep6Client.deposit(request, exchange = true)
    Log.info("GET /deposit-exchange response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    Assertions.assertEquals(clientWalletAccount, savedDepositTxn.transaction.to)
  }

  @Test
  fun `test sep6 GET transactions returns own transactions when account param is omitted`() {
    val depositId =
      sep6Client
        .deposit(
          mapOf(
            "asset_code" to "USDC",
            "account" to clientWalletAccount,
            "amount" to "1",
            "type" to "SWIFT",
          )
        )
        .id!!

    val response = sep6Client.getTransactions(mapOf("asset_code" to "USDC"))

    Assertions.assertTrue(response.transactions.map { it.id }.contains(depositId)) {
      "expected the JWT's own deposit ($depositId) to be present when account is omitted"
    }
  }

  @Test
  fun `test sep6 withdraw`() {
    val request = mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")
    val response = sep6Client.withdraw(request)
    Log.info("GET /withdraw response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedWithdrawTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6WithdrawResponse,
      gson.toJson(savedWithdrawTxn),
      JSONCompareMode.LENIENT,
    )
    Assertions.assertNotNull(savedWithdrawTxn.transaction.moreInfoUrl)
  }

  @Test
  fun `test sep6 withdraw-exchange without quote`() {
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "1",
        "type" to "bank_account",
      )

    val response = sep6Client.withdraw(request, exchange = true)
    Log.info("GET /withdraw-exchange response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedDepositTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6WithdrawExchangeResponse,
      gson.toJson(savedDepositTxn),
      JSONCompareMode.LENIENT,
    )
  }

  @Test
  fun `test sep6 withdraw-exchange with quote`() {
    val quoteId =
      postQuote(
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
        "10",
        "iso4217:USD",
      )
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "10",
        "type" to "bank_account",
        "quote_id" to quoteId,
      )

    val response = sep6Client.withdraw(request, exchange = true)
    Log.info("GET /withdraw-exchange response: $response")
    assert(!response.id.isNullOrEmpty())

    val savedWithdrawTxn = sep6Client.getTransaction(mapOf("id" to response.id!!))
    JSONAssert.assertEquals(
      expectedSep6WithdrawExchangeWithQuoteResponse,
      gson.toJson(savedWithdrawTxn),
      JSONCompareMode.LENIENT,
    )
    Assertions.assertNotNull(savedWithdrawTxn.transaction.moreInfoUrl)
  }

  @Test
  fun `test sep6 withdraw-exchange rejects a funding method that conflicts with the quote`() {
    val quoteId =
      postQuote(
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
        "10",
        "iso4217:USD",
        buyDeliveryMethod = "WIRE",
      )
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "10",
        "funding_method" to "bank_account",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.withdraw(request, exchange = true) }
    Assertions.assertEquals(
      "funding_method(bank_account) does not match quote buy delivery method(WIRE)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 withdraw-exchange rejects an unknown quote_id`() {
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "10",
        "type" to "bank_account",
        "quote_id" to "not-a-real-quote-id",
      )

    val ex = assertThrows<SepException> { sep6Client.withdraw(request, exchange = true) }
    Assertions.assertEquals("Quote not found", errorMessage(ex))
  }

  @Test
  fun `test sep6 withdraw-exchange rejects a source asset that conflicts with the quote`() {
    // source_asset always resolves to the SEP-6-enabled USDC issuer (GDQO -- the only USDC asset
    // with a sep6 withdraw block), so a mismatch can't be reached by naming a second issuer.
    // Instead, the quote is firmed for a different sell asset (native) than the request's
    // source_asset (USDC) will ever resolve to.
    val quoteId = postQuote("stellar:native", "10", "iso4217:USD")
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "10",
        "type" to "bank_account",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.withdraw(request, exchange = true) }
    Assertions.assertEquals(
      "source asset(stellar:USDC:${TestnetAccounts.USDC_ISSUER}) " +
        "does not match quote sell asset(stellar:native)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 withdraw-exchange rejects a destination asset that conflicts with the quote`() {
    val quoteId =
      postQuote(
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
        "10",
        "iso4217:USD",
      )
    val request =
      mapOf(
        "destination_asset" to "iso4217:CAD",
        "source_asset" to "USDC",
        "amount" to "10",
        "type" to "bank_account",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.withdraw(request, exchange = true) }
    Assertions.assertEquals(
      "destination asset(iso4217:CAD) does not match quote buy asset(iso4217:USD)",
      errorMessage(ex),
    )
  }

  @Test
  fun `test sep6 withdraw-exchange rejects an amount that conflicts with the quote, then accepts a matching request with the same quote_id`() {
    val quoteId =
      postQuote(
        "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
        "10",
        "iso4217:USD",
      )
    val mismatchedRequest =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "5",
        "type" to "bank_account",
        "quote_id" to quoteId,
      )

    val ex = assertThrows<SepException> { sep6Client.withdraw(mismatchedRequest, exchange = true) }
    Assertions.assertEquals(
      "amount(5) does not match quote sell amount(10)",
      errorMessage(ex),
    )

    // The rejection above must not have consumed the quote -- a subsequent request with the same
    // quote_id and the matching amount succeeds.
    val matchingRequest = mismatchedRequest + ("amount" to "10")
    val response = sep6Client.withdraw(matchingRequest, exchange = true)
    assert(!response.id.isNullOrEmpty())
  }

  @Test
  fun `test sep6 deposit rejects account outside destination policy`() {
    val freshAccount = KeyPair.random().accountId
    val ex =
      assertThrows<SepException> {
        sep6Client.deposit(
          mapOf(
            "asset_code" to "USDC",
            "account" to freshAccount,
            "amount" to "1",
            "type" to "SWIFT"
          )
        )
      }
    assert(ex.message!!.contains("Provided 'account' is not allowed")) {
      "Expected destination policy error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 deposit-exchange rejects account outside destination policy`() {
    val freshAccount = KeyPair.random().accountId
    val ex =
      assertThrows<SepException> {
        sep6Client.deposit(
          mapOf(
            "destination_asset" to "USDC",
            "source_asset" to "iso4217:USD",
            "amount" to "1",
            "account" to freshAccount,
            "type" to "SWIFT",
          ),
          exchange = true,
        )
      }
    assert(ex.message!!.contains("Provided 'account' is not allowed")) {
      "Expected destination policy error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 withdraw rejects account outside destination policy`() {
    val freshAccount = KeyPair.random().accountId
    val ex =
      assertThrows<SepException> {
        sep6Client.withdraw(
          mapOf(
            "asset_code" to "USDC",
            "account" to freshAccount,
            "amount" to "1",
            "type" to "bank_account",
          )
        )
      }
    assert(ex.message!!.contains("Provided 'account' is not allowed")) {
      "Expected destination policy error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 withdraw-exchange rejects account outside destination policy`() {
    val freshAccount = KeyPair.random().accountId
    val ex =
      assertThrows<SepException> {
        sep6Client.withdraw(
          mapOf(
            "source_asset" to "USDC",
            "destination_asset" to "iso4217:USD",
            "amount" to "1",
            "account" to freshAccount,
            "type" to "bank_account",
          ),
          exchange = true,
        )
      }
    assert(ex.message!!.contains("Provided 'account' is not allowed")) {
      "Expected destination policy error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 deposit rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.deposit(
        mapOf(
          "asset_code" to "USDC",
          "account" to clientWalletAccount,
          "amount" to "1",
          "type" to "SWIFT",
        )
      )
    }
  }

  @Test
  fun `test sep6 withdraw rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.withdraw(
        mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")
      )
    }
  }

  @Test
  fun `test sep6 deposit rejects request without asset_code`() {
    val ex =
      assertThrows<SepException> {
        sep6Client.deposit(
          mapOf("account" to clientWalletAccount, "amount" to "1", "type" to "SWIFT")
        )
      }
    assert(ex.message!!.contains("asset_code")) {
      "Expected a missing 'asset_code' parameter error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 withdraw rejects request without asset_code`() {
    val ex =
      assertThrows<SepException> {
        sep6Client.withdraw(mapOf("type" to "bank_account", "amount" to "1"))
      }
    assert(ex.message!!.contains("asset_code")) {
      "Expected a missing 'asset_code' parameter error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 deposit rejects unsupported asset_code`() {
    val ex =
      assertThrows<SepException> {
        sep6Client.deposit(
          mapOf(
            "asset_code" to "DOES_NOT_EXIST",
            "account" to clientWalletAccount,
            "amount" to "1",
            "type" to "SWIFT",
          )
        )
      }
    assert(ex.message!!.contains("invalid operation for asset")) {
      "Expected an unsupported-asset error but got: ${ex.message}"
    }
  }

  @Test
  fun `test sep6 withdraw rejects unsupported asset_code`() {
    val ex =
      assertThrows<SepException> {
        sep6Client.withdraw(
          mapOf("asset_code" to "DOES_NOT_EXIST", "type" to "bank_account", "amount" to "1")
        )
      }
    assert(ex.message!!.contains("invalid operation for asset")) {
      "Expected an unsupported-asset error but got: ${ex.message}"
    }
  }

  private fun postQuote(
    sellAsset: String,
    sellAmount: String,
    buyAsset: String,
    sellDeliveryMethod: String? = null,
    buyDeliveryMethod: String? = null,
  ): String {
    return sep38Client
      .postQuote(
        sellAsset,
        sellAmount,
        buyAsset,
        Sep38Context.SEP6,
        sellDeliveryMethod = sellDeliveryMethod,
        buyDeliveryMethod = buyDeliveryMethod,
      )
      .id
  }

  /**
   * Moves a SEP-6 transaction into `pending_transaction_info_update` through the deprecated
   * Platform API `PATCH /transactions` -- the only entry path into that status for SEP-6. The
   * transaction just created by [Sep6Client.withdraw]/[Sep6Client.deposit] may still be
   * concurrently touched by an async event/observer, racing this PATCH into the same
   * OptimisticLockingFailureException `TransactionService` throws as "Transaction was modified by
   * another request. Please re-read the transaction state and retry if appropriate." -- so retry on
   * that exact message, as `Sep31Tests.kt`'s `requestInfoUpdate` does.
   */
  private fun requestSep6InfoUpdate(
    txId: String,
    fieldNames: List<String>,
    message: String? = null,
  ) {
    val request =
      PatchTransactionsRequest.builder()
        .records(
          listOf(
            PatchTransactionRequest(
              builder()
                .id(txId)
                .status(PENDING_TRANSACTION_INFO_UPDATE)
                .requiredInfoUpdates(fieldNames)
                .requiredInfoMessage(message)
                .build()
            )
          )
        )
        .build()

    var attempt = 0
    while (true) {
      try {
        platformApiClient.patchTransaction(request)
        return
      } catch (ex: SepException) {
        attempt++
        if (attempt >= 5 || ex.message?.contains("modified by another request") != true) {
          throw ex
        }
        Thread.sleep(500)
      }
    }
  }

  @Test
  fun `test sep6 PATCH transaction supplies the requested fields`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!

    requestSep6InfoUpdate(txId, listOf("dest", "dest_extra"))

    val patchResponse =
      client.patchTransaction(
        txId,
        """{"transaction": {"dest": "12345678901234", "dest_extra": "021000021"}}""",
      )
    Assertions.assertEquals(txId, patchResponse.transaction.id)
    Assertions.assertEquals("pending_anchor", patchResponse.transaction.status)

    // The reference server asynchronously moves a pending_anchor transaction with no KYC on to
    // another status right after this PATCH (Sep6EventProcessor.kt), so the exact post-PATCH
    // status can't be pinned here -- only that the required-info fields are gone and the
    // transaction has left pending_transaction_info_update.
    val rawTxn = getTransactionRaw(client, txId).getAsJsonObject("transaction")
    Assertions.assertFalse(rawTxn.has("required_info_updates"))
    Assertions.assertFalse(rawTxn.has("required_info_message"))
    Assertions.assertNotEquals("pending_transaction_info_update", rawTxn.get("status").asString)

    val platformTxn = platformApiClient.getTransactionByRpc(txId)
    Assertions.assertEquals(
      mapOf("dest" to "12345678901234", "dest_extra" to "021000021"),
      platformTxn.fields,
    )
  }

  @Test
  fun `test sep6 PATCH transaction keeps earlier fields across rounds`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!

    // Round 1: only "dest" is requested and supplied.
    requestSep6InfoUpdate(txId, listOf("dest"))
    client.patchTransaction(txId, """{"transaction": {"dest": "111"}}""")

    // Round 2: the anchor asks again, this time for "dest" (a new value) and "dest_extra".
    requestSep6InfoUpdate(txId, listOf("dest", "dest_extra"))
    client.patchTransaction(
      txId,
      """{"transaction": {"dest": "222", "dest_extra": "021000021"}}""",
    )

    val platformTxn = platformApiClient.getTransactionByRpc(txId)
    Assertions.assertEquals(mapOf("dest" to "222", "dest_extra" to "021000021"), platformTxn.fields)
  }

  /**
   * A 400 body carries `{"error": "..."}`; [SepClient.handleResponse] preserves it raw rather than
   * parsing it (see its comment), so tests that need the exact message extract it themselves.
   */
  private fun errorMessage(ex: SepException): String =
    JsonParser.parseString(ex.message).asJsonObject.get("error").asString

  @Test
  fun `test sep6 PATCH transaction rejects an unknown id`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val ex =
      assertThrows<SepNotFoundException> {
        client.patchTransaction(UUID.randomUUID().toString(), """{"transaction": {"dest": "1"}}""")
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 PATCH transaction rejects another account's transaction`() {
    val ownerKeyPair = SigningKeyPair(KeyPair.random())
    val ownerClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithoutMemo(ownerKeyPair))
    val txId =
      ownerClient
        .withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1"))
        .id!!
    requestSep6InfoUpdate(txId, listOf("dest"))

    val otherKeyPair = SigningKeyPair(KeyPair.random())
    val otherClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithoutMemo(otherKeyPair))

    val ex =
      assertThrows<SepNotFoundException> {
        otherClient.patchTransaction(txId, """{"transaction": {"dest": "1"}}""")
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 PATCH transaction rejects the same account under another memo`() {
    val sharedKeyPair = SigningKeyPair(KeyPair.random())
    val memoAClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithMemo(sharedKeyPair, 111UL))
    val memoBClient =
      Sep6Client(toml.getString("TRANSFER_SERVER"), authenticateWithMemo(sharedKeyPair, 222UL))

    val txId =
      memoAClient
        .withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1"))
        .id!!
    requestSep6InfoUpdate(txId, listOf("dest"))

    val ex =
      assertThrows<SepNotFoundException> {
        memoBClient.patchTransaction(txId, """{"transaction": {"dest": "1"}}""")
      }
    Assertions.assertEquals("transaction not found", ex.message)
  }

  @Test
  fun `test sep6 PATCH transaction rejects a transaction not awaiting an update`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    // Never moved into pending_transaction_info_update.

    val ex =
      assertThrows<SepValidationException> {
        client.patchTransaction(txId, """{"transaction": {"dest": "1"}}""")
      }
    Assertions.assertEquals("transaction (id=$txId) does not need update", errorMessage(ex))
  }

  @Test
  fun `test sep6 PATCH transaction rejects an empty transaction object`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    requestSep6InfoUpdate(txId, listOf("dest"))

    val ex =
      assertThrows<SepValidationException> {
        client.patchTransaction(txId, """{"transaction": {}}""")
      }
    Assertions.assertEquals("transaction must be specified", errorMessage(ex))
  }

  @Test
  fun `test sep6 PATCH transaction rejects an unexpected field and changes nothing`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    requestSep6InfoUpdate(txId, listOf("dest"))

    val before = platformApiClient.getTransactionByRpc(txId)

    val ex =
      assertThrows<SepValidationException> {
        client.patchTransaction(txId, """{"transaction": {"unexpected": "value"}}""")
      }
    Assertions.assertEquals("[unexpected] is not a expected field", errorMessage(ex))

    val after = platformApiClient.getTransactionByRpc(txId)
    Assertions.assertEquals(before.status, after.status)
    Assertions.assertEquals(before.requiredInfoUpdates, after.requiredInfoUpdates)
    Assertions.assertEquals(before.requiredInfoMessage, after.requiredInfoMessage)
    Assertions.assertNull(after.fields)
  }

  @Test
  fun `test sep6 PATCH transaction rejects a null field value`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    requestSep6InfoUpdate(txId, listOf("dest"))

    val ex =
      assertThrows<SepValidationException> {
        client.patchTransaction(txId, """{"transaction": {"dest": null}}""")
      }
    Assertions.assertEquals("[dest] must not be null", errorMessage(ex))
  }

  @Test
  fun `test sep6 PATCH transaction rejects a missing requested field`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!
    requestSep6InfoUpdate(txId, listOf("dest", "dest_extra"))

    val ex =
      assertThrows<SepValidationException> {
        client.patchTransaction(txId, """{"transaction": {"dest": "1"}}""")
      }
    Assertions.assertEquals("[dest_extra] is required", errorMessage(ex))
  }

  @Test
  fun `test sep6 PATCH transaction rejects a request without a JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.patchTransaction(
        UUID.randomUUID().toString(),
        """{"transaction": {"dest": "1"}}"""
      )
    }
  }

  @Test
  fun `test platform PATCH refuses SEP-6 info update with nothing requested`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!

    val before = getTransactionRaw(client, txId).getAsJsonObject("transaction")

    val ex = assertThrows<SepException> { requestSep6InfoUpdate(txId, emptyList()) }
    Assertions.assertEquals(
      "required_info_updates must not be empty when status is pending_transaction_info_update",
      errorMessage(ex),
    )

    val after = getTransactionRaw(client, txId).getAsJsonObject("transaction")
    Assertions.assertEquals(before.get("status").asString, after.get("status").asString)
  }

  @Test
  fun `test platform PATCH moves SEP-6 to info update and exposes what was requested`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val txId =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1")).id!!

    requestSep6InfoUpdate(txId, listOf("dest", "dest_extra"), "please update your destination")

    val rawTxn = getTransactionRaw(client, txId).getAsJsonObject("transaction")
    Assertions.assertEquals("pending_transaction_info_update", rawTxn.get("status").asString)
    Assertions.assertEquals(
      setOf("dest", "dest_extra"),
      rawTxn.getAsJsonObject("required_info_updates").keySet(),
    )

    val platformTxn = platformApiClient.getTransactionByRpc(txId)
    Assertions.assertEquals("please update your destination", platformTxn.requiredInfoMessage)
    Assertions.assertEquals(listOf("dest", "dest_extra"), platformTxn.requiredInfoUpdates)
  }

  @Test
  fun `test sep6 withdraw stores the refund memo sent under the spec names`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val response =
      client.withdraw(
        mapOf(
          "asset_code" to "USDC",
          "type" to "bank_account",
          "amount" to "1",
          "refund_memo" to "spec-name-memo",
          "refund_memo_type" to "text",
        )
      )

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertEquals("spec-name-memo", txn.refundMemo)
    Assertions.assertEquals("text", txn.refundMemoType)
  }

  @Test
  fun `test sep6 withdraw without a refund memo stores none`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val response =
      client.withdraw(mapOf("asset_code" to "USDC", "type" to "bank_account", "amount" to "1"))

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertNull(txn.refundMemo)
    Assertions.assertNull(txn.refundMemoType)
  }

  @Test
  fun `test sep6 withdraw stores the refund memo sent under the deprecated camelCase alias`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val response =
      client.withdraw(
        mapOf(
          "asset_code" to "USDC",
          "type" to "bank_account",
          "amount" to "1",
          "refundMemo" to "alias-memo",
          "refundMemoType" to "text",
        )
      )

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertEquals("alias-memo", txn.refundMemo)
    Assertions.assertEquals("text", txn.refundMemoType)
  }

  @Test
  fun `test sep6 withdraw prefers the spec names over the alias when both are sent`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val response =
      client.withdraw(
        mapOf(
          "asset_code" to "USDC",
          "type" to "bank_account",
          "amount" to "1",
          "refund_memo" to "canonical-memo",
          "refund_memo_type" to "text",
          "refundMemo" to "alias-memo",
          "refundMemoType" to "id",
        )
      )

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertEquals("canonical-memo", txn.refundMemo)
    Assertions.assertEquals("text", txn.refundMemoType)
  }

  @Test
  fun `test sep6 withdraw resolves a mixed spec-name and alias refund memo pair`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)

    val response =
      client.withdraw(
        mapOf(
          "asset_code" to "USDC",
          "type" to "bank_account",
          "amount" to "1",
          "refund_memo" to "mixed-memo",
          "refundMemoType" to "text",
        )
      )

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertEquals("mixed-memo", txn.refundMemo)
    Assertions.assertEquals("text", txn.refundMemoType)
  }

  @Test
  fun `test sep6 withdraw rejects a malformed refund memo`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(
          mapOf(
            "asset_code" to "USDC",
            "type" to "bank_account",
            "amount" to "1",
            "refund_memo" to "abc",
            "refund_memo_type" to "id",
          )
        )
      }
    val error = JsonParser.parseString(ex.message).asJsonObject.get("error").asString
    Assertions.assertEquals("Invalid memo abc of type: MEMO_ID", error)
  }

  @Test
  fun `test sep6 withdraw rejects a malformed refund memo sent under the alias`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(
          mapOf(
            "asset_code" to "USDC",
            "type" to "bank_account",
            "amount" to "1",
            "refundMemo" to "some text",
          )
        )
      }
    val error = JsonParser.parseString(ex.message).asJsonObject.get("error").asString
    Assertions.assertEquals(
      "refund_memo and refund_memo_type must both be specified or both be omitted",
      error,
    )
  }

  @Test
  fun `test sep6 withdraw-exchange stores the refund memo it is sent`() {
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "1",
        "type" to "bank_account",
        "refund_memo" to "exchange-memo",
        "refund_memo_type" to "text",
      )

    val response = sep6Client.withdraw(request, exchange = true)

    val txn = platformApiClient.getTransactionByRpc(response.id!!)
    Assertions.assertEquals("exchange-memo", txn.refundMemo)
    Assertions.assertEquals("text", txn.refundMemoType)
  }

  @Test
  fun `test sep6 deposit and deposit-exchange store the location_id they are sent`() {
    val deposit =
      sep6Client.deposit(
        mapOf(
          "asset_code" to "USDC",
          "account" to clientWalletAccount,
          "amount" to "1",
          "type" to "SWIFT",
          "location_id" to "store-40",
        )
      )
    val exchange =
      sep6Client.deposit(
        mapOf(
          "destination_asset" to "USDC",
          "source_asset" to "iso4217:USD",
          "amount" to "1",
          "account" to clientWalletAccount,
          "type" to "SWIFT",
          "location_id" to "store-41",
        ),
        exchange = true,
      )

    Assertions.assertEquals(
      "store-40",
      platformApiClient.getTransactionByRpc(deposit.id!!).locationId,
    )
    Assertions.assertEquals(
      "store-41",
      platformApiClient.getTransactionByRpc(exchange.id!!).locationId,
    )
  }

  @Test
  fun `test sep6 withdraw and withdraw-exchange store the location_id they are sent`() {
    val withdraw =
      sep6Client.withdraw(
        mapOf(
          "asset_code" to "USDC",
          "type" to "bank_account",
          "amount" to "1",
          "location_id" to "store-42",
        )
      )
    val exchange =
      sep6Client.withdraw(
        mapOf(
          "destination_asset" to "iso4217:USD",
          "source_asset" to "USDC",
          "amount" to "1",
          "type" to "bank_account",
          "location_id" to "store-43",
        ),
        exchange = true,
      )

    Assertions.assertEquals(
      "store-42",
      platformApiClient.getTransactionByRpc(withdraw.id!!).locationId,
    )
    Assertions.assertEquals(
      "store-43",
      platformApiClient.getTransactionByRpc(exchange.id!!).locationId,
    )
  }

  @Test
  fun `test sep6 withdraw-exchange rejects a malformed refund memo`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(
          mapOf(
            "destination_asset" to "iso4217:USD",
            "source_asset" to "USDC",
            "amount" to "1",
            "type" to "bank_account",
            "refund_memo" to "abc",
            "refund_memo_type" to "foo",
          ),
          exchange = true,
        )
      }
    val error = JsonParser.parseString(ex.message).asJsonObject.get("error").asString
    Assertions.assertEquals("Invalid memo type: foo", error)
  }

  // --- SEP-6 coverage audit (ANCHOR-1296): closes audit assertions #10, #11, #12, #16, #17 plus
  // the exchange-endpoint entry-condition gap PR #2017 deferred. See
  // .specs/features/sep6-coverage/spec.md.

  @Test
  fun `test sep6 GET transaction returns a schema-complete deposit record`() {
    val fixture = createAccountWithDepositAndWithdrawal()

    val raw = getTransactionRaw(fixture.client, fixture.depositId)
    Assertions.assertEquals(setOf("transaction"), raw.keySet()) {
      "expected the /transaction response's only top-level key to be 'transaction', got ${raw.keySet()}"
    }

    val txn = raw.getAsJsonObject("transaction")
    assertValidSep6TransactionSchema(txn, "to")
    Assertions.assertEquals("deposit", txn.get("kind").asString)
    Assertions.assertEquals(fixture.depositId, txn.get("id").asString)
  }

  @Test
  fun `test sep6 GET transaction returns a schema-complete withdrawal record`() {
    val fixture = createAccountWithDepositAndWithdrawal()

    val raw = getTransactionRaw(fixture.client, fixture.withdrawId)
    Assertions.assertEquals(setOf("transaction"), raw.keySet()) {
      "expected the /transaction response's only top-level key to be 'transaction', got ${raw.keySet()}"
    }

    val txn = raw.getAsJsonObject("transaction")
    assertValidSep6TransactionSchema(txn, "from")
    Assertions.assertEquals("withdrawal", txn.get("kind").asString)
    Assertions.assertEquals(fixture.withdrawId, txn.get("id").asString)
  }

  @Test
  fun `test sep6 TOML TRANSFER_SERVER is a well-formed URL`() {
    val transferServer: String? = toml.getString("TRANSFER_SERVER")
    Assertions.assertNotNull(transferServer) {
      "expected the TOML to contain a TRANSFER_SERVER value"
    }

    val url =
      assertDoesNotThrow({
        "expected TRANSFER_SERVER ($transferServer) to parse as an absolute URL"
      }) {
        transferServer!!.toHttpUrl()
      }

    val isLocalHttp = url.scheme == "http" && url.host in setOf("localhost", "host.docker.internal")
    Assertions.assertTrue(url.scheme == "https" || isLocalHttp) {
      "expected TRANSFER_SERVER's scheme to be https, or http only when the host is localhost or" +
        " host.docker.internal, got ${url.scheme}://${url.host}"
    }

    Assertions.assertFalse(transferServer!!.endsWith("/")) {
      "expected TRANSFER_SERVER ($transferServer) to not end with '/'"
    }
  }

  @Test
  fun `test sep6 TOML TRANSFER_SERVER serves the SEP-6 info endpoint`() {
    val transferServer: String = toml.getString("TRANSFER_SERVER")

    // Any non-200 response already throws inside SepClient.handleResponse, so successfully
    // reaching and parsing the body below is itself the assertion that GET /info responded 200.
    val rawJson = sep6Client.httpGet("$transferServer/info")!!
    val info = JsonParser.parseString(rawJson).asJsonObject

    Assertions.assertTrue(info.has("deposit")) {
      "expected TRANSFER_SERVER's /info response to contain a 'deposit' key, got $info"
    }
    Assertions.assertTrue(info.has("withdraw")) {
      "expected TRANSFER_SERVER's /info response to contain a 'withdraw' key, got $info"
    }
  }

  @Test
  fun `test sep6 info deposit fields are exactly the type field listing the funding methods`() {
    val info = getInfoRaw()

    for (operation in listOf("deposit", "deposit-exchange")) {
      val assets = info.getAsJsonObject(operation)
      Assertions.assertTrue(assets.size() > 0) {
        "expected '$operation' to list at least one asset in /info"
      }
      assets.entrySet().forEach { (assetCode, assetJson) ->
        val asset = assetJson.asJsonObject
        val fields = asset.getAsJsonObject("fields")
        Assertions.assertEquals(setOf("type"), fields.keySet()) {
          "expected '$operation.$assetCode.fields' to have exactly the key 'type', got ${fields.keySet()}"
        }

        val fundingMethods = asset.getAsJsonArray("funding_methods").map { it.asString }
        val choices = fields.getAsJsonObject("type").getAsJsonArray("choices").map { it.asString }
        Assertions.assertEquals(fundingMethods, choices) {
          "expected '$operation.$assetCode.fields.type.choices' ($choices) to equal" +
            " 'funding_methods' ($fundingMethods), element-for-element, in order"
        }
      }
    }
  }

  @Test
  fun `test sep6 info fields entries carry only description, optional and choices`() {
    val info = getInfoRaw()

    for (operation in listOf("deposit", "deposit-exchange")) {
      val assets = info.getAsJsonObject(operation)
      Assertions.assertTrue(assets.size() > 0) {
        "expected '$operation' to list at least one asset in /info"
      }
      assets.entrySet().forEach { (assetCode, assetJson) ->
        val fields = assetJson.asJsonObject.getAsJsonObject("fields")
        fields.entrySet().forEach { (fieldName, fieldJson) ->
          val field = fieldJson.asJsonObject
          val description = field.get("description")
          Assertions.assertTrue(
            description != null &&
              description.isJsonPrimitive &&
              description.asJsonPrimitive.isString &&
              description.asString.isNotEmpty()
          ) {
            "expected '$operation.$assetCode.fields.$fieldName.description' to be a non-empty" +
              " string, got $description"
          }
          val unknown = field.keySet() - setOf("description", "optional", "choices")
          Assertions.assertTrue(unknown.isEmpty()) {
            "unexpected key(s) $unknown in '$operation.$assetCode.fields.$fieldName': $field"
          }
        }
      }
    }
  }

  @Test
  fun `test sep6 info withdraw types are exactly the funding methods with empty fields`() {
    val info = getInfoRaw()

    for (operation in listOf("withdraw", "withdraw-exchange")) {
      val assets = info.getAsJsonObject(operation)
      Assertions.assertTrue(assets.size() > 0) {
        "expected '$operation' to list at least one asset in /info"
      }
      assets.entrySet().forEach { (assetCode, assetJson) ->
        val asset = assetJson.asJsonObject
        val fundingMethods = asset.getAsJsonArray("funding_methods").map { it.asString }.toSet()
        val types = asset.getAsJsonObject("types")
        Assertions.assertEquals(fundingMethods, types.keySet()) {
          "expected '$operation.$assetCode.types' key set (${types.keySet()}) to equal" +
            " 'funding_methods' ($fundingMethods)"
        }
        types.entrySet().forEach { (method, typeJson) ->
          val fields = typeJson.asJsonObject.getAsJsonObject("fields")
          Assertions.assertEquals(0, fields.size()) {
            "expected '$operation.$assetCode.types.$method.fields' to be empty, got $fields"
          }
        }
      }
    }
  }

  @Test
  fun `test sep6 info omits assets with SEP-6 disabled`() {
    val info = getInfoRaw()

    for (operation in listOf("deposit", "deposit-exchange", "withdraw", "withdraw-exchange")) {
      val assets = info.getAsJsonObject(operation)
      Assertions.assertTrue(assets.size() > 0) {
        "expected '$operation' to list at least one asset in /info"
      }
      Assertions.assertFalse(assets.has("JPYC")) {
        "expected 'JPYC' (sep6.enabled: false) to be absent from '$operation', got ${assets.keySet()}"
      }
    }
  }

  /** Known-good `/deposit-exchange` request, reused by the JWT test and the per-parameter tests. */
  private fun depositExchangeRequest(): Map<String, String> =
    mapOf(
      "destination_asset" to "USDC",
      "source_asset" to "iso4217:USD",
      "amount" to "1",
      "account" to clientWalletAccount,
      "type" to "SWIFT",
    )

  /**
   * Known-good `/withdraw-exchange` request, reused by the JWT test and the per-parameter tests.
   */
  private fun withdrawExchangeRequest(): Map<String, String> =
    mapOf(
      "destination_asset" to "iso4217:USD",
      "source_asset" to "USDC",
      "amount" to "1",
      "type" to "bank_account",
    )

  @Test
  fun `test sep6 deposit-exchange rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.deposit(depositExchangeRequest(), exchange = true)
    }
  }

  @Test
  fun `test sep6 withdraw-exchange rejects request without JWT`() {
    val noAuthClient = Sep6Client(toml.getString("TRANSFER_SERVER"), null)
    assertThrows<SepNotAuthorizedException> {
      noAuthClient.withdraw(withdrawExchangeRequest(), exchange = true)
    }
  }

  /**
   * Asserts a `SepValidationException`'s raw body's `error` field equals exactly `The "<paramName>"
   * parameter is missing.` -- parsed from the JSON body, not a `contains` match.
   */
  private fun assertMissingParameterError(ex: SepValidationException, paramName: String) {
    val body = JsonParser.parseString(ex.message).asJsonObject
    Assertions.assertEquals("The \"$paramName\" parameter is missing.", body.get("error").asString)
  }

  @Test
  fun `test sep6 deposit-exchange rejects request without destination_asset`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.deposit(depositExchangeRequest() - "destination_asset", exchange = true)
      }
    assertMissingParameterError(ex, "destination_asset")
  }

  @Test
  fun `test sep6 deposit-exchange rejects request without source_asset`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.deposit(depositExchangeRequest() - "source_asset", exchange = true)
      }
    assertMissingParameterError(ex, "source_asset")
  }

  @Test
  fun `test sep6 deposit-exchange rejects request without amount`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.deposit(depositExchangeRequest() - "amount", exchange = true)
      }
    assertMissingParameterError(ex, "amount")
  }

  @Test
  fun `test sep6 withdraw-exchange rejects request without source_asset`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(withdrawExchangeRequest() - "source_asset", exchange = true)
      }
    assertMissingParameterError(ex, "source_asset")
  }

  @Test
  fun `test sep6 withdraw-exchange rejects request without destination_asset`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(withdrawExchangeRequest() - "destination_asset", exchange = true)
      }
    assertMissingParameterError(ex, "destination_asset")
  }

  @Test
  fun `test sep6 withdraw-exchange rejects request without amount`() {
    val ex =
      assertThrows<SepValidationException> {
        sep6Client.withdraw(withdrawExchangeRequest() - "amount", exchange = true)
      }
    assertMissingParameterError(ex, "amount")
  }

  /**
   * Asserts a quote-backed SEP-6 exchange's raw transaction record agrees with the SEP-38 quote and
   * satisfies the SEP-6 Amount Formula -- computed here from the quote's own fields, never read
   * back from [txn]'s stored copy (audit Step 4's exact complaint: today's tests only compare
   * against a hardcoded/stored value). Every comparison is numeric ([BigDecimal.compareTo]/
   * subtraction), never string equality, since the transaction's amount strings and the quote's
   * amount strings are independently formatted and can differ in scale/trailing zeros.
   */
  private fun assertAmountsAgreeWithQuote(txn: JsonObject, quote: Sep38QuoteResponse) {
    val amountInAsset = txn.get("amount_in_asset").asString
    val amountOutAsset = txn.get("amount_out_asset").asString
    val feeDetails = txn.getAsJsonObject("fee_details")
    val feeAsset = feeDetails.get("asset").asString
    val amountOutString = txn.get("amount_out").asString
    val amountIn = BigDecimal(txn.get("amount_in").asString)
    val amountOut = BigDecimal(amountOutString)
    val feeTotal = BigDecimal(feeDetails.get("total").asString)

    Assertions.assertEquals(0, amountIn.compareTo(BigDecimal(quote.sellAmount))) {
      "expected amount_in ($amountIn) to equal the quote's sell_amount (${quote.sellAmount}) numerically"
    }
    Assertions.assertEquals(quote.sellAsset, amountInAsset) {
      "expected amount_in_asset ($amountInAsset) to equal the quote's sell_asset (${quote.sellAsset})"
    }
    Assertions.assertEquals(0, amountOut.compareTo(BigDecimal(quote.buyAmount))) {
      "expected amount_out ($amountOut) to equal the quote's buy_amount (${quote.buyAmount}) numerically"
    }
    Assertions.assertEquals(quote.buyAsset, amountOutAsset) {
      "expected amount_out_asset ($amountOutAsset) to equal the quote's buy_asset (${quote.buyAsset})"
    }
    Assertions.assertEquals(0, feeTotal.compareTo(BigDecimal(quote.fee.total))) {
      "expected fee_details.total ($feeTotal) to equal the quote's fee.total (${quote.fee.total}) numerically"
    }
    Assertions.assertEquals(quote.fee.asset, feeAsset) {
      "expected fee_details.asset ($feeAsset) to equal the quote's fee.asset (${quote.fee.asset})"
    }

    // Precondition (spec.md edge case): the formula below is only valid in sell-asset units. If
    // the reference server ever quotes the fee in the buy asset, fail loudly here instead of
    // computing the formula in mixed units.
    Assertions.assertEquals(amountInAsset, feeAsset) {
      "Amount Formula precondition failed: fee_details.asset ($feeAsset) must equal" +
        " amount_in_asset ($amountInAsset) to compute the formula in sell-asset units"
    }

    val price = BigDecimal(quote.price)
    val computedAmountOut = amountIn.subtract(feeTotal).divide(price, 10, RoundingMode.HALF_UP)
    val scale = amountOutString.substringAfter('.', "").length
    val tolerance = BigDecimal.ONE.movePointLeft(scale)
    val diff = computedAmountOut.subtract(amountOut).abs()
    Assertions.assertTrue(diff < tolerance) {
      "expected abs((amount_in - fee_details.total) / price - amount_out) ($diff) to be less" +
        " than one unit in amount_out's last decimal place ($tolerance); amount_in=$amountIn," +
        " fee_details.total=$feeTotal, price=$price, amount_out=$amountOut"
    }
  }

  @Test
  fun `test sep6 deposit-exchange with quote satisfies the amount formula`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val quoteClient = Sep38Client(toml.getString("ANCHOR_QUOTE_SERVER"), jwt)

    val quoteId =
      quoteClient
        .postQuote(
          "iso4217:USD",
          "10",
          "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          Sep38Context.SEP6,
        )
        .id
    val request =
      mapOf(
        "destination_asset" to "USDC",
        "source_asset" to "iso4217:USD",
        "amount" to "10",
        "account" to keyPair.address,
        "type" to "SWIFT",
        "quote_id" to quoteId,
      )

    val response = client.deposit(request, exchange = true)
    val txn = getTransactionRaw(client, response.id!!).getAsJsonObject("transaction")
    val quote = quoteClient.getQuote(quoteId)

    assertAmountsAgreeWithQuote(txn, quote)
  }

  @Test
  fun `test sep6 withdraw-exchange with quote satisfies the amount formula`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    val quoteClient = Sep38Client(toml.getString("ANCHOR_QUOTE_SERVER"), jwt)

    val quoteId =
      quoteClient
        .postQuote(
          "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          "10",
          "iso4217:USD",
          Sep38Context.SEP6,
        )
        .id
    val request =
      mapOf(
        "destination_asset" to "iso4217:USD",
        "source_asset" to "USDC",
        "amount" to "10",
        "type" to "bank_account",
        "quote_id" to quoteId,
      )

    val response = client.withdraw(request, exchange = true)
    val txn = getTransactionRaw(client, response.id!!).getAsJsonObject("transaction")
    val quote = quoteClient.getQuote(quoteId)

    assertAmountsAgreeWithQuote(txn, quote)
  }

  /**
   * Sends a JSON-RPC batch to the Platform API and asserts it succeeded -- HTTP success AND no
   * individual batch item carrying an `error` (a failed item still returns HTTP 200, so both must
   * be checked to catch a silently-failed step; the resource-handling gap Copilot flagged on
   *
   * #2025). [json] is a JSON array of RPC request objects with `%TX_ID%` standing in for [txId].
   */
  private fun sendRpcBatch(json: String, txId: String) {
    val rpcRequestListType = object : TypeToken<List<RpcRequest>>() {}.type
    val rpcRequests: List<RpcRequest> =
      gson.fromJson(json.replace("%TX_ID%", txId), rpcRequestListType)

    platformApiClient.sendRpcRequest(rpcRequests).use { response ->
      Assertions.assertTrue(response.isSuccessful) {
        "expected the RPC batch call to succeed, got HTTP ${response.code}"
      }
      val body = response.body!!.string()
      val rpcResponseListType = object : TypeToken<List<RpcResponse>>() {}.type
      val rpcResponses: List<RpcResponse> = gson.fromJson(body, rpcResponseListType)
      rpcResponses.forEachIndexed { index, rpcResponse ->
        Assertions.assertNull(rpcResponse.error) {
          "expected no error in RPC batch response item $index, got ${rpcResponse.error}: $body"
        }
      }
    }
  }

  /**
   * Creates a fresh-keypair deposit and drives it to `on_hold` via RPC: `request_offchain_funds`
   * (incomplete -> pending_user_transfer_start), then `notify_transaction_on_hold`
   * (pending_user_transfer_start -> on_hold) -- the #2025 CI-proven fixture with
   * `notify_transaction_on_hold` inserted between its two steps.
   *
   * The deposit is registered for `skip-auto-advance` first: `Sep6EventProcessor` reacts to the
   * `pending_user_transfer_start` status event by calling `notify_offchain_funds_received` itself,
   * and when that call lands after this fixture's own `notify_transaction_on_hold` the deposit
   * reads `pending_anchor` instead of `on_hold`. The registration can only happen once the deposit
   * id exists, so a reaction to the creation event that already started may still finish; that one
   * moves the deposit to `pending_customer_info_update`, a valid source for
   * `request_offchain_funds`.
   */
  private fun createOnHoldDeposit(): Pair<Sep6Client, String> {
    val (client, ids) = createAccountWithDeposits(1)
    val depositId = ids[0]
    runBlocking { anchorReferenceServerClient.skipSep6AutoAdvance(depositId) }
    sendRpcBatch(onHoldRpcBatchRequests, depositId)
    return client to depositId
  }

  @Test
  fun `test sep6 GET transaction reports on_hold`() {
    val (client, depositId) = createOnHoldDeposit()

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("on_hold", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  @Test
  fun `test sep6 on_hold deposit resumes to pending_anchor when funds are received`() {
    val (client, depositId) = createOnHoldDeposit()
    sendRpcBatch(offchainFundsReceivedRpcRequest, depositId)

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("pending_anchor", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  @Test
  fun `test sep6 GET transaction reports pending_customer_info_update for a NEEDS_INFO customer`() {
    val keyPair = SigningKeyPair(KeyPair.random())
    val jwt = authenticateWithoutMemo(keyPair)
    val client = Sep6Client(toml.getString("TRANSFER_SERVER"), jwt)
    // Its own Sep12Client/customer -- never the shared sep6Client's wallet customer. Cross-test
    // customer updates caused real optimistic-locking flakiness in this codebase before (#2022).
    val freshSep12Client = Sep12Client(toml.getString("KYC_SERVER"), jwt)

    val customer =
      freshSep12Client.putCustomer(
        Sep12PutCustomerRequest.builder().account(keyPair.address).build()
      )!!
    val depositId =
      client.deposit(mapOf("asset_code" to "USDC", "amount" to "1", "type" to "SWIFT")).id!!

    sendRpcBatch(
      notifyCustomerInfoUpdatedRpcRequest.replace("%CUSTOMER_ID%", customer.id),
      depositId
    )

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("pending_customer_info_update", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  /**
   * Sets a SEP-6 transaction directly to [status] via the deprecated Platform API PATCH
   * (`@Deprecated // ANCHOR-641`) -- the only writer of `required_info_message` /
   * `required_info_updates` for SEP-6 (`TransactionService.java:386-394`), and the only way to
   * reach `pending_transaction_info_update`, `too_small`, `too_large`, and `no_market`: no RPC or
   * business flow ever sets any of the four for SEP-6.
   */
  @Suppress("DEPRECATION")
  private fun patchStatus(
    txId: String,
    status: SepTransactionStatus,
    requiredInfoMessage: String? = null,
    requiredInfoUpdates: List<String>? = null,
  ) {
    val request =
      PatchTransactionsRequest.builder()
        .records(
          listOf(
            PatchTransactionRequest(
              PlatformTransactionData.builder()
                .id(txId)
                .status(status)
                .requiredInfoMessage(requiredInfoMessage)
                .requiredInfoUpdates(requiredInfoUpdates)
                .build()
            )
          )
        )
        .build()

    // The transaction may still be concurrently touched by an async event/observer, racing this
    // PATCH into the same OptimisticLockingFailureException Sep31Tests.kt's `requestInfoUpdate`
    // retries on -- same defensive pattern, applied here for the same deprecated PATCH API.
    var attempt = 0
    while (true) {
      try {
        platformApiClient.patchTransaction(request)
        return
      } catch (ex: SepException) {
        attempt++
        if (attempt >= 5 || ex.message?.contains("modified by another request") != true) {
          throw ex
        }
        Thread.sleep(500)
      }
    }
  }

  @Test
  fun `test sep6 GET transaction reports pending_transaction_info_update with its required info`() {
    val (client, ids) = createAccountWithDeposits(1)
    val depositId = ids[0]
    val requiredInfoMessage = "Please provide additional destination details"

    patchStatus(
      depositId,
      SepTransactionStatus.PENDING_TRANSACTION_INFO_UPDATE,
      requiredInfoMessage,
      listOf("dest", "dest_extra"),
    )

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("pending_transaction_info_update", txn.get("status").asString)
    Assertions.assertEquals(requiredInfoMessage, txn.get("required_info_message").asString)
    val requiredInfoUpdates = txn.getAsJsonObject("required_info_updates")
    Assertions.assertEquals(setOf("dest", "dest_extra"), requiredInfoUpdates.keySet())
    requiredInfoUpdates.entrySet().forEach { (fieldName, fieldJson) ->
      val description = fieldJson.asJsonObject.get("description")
      Assertions.assertTrue(
        description != null &&
          description.isJsonPrimitive &&
          description.asJsonPrimitive.isString &&
          description.asString.isNotEmpty()
      ) {
        "expected 'required_info_updates.$fieldName.description' to be a non-empty string, got $description"
      }
    }
    assertValidSep6TransactionSchema(txn, "to")
  }

  @Test
  fun `test sep6 GET transaction reports too_small`() {
    val (client, ids) = createAccountWithDeposits(1)
    val depositId = ids[0]

    patchStatus(depositId, SepTransactionStatus.TOO_SMALL)

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("too_small", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  @Test
  fun `test sep6 GET transaction reports too_large`() {
    val (client, ids) = createAccountWithDeposits(1)
    val depositId = ids[0]

    patchStatus(depositId, SepTransactionStatus.TOO_LARGE)

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("too_large", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  @Test
  fun `test sep6 GET transaction reports no_market`() {
    val (client, ids) = createAccountWithDeposits(1)
    val depositId = ids[0]

    patchStatus(depositId, SepTransactionStatus.NO_MARKET)

    val txn = getTransactionRaw(client, depositId).getAsJsonObject("transaction")
    Assertions.assertEquals("no_market", txn.get("status").asString)
    assertValidSep6TransactionSchema(txn, "to")
  }

  companion object {

    private val SEP6_EXTERNAL_TRANSACTION_ID_FLOW_ACTION_REQUESTS =
      """
      [
        {
          "id": "1",
          "method": "request_offchain_funds",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "test message 1",
            "amount_in": { "amount": "1", "asset": "iso4217:USD" },
            "amount_out": {
              "amount": "1",
              "asset": "stellar:USDC:${TestnetAccounts.CIRCLE_USDC_ISSUER}"
            },
            "fee_details": { "total": "0", "asset": "iso4217:USD" },
            "amount_expected": { "amount": "1" }
          }
        },
        {
          "id": "2",
          "method": "notify_offchain_funds_received",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "test message 2",
            "external_transaction_id": "%EXTERNAL_TRANSACTION_ID%",
            "amount_in": { "amount": "1" }
          }
        }
      ]
      """
        .trimIndent()

    /**
     * Reaches `on_hold` from a fresh `incomplete` deposit: `request_offchain_funds` moves it to
     * `pending_user_transfer_start`, then `notify_transaction_on_hold` moves it to `on_hold` --
     * the #2025 CI-proven `request_offchain_funds` -> `notify_offchain_funds_received` fixture with
     * `notify_transaction_on_hold` inserted between the two steps.
     */
    private val onHoldRpcBatchRequests =
      """
      [
        {
          "id": "1",
          "method": "request_offchain_funds",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "on_hold fixture: requesting offchain funds",
            "amount_in": { "amount": "1", "asset": "iso4217:USD" },
            "amount_out": {
              "amount": "1",
              "asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}"
            },
            "fee_details": { "total": "0", "asset": "iso4217:USD" },
            "amount_expected": { "amount": "1" }
          }
        },
        {
          "id": "2",
          "method": "notify_transaction_on_hold",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "on_hold fixture: placing on hold for additional checks"
          }
        }
      ]
      """
        .trimIndent()

    /** Resumes an `on_hold` deposit to `pending_anchor`. */
    private val offchainFundsReceivedRpcRequest =
      """
      [
        {
          "id": "3",
          "method": "notify_offchain_funds_received",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "on_hold fixture: offchain funds received",
            "funds_received_at": "2023-07-04T12:34:56Z",
            "external_transaction_id": "ext-on-hold-1",
            "amount_in": { "amount": "1" },
            "amount_out": { "amount": "1" },
            "fee_details": { "total": "0", "asset": "iso4217:USD" }
          }
        }
      ]
      """
        .trimIndent()

    /**
     * Moves an `incomplete` deposit to `pending_customer_info_update`. `%CUSTOMER_ID%` is filled in
     * by the caller with a customer id the reference server reports as `NEEDS_INFO`.
     */
    private val notifyCustomerInfoUpdatedRpcRequest =
      """
      [
        {
          "id": "1",
          "method": "notify_customer_info_updated",
          "jsonrpc": "2.0",
          "params": {
            "transaction_id": "%TX_ID%",
            "message": "NEEDS_INFO fixture: customer info updated",
            "customer_id": "%CUSTOMER_ID%",
            "customer_type": "sep6"
          }
        }
      ]
      """
        .trimIndent()

    private val expectedSep6Info =
      """
      {
        "deposit": {
          "native": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["SEPA", "SWIFT"],
            "fields": {
              "type": {
                "description": "type of deposit to make",
                "choices": ["SEPA", "SWIFT"],
                "optional": true
              }
            }
          },
          "USDC": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["SEPA", "SWIFT"],
            "fields": {
              "type": {
                "description": "type of deposit to make",
                "choices": ["SEPA", "SWIFT"],
                "optional": true
              }
            }
          }
        },
        "deposit-exchange": {
          "native": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["SEPA", "SWIFT"],
            "fields": {
              "type": {
                "description": "type of deposit to make",
                "choices": ["SEPA", "SWIFT"],
                "optional": true
              }
            }
          },
          "USDC": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["SEPA", "SWIFT"],
            "fields": {
              "type": {
                "description": "type of deposit to make",
                "choices": ["SEPA", "SWIFT"],
                "optional": true
              }
            }
          }
        },
        "withdraw": {
          "native": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["bank_account", "cash"],
            "types": { "cash": { "fields": {} }, "bank_account": { "fields": {} } }
          },
          "USDC": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["bank_account", "cash"],
            "types": { "cash": { "fields": {} }, "bank_account": { "fields": {} } }
          }
        },
        "withdraw-exchange": {
          "native": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["bank_account", "cash"],
            "types": { "cash": { "fields": {} }, "bank_account": { "fields": {} } }
          },
          "USDC": {
            "enabled": true,
            "authentication_required": true,
            "min_amount": 0,
            "max_amount": 10,
            "funding_methods": ["bank_account", "cash"],
            "types": { "cash": { "fields": {} }, "bank_account": { "fields": {} } }
          }
        },
        "fee": { "enabled": false, "description": "Fee endpoint is not supported." },
        "transactions": { "enabled": true, "authentication_required": true },
        "transaction": { "enabled": true, "authentication_required": true },
        "features": { "account_creation": false, "claimable_balances": false }
      }
      """
        .trimIndent()

    private val expectedSep6DepositResponse =
      """
    {
        "transaction": {
            "kind": "deposit",
            "to": "${TestnetAccounts.CLIENT_WALLET}"
        }
    }
  """
        .trimIndent()

    private val expectedSep6DepositExchangeResponse =
      """
      {
        "transaction": {
          "kind": "deposit-exchange",
          "status": "incomplete",
          "amount_in": "1",
          "amount_in_asset": "iso4217:USD",
          "amount_out": "0",
          "amount_out_asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          "fee_details": {
              "total": "0",
              "asset": "iso4217:USD"
          },
          "to": "${TestnetAccounts.CLIENT_WALLET}"
        }
      }
    """
        .trimIndent()

    private val expectedSep6DepositExchangeWithQuoteResponse =
      """
      {
        "transaction": {
          "kind": "deposit-exchange",
          "status": "incomplete",
          "amount_in": "10",
          "amount_in_asset": "iso4217:USD",
          "amount_out": "8.8235",
          "amount_out_asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          "fee_details": {
            "total": "1.00",
            "asset": "iso4217:USD"
          },
          "to": "${TestnetAccounts.CLIENT_WALLET}"
        }
      }
    """
        .trimIndent()

    private val expectedSep6WithdrawResponse =
      """
      {
          "transaction": {
              "kind": "withdrawal",
              "status": "incomplete",
              "from": "${TestnetAccounts.CLIENT_WALLET}"
          }
      }
    """
        .trimIndent()

    private val expectedSep6WithdrawExchangeResponse =
      """
      {
        "transaction": {
          "kind": "withdrawal-exchange",
          "status": "incomplete",
          "amount_in": "1",
          "amount_in_asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          "amount_out": "0",
          "amount_out_asset": "iso4217:USD",
          "fee_details": {
            "total": "0",
            "asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}"
          },
          "from": "${TestnetAccounts.CLIENT_WALLET}"
        }
      }
    """
        .trimIndent()

    private val expectedSep6WithdrawExchangeWithQuoteResponse =
      """
      {
        "transaction": {
          "kind": "withdrawal-exchange",
          "status": "incomplete",
          "amount_in": "10",
          "amount_in_asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}",
          "amount_out": "8.5714",
          "amount_out_asset": "iso4217:USD",
          "fee_details": {
            "total": "1.00",
            "asset": "stellar:USDC:${TestnetAccounts.USDC_ISSUER}"
          },
          "from": "${TestnetAccounts.CLIENT_WALLET}"
        }
      }
    """
        .trimIndent()
  }
}
