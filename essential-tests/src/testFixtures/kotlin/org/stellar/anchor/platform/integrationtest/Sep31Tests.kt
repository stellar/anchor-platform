package org.stellar.anchor.platform.integrationtest

import io.ktor.http.Url
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD
import org.skyscreamer.jsonassert.Customization
import org.skyscreamer.jsonassert.JSONAssert
import org.skyscreamer.jsonassert.JSONCompareMode
import org.skyscreamer.jsonassert.JSONCompareMode.LENIENT
import org.skyscreamer.jsonassert.comparator.CustomComparator
import org.springframework.data.domain.Sort.Direction
import org.springframework.data.domain.Sort.Direction.DESC
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.exception.SepNotAuthorizedException
import org.stellar.anchor.api.exception.SepNotFoundException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.platform.*
import org.stellar.anchor.api.platform.PlatformTransactionData.Sep.SEP_31
import org.stellar.anchor.api.platform.PlatformTransactionData.builder
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.sep.SepTransactionStatus.*
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.api.sep.sep31.Sep31GetTransactionResponse
import org.stellar.anchor.api.sep.sep31.Sep31PatchTransactionRequest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest.Sep31TxnFields
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionResponse
import org.stellar.anchor.apiclient.PlatformApiClient
import org.stellar.anchor.auth.AuthHelper
import org.stellar.anchor.client.Sep12Client
import org.stellar.anchor.client.Sep31Client
import org.stellar.anchor.client.Sep38Client
import org.stellar.anchor.platform.IntegrationTestBase
import org.stellar.anchor.platform.TestConfig
import org.stellar.anchor.platform.gson
import org.stellar.anchor.platform.integrationtest.Sep12Tests.Companion.testCustomer1Json
import org.stellar.anchor.platform.integrationtest.Sep12Tests.Companion.testCustomer2Json
import org.stellar.anchor.platform.printRequest
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log.debug
import org.stellar.anchor.util.MemoHelper
import org.stellar.anchor.util.SepHelper
import org.stellar.anchor.util.StringHelper.json
import org.stellar.reference.client.AnchorReferenceServerClient
import org.stellar.sdk.MuxedAccount

lateinit var savedTxn: Sep31GetTransactionResponse

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(SAME_THREAD)
@Order(RUN_AFTER_PLATFORM_API_TESTS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class Sep31Tests : IntegrationTestBase(TestConfig()) {
  private val sep12Client: Sep12Client = Sep12Client(toml.getString("KYC_SERVER"), this.token.token)
  private val sep31Client: Sep31Client =
    Sep31Client(toml.getString("DIRECT_PAYMENT_SERVER"), this.token.token)
  private val sep38Client: Sep38Client =
    Sep38Client(toml.getString("ANCHOR_QUOTE_SERVER"), this.token.token)
  private val platformApiClient: PlatformApiClient =
    PlatformApiClient(AuthHelper.forNone(), config.env["platform.server.url"]!!)
  private val anchorReferenceServerClient =
    AnchorReferenceServerClient(Url(config.env["reference.server.url"]!!))

  @Test
  fun `test info endpoint`() {
    printRequest("Calling GET /info")
    val info = sep31Client.getInfo()
    JSONAssert.assertEquals(expectedSep31Info, gson.toJson(info), JSONCompareMode.STRICT)
  }

  @Test
  fun `test DIRECT_PAYMENT_SERVER has expected format`() {
    val directPaymentServerUrl = toml.getString("DIRECT_PAYMENT_SERVER")
    assertNotNull(directPaymentServerUrl)
    assertFalse(
      directPaymentServerUrl.endsWith("/"),
      "DIRECT_PAYMENT_SERVER must not end with a '/'"
    )
    // Parse the URI rather than substring-matching it, so a value like "httpsx://example.com",
    // "http://evil.example/?localhost", "https:foo" (no host), or "ftp://localhost" (wrong scheme
    // for the local exemption) isn't mistaken for a compliant/exempted URL.
    val uri = java.net.URI(directPaymentServerUrl)
    assertTrue(
      !uri.host.isNullOrBlank(),
      "DIRECT_PAYMENT_SERVER must be an absolute URI with a non-blank host"
    )
    // URI schemes and hosts are case-insensitive (RFC 3986), so "HTTPS://" or "http://LOCALHOST"
    // are equally valid -- compare case-insensitively rather than rejecting them.
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val isLocalHttpException =
      scheme == "http" && (host == "localhost" || host == "host.docker.internal")
    assertTrue(
      scheme == "https" || isLocalHttpException,
      "DIRECT_PAYMENT_SERVER must use https (http exempted only for localhost/host.docker.internal, for local testing)"
    )
  }

  @Test
  @Order(30)
  fun `test post and get transactions`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()

    val postTxResponse = createTx(senderCustomer, receiverCustomer)

    // Opt out of Sep31EventProcessor's automatic advancement past pending_sender, so the status
    // checked below stays one of the two this test accepts.
    runBlocking { anchorReferenceServerClient.skipSep31AutoAdvance(postTxResponse.id) }

    // GET Sep31 transaction
    val rawTxnJson = fetchRawTransaction(postTxResponse.id)
    savedTxn = gson.fromJson(rawTxnJson, Sep31GetTransactionResponse::class.java)
    // Sep31EventProcessor.onTransactionCreated unconditionally calls request_onchain_funds as
    // soon as it sees the creation event -- it doesn't consult the skip-auto-advance
    // registration above (only onTransactionStatusChanged does), and that registration itself
    // adds a round trip before this GET, widening the window for that automatic call to land
    // first. So the transaction may already have moved from pending_receiver to pending_sender
    // by the time this GET runs; accept either rather than pinning down that transient status.
    JSONAssert.assertEquals(
      expectedTxn,
      rawTxnJson,
      CustomComparator(
        LENIENT,
        Customization("transaction.status") { o1, o2 ->
          val acceptable = setOf(PENDING_RECEIVER.status, PENDING_SENDER.status)
          o1 in acceptable && o2 in acceptable
        },
      ),
    )
    assertEquals(postTxResponse.id, savedTxn.transaction.id)
    assertTrue(
      savedTxn.transaction.status == PENDING_RECEIVER.status ||
        savedTxn.transaction.status == PENDING_SENDER.status,
      "Expected status to be pending_receiver or pending_sender, was ${savedTxn.transaction.status}",
    )
    assertCompliesWithProtocolSchema(rawTxnJson, savedTxn)
  }

  private fun fetchRawTransaction(txId: String): String {
    return sep31Client.httpGet(
      "${toml.getString("DIRECT_PAYMENT_SERVER")}/transactions/$txId",
      this.token.token
    )!!
  }

  /**
   * Validates the *raw* response body against the SEP-31 GET-transaction schema before any
   * deserialization can drop unknown properties or coerce types -- `rawJson` is the exact string
   * the server returned. `txn` (already deserialized by the caller) is only used for the semantic
   * checks below that a structural schema can't express: `stellar_account_id` /
   * `stellar_memo`+`stellar_memo_type` well-formedness. Gson already guarantees `started_at`/
   * `completed_at` parse as valid date-times on `txn`, since a malformed value would have failed
   * deserialization before this method is even reached.
   */
  private fun assertCompliesWithProtocolSchema(rawJson: String, txn: Sep31GetTransactionResponse) {
    val root = com.google.gson.JsonParser.parseString(rawJson).asJsonObject
    assertTrue(root.has("transaction"), "response body must have a 'transaction' object")
    // The expected response allows no root fields besides `transaction` -- deserialization alone
    // can't catch a violation of that (Gson silently drops
    // unknown fields), so the raw JSON's key set must be checked explicitly here.
    assertEquals(
      setOf("transaction"),
      root.keySet(),
      "response body must not have top-level properties other than 'transaction'"
    )
    val transaction = root.getAsJsonObject("transaction")

    assertTrue(transaction.has("id") && !transaction.get("id").isJsonNull, "'id' is required")
    assertTrue(
      transaction.get("id").asJsonPrimitive.isString,
      "'id' must be a string, not a coerced numeric/boolean value"
    )
    assertFalse(transaction.get("id").asString.isBlank(), "'id' must not be blank")

    val validStatuses = SepHelper.sep31Statuses.map { it.status }.toSet()
    assertTrue(
      transaction.has("status") && !transaction.get("status").isJsonNull,
      "'status' is required"
    )
    assertTrue(
      validStatuses.contains(transaction.get("status").asString),
      "'${transaction.get("status").asString}' is not a status defined by the SEP-31 GET-transaction schema"
    )

    assertTrue(
      transaction.has("fee_details") && !transaction.get("fee_details").isJsonNull,
      "'fee_details' is required"
    )
    val feeDetails = transaction.getAsJsonObject("fee_details")
    assertTrue(
      feeDetails.has("total") && feeDetails.get("total").asJsonPrimitive.isString,
      "'fee_details.total' is required and must be a string"
    )
    assertTrue(
      feeDetails.has("asset") && feeDetails.get("asset").asJsonPrimitive.isString,
      "'fee_details.asset' is required and must be a string"
    )
    if (feeDetails.has("details") && !feeDetails.get("details").isJsonNull) {
      assertTrue(feeDetails.get("details").isJsonArray, "'fee_details.details' must be an array")
      feeDetails.getAsJsonArray("details").forEach { detail ->
        val detailObj = detail.asJsonObject
        assertTrue(
          detailObj.has("name") && detailObj.get("name").asJsonPrimitive.isString,
          "'fee_details.details[].name' is required and must be a string"
        )
        assertTrue(
          detailObj.has("amount") && detailObj.get("amount").asJsonPrimitive.isString,
          "'fee_details.details[].amount' is required and must be a string"
        )
        if (detailObj.has("description") && !detailObj.get("description").isJsonNull) {
          assertTrue(
            detailObj.get("description").asJsonPrimitive.isString,
            "'fee_details.details[].description' must be a string when present"
          )
        }
      }
    }

    val optionalStringFields =
      listOf(
        "status_message",
        "amount_in",
        "amount_in_asset",
        "amount_out",
        "amount_out_asset",
        "amount_fee",
        "amount_fee_asset",
        "quote_id",
        "stellar_account_id",
        "stellar_memo_type",
        "stellar_memo",
        "started_at",
        "updated_at",
        "completed_at",
        "stellar_transaction_id",
        "external_transaction_id",
        "required_info_message",
      )
    for (field in optionalStringFields) {
      if (transaction.has(field) && !transaction.get(field).isJsonNull) {
        assertTrue(
          transaction.get(field).asJsonPrimitive.isString,
          "'$field' must be a string when present"
        )
      }
    }
    if (transaction.has("status_eta") && !transaction.get("status_eta").isJsonNull) {
      assertTrue(
        transaction.get("status_eta").asJsonPrimitive.isNumber,
        "'status_eta' must be a number when present"
      )
    }
    if (transaction.has("refunded") && !transaction.get("refunded").isJsonNull) {
      assertTrue(
        transaction.get("refunded").asJsonPrimitive.isBoolean,
        "'refunded' must be a boolean when present"
      )
    }
    if (transaction.has("refunds") && !transaction.get("refunds").isJsonNull) {
      assertTrue(
        transaction.get("refunds").isJsonObject,
        "'refunds' must be an object when present"
      )
      val refunds = transaction.getAsJsonObject("refunds")
      assertTrue(
        refunds.has("amount_refunded") && refunds.get("amount_refunded").asJsonPrimitive.isString,
        "'refunds.amount_refunded' is required and must be a string"
      )
      assertTrue(
        refunds.has("amount_fee") && refunds.get("amount_fee").asJsonPrimitive.isString,
        "'refunds.amount_fee' is required and must be a string"
      )
      assertTrue(refunds.has("payments"), "'refunds.payments' is required")
      assertTrue(refunds.get("payments").isJsonArray, "'refunds.payments' must be an array")
      refunds.getAsJsonArray("payments").forEach { payment ->
        val paymentObj = payment.asJsonObject
        assertTrue(
          paymentObj.has("id") && paymentObj.get("id").asJsonPrimitive.isString,
          "'refunds.payments[].id' is required and must be a string"
        )
        assertTrue(
          paymentObj.has("amount") && paymentObj.get("amount").asJsonPrimitive.isString,
          "'refunds.payments[].amount' is required and must be a string"
        )
        assertTrue(
          paymentObj.has("fee") && paymentObj.get("fee").asJsonPrimitive.isString,
          "'refunds.payments[].fee' is required and must be a string"
        )
      }
    }
    if (
      transaction.has("required_info_updates") &&
        !transaction.get("required_info_updates").isJsonNull
    ) {
      assertTrue(
        transaction.get("required_info_updates").isJsonObject,
        "'required_info_updates' must be an object when present"
      )
    }

    // Semantic checks a structural schema can't express.
    txn.transaction.stellarAccountId?.let {
      // stellar_account_id can be a muxed M... destination (the production request validator
      // accepts these, see SepRequestValidator#validateAccount) as well as a classic G... account
      // -- MuxedAccount accepts both encodings, unlike KeyPair.fromAccountId which only accepts
      // classic accounts.
      try {
        MuxedAccount(it)
      } catch (e: Exception) {
        fail<Unit>("'stellar_account_id' must be a valid Stellar account (classic or muxed)", e)
      }
    }
    // Validated independently of whether `stellar_memo` is present, so a response carrying an
    // invalid `stellar_memo_type` with no memo doesn't slip past this check unnoticed.
    txn.transaction.stellarMemoType?.let {
      assertTrue(
        it == "text" || it == "id" || it == "hash",
        "'$it' is not a stellar_memo_type defined by the SEP-31 GET-transaction schema"
      )
    }
    txn.transaction.stellarMemo?.let {
      try {
        // MemoHelper.makeMemo (not Memo.id's Long overload) supports the full uint64 range SEP-31
        // memo ids can carry, not just what fits in a signed 64-bit Long.
        MemoHelper.makeMemo(it, txn.transaction.stellarMemoType)
      } catch (e: Exception) {
        fail<Unit>(
          "invalid 'stellar_memo' for 'stellar_memo_type' (${txn.transaction.stellarMemoType})",
          e
        )
      }
    }
  }

  private fun mkCustomers(): Pair<Sep12PutCustomerResponse, Sep12PutCustomerResponse> {
    // Create sender customer
    val senderCustomerRequest =
      GsonUtils.getInstance().fromJson(testCustomer1Json, Sep12PutCustomerRequest::class.java)
    val senderCustomer = sep12Client.putCustomer(senderCustomerRequest)

    // Create receiver customer
    val receiverCustomerRequest =
      GsonUtils.getInstance().fromJson(testCustomer2Json, Sep12PutCustomerRequest::class.java)
    val receiverCustomer = sep12Client.putCustomer(receiverCustomerRequest)

    return senderCustomer!! to receiverCustomer!!
  }

  fun createTx(
    senderCustomer: Sep12PutCustomerResponse,
    receiverCustomer: Sep12PutCustomerResponse,
    fields: HashMap<String, String>? = null
  ): Sep31PostTransactionResponse {
    // Create asset quote
    val quote =
      sep38Client.postQuote(
        "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
        "10",
        "stellar:JPYC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      )

    // POST Sep31 transaction
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    txnRequest.senderId = senderCustomer.id
    txnRequest.receiverId = receiverCustomer.id
    txnRequest.quoteId = quote.id
    if (fields != null) txnRequest.fields = Sep31TxnFields(fields)
    val postTxResponse = sep31Client.postTransaction(txnRequest)
    return postTxResponse
  }

  @Test
  @Order(20)
  fun `test transactions`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()

    val tx1 = createTx(senderCustomer, receiverCustomer)
    val tx2 = createTx(senderCustomer, receiverCustomer)
    val tx3 = createTx(senderCustomer, receiverCustomer)

    val all = listOf(tx1, tx2, tx3)

    debug("Created transactions ${tx1.id} ${tx2.id} ${tx3.id}")

    // Basic test
    val txs = getTransactions(pageSize = 1000)
    assertOrderCorrect(all, txs.records)

    // Order test
    val descTxs =
      getTransactions(
        order = DESC,
      )
    assertOrderCorrect(all.reversed(), descTxs.records)

    patchForTest(tx3, tx2, tx1)

    // OrderBy test
    var orderByTxs =
      getTransactions(orderBy = TransactionsOrderBy.TRANSFER_RECEIVED_AT, pageSize = 1000)
    assertOrderCorrect(listOf(tx2, tx3, tx1), orderByTxs.records)

    var orderByDesc =
      getTransactions(
        orderBy = TransactionsOrderBy.TRANSFER_RECEIVED_AT,
        order = DESC,
        pageSize = 1000
      )
    assertOrderCorrect(listOf(tx3, tx2, tx1), orderByDesc.records)

    orderByTxs =
      getTransactions(orderBy = TransactionsOrderBy.USER_ACTION_REQUIRED_BY, pageSize = 1000)
    assertOrderCorrect(listOf(tx1, tx2, tx3), orderByTxs.records)

    orderByDesc =
      getTransactions(
        orderBy = TransactionsOrderBy.USER_ACTION_REQUIRED_BY,
        order = DESC,
        pageSize = 1000
      )
    assertOrderCorrect(listOf(tx2, tx1, tx3), orderByDesc.records)

    // Statuses test
    val statusesTxs = getTransactions(statuses = listOf(PENDING_SENDER, REFUNDED), pageSize = 1000)
    assertOrderCorrect(listOf(tx1, tx2), statusesTxs.records)
  }

  private fun getTransactions(
    order: Direction? = null,
    orderBy: TransactionsOrderBy? = null,
    statuses: List<SepTransactionStatus>? = null,
    pageSize: Int? = null,
    pageNumber: Int? = null
  ): GetTransactionsResponse {
    return platformApiClient.getTransactions(
      TransactionsSeps.SEP_31,
      orderBy,
      order,
      statuses,
      pageSize,
      pageNumber
    )
  }

  private fun assertOrderCorrect(
    txs: List<Sep31PostTransactionResponse>,
    records: MutableList<GetTransactionResponse>
  ) {
    assertTrue(txs.size <= records.size)

    val txIds = txs.stream().map { it.id }.toList()
    assertEquals(
      txIds.toString(),
      records.stream().map { it.id }.filter { txIds.contains(it) }.toList().toString(),
      "Incorrect order of transactions"
    )
  }

  private fun patchForTest(
    tx3: Sep31PostTransactionResponse,
    tx2: Sep31PostTransactionResponse,
    tx1: Sep31PostTransactionResponse
  ) {
    platformApiClient.patchTransaction(
      PatchTransactionsRequest.builder()
        .records(
          listOf(
            PatchTransactionRequest(
              builder().id(tx3.id).transferReceivedAt(Instant.now()).status(COMPLETED).build()
            ),
            PatchTransactionRequest(
              builder()
                .id(tx2.id)
                .transferReceivedAt(Instant.now().minusSeconds(12345))
                .userActionRequiredBy(Instant.now().plusSeconds(10))
                .status(REFUNDED)
                .build()
            ),
            PatchTransactionRequest(
              builder()
                .id(tx1.id)
                .userActionRequiredBy(Instant.now())
                .status(PENDING_SENDER)
                .build()
            )
          )
        )
        .build()
    )
  }

  // The transaction just created by createTx() may still be concurrently touched by an async
  // event/observer, racing this PATCH into the same OptimisticLockingFailureException
  // TransactionService throws as "Transaction was modified by another request. Please re-read
  // the transaction state and retry if appropriate." — so retry on that exact message.
  private fun requestInfoUpdate(
    txId: String,
    vararg fieldNames: String,
    fieldMetadata: Map<String, AssetInfo.Field>? = null
  ) {
    val request =
      PatchTransactionsRequest.builder()
        .records(
          listOf(
            PatchTransactionRequest(
              builder()
                .id(txId)
                .status(PENDING_TRANSACTION_INFO_UPDATE)
                .requiredInfoUpdates(fieldNames.toList())
                .requiredInfoUpdatesFields(fieldMetadata)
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
  fun `test PATCH sep31 transactions endpoint updates a requested field`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val postTxResponse = createTx(senderCustomer, receiverCustomer)

    // Simulate the business server requesting corrected info via the internal Platform API.
    requestInfoUpdate(postTxResponse.id, "receiver_account_number")

    // Submit the corrected field via the real SEP-31 PATCH /transactions/{id} endpoint.
    val patchResponse =
      sep31Client.patchTransaction(
        postTxResponse.id,
        Sep31PatchTransactionRequest.builder()
          .fields(Sep31TxnFields(hashMapOf("receiver_account_number" to "a9999")))
          .build()
      )
    assertEquals(postTxResponse.id, patchResponse.transaction.id)
    // Per SEP-31, once every requested field is patched, the transaction returns to
    // pending_receiver.
    assertEquals(PENDING_RECEIVER.status, patchResponse.transaction.status)

    // Patching a field that was never requested is rejected with a 400. Uses a fresh transaction:
    // the one above already left pending_transaction_info_update once every requested field was
    // patched, so it would otherwise fail on the "does not need update" check instead of the
    // unexpected-field check this case means to exercise.
    val otherTxResponse = createTx(senderCustomer, receiverCustomer)
    requestInfoUpdate(otherTxResponse.id, "receiver_account_number")
    val ex =
      assertThrows<SepValidationException> {
        sep31Client.patchTransaction(
          otherTxResponse.id,
          Sep31PatchTransactionRequest.builder()
            .fields(Sep31TxnFields(hashMapOf("not_a_requested_field" to "value")))
            .build()
        )
      }
    assertTrue(ex.message!!.contains("not a expected field"))
  }

  @Test
  fun `test PATCH sep31 transactions endpoint rejects a transaction not awaiting info`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val postTxResponse = createTx(senderCustomer, receiverCustomer)

    // Transaction is still pending_receiver, never entered pending_transaction_info_update.
    val ex =
      assertThrows<SepValidationException> {
        sep31Client.patchTransaction(
          postTxResponse.id,
          Sep31PatchTransactionRequest.builder()
            .fields(Sep31TxnFields(hashMapOf("receiver_account_number" to "a9999")))
            .build()
        )
      }
    assertTrue(ex.message!!.contains("does not need update"))
  }

  @Test
  fun `test PATCH sep31 transactions endpoint rejects malformed data as a 400`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val postTxResponse = createTx(senderCustomer, receiverCustomer)
    requestInfoUpdate(postTxResponse.id, "receiver_account_number")

    // A PATCH request with no `fields.transaction` at all must be rejected with a 400, not a 500.
    val ex =
      assertThrows<SepValidationException> {
        sep31Client.patchTransaction(
          postTxResponse.id,
          Sep31PatchTransactionRequest.builder().build()
        )
      }
    assertTrue(ex.message!!.contains("fields.transaction must be specified"))
  }

  @Test
  fun `test PATCH sep31 transactions endpoint rejects an unknown id`() {
    assertThrows<SepNotFoundException> {
      sep31Client.patchTransaction(
        "does-not-exist",
        Sep31PatchTransactionRequest.builder()
          .fields(Sep31TxnFields(hashMapOf("receiver_account_number" to "a9999")))
          .build()
      )
    }
  }

  // The configured required fields with `receiver_account_number` padded so the serialized map has
  // exactly `serializedLength` characters.
  private fun fieldsOfSerializedLength(serializedLength: Int): HashMap<String, String> {
    val fields =
      hashMapOf(
        "receiver_routing_number" to "r0123",
        "receiver_account_number" to "",
        "type" to "SWIFT"
      )
    val padding = serializedLength - GsonUtils.getInstance().toJson(fields).length
    check(padding >= 0) { "$serializedLength is shorter than the required fields" }
    fields["receiver_account_number"] = "a".repeat(padding)
    assertEquals(serializedLength, GsonUtils.getInstance().toJson(fields).length)
    return fields
  }

  private fun postWithFields(fields: HashMap<String, String>): Sep31PostTransactionResponse {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    return createTx(senderCustomer, receiverCustomer, fields)
  }

  @Test
  fun `test POST sep31 transactions persists fields longer than 255 characters`() {
    // The PoC of HackerOne #4113076: a 300-character value used to answer 500 with the INSERT text.
    val fields =
      hashMapOf(
        "receiver_routing_number" to "r0123",
        "receiver_account_number" to "a".repeat(300),
        "type" to "SWIFT"
      )

    val posted = postWithFields(fields)

    assertFalse(posted.id.isNullOrBlank())
    assertEquals(PENDING_RECEIVER.status, platformApiClient.getTransaction(posted.id).status.status)
  }

  @Test
  fun `test POST sep31 transactions persists fields of exactly 255 characters`() {
    val fields = fieldsOfSerializedLength(255)

    val posted = postWithFields(fields)

    assertFalse(posted.id.isNullOrBlank())
    assertEquals(fields, platformApiClient.getTransaction(posted.id).fields)
  }

  @Test
  fun `test POST sep31 transactions persists fields of exactly 256 characters`() {
    val fields = fieldsOfSerializedLength(256)

    val posted = postWithFields(fields)

    assertFalse(posted.id.isNullOrBlank())
    assertEquals(fields, platformApiClient.getTransaction(posted.id).fields)
  }

  @Test
  fun `test long fields read back through the Platform API`() {
    val fields = fieldsOfSerializedLength(600)

    val posted = postWithFields(fields)

    val stored = platformApiClient.getTransaction(posted.id).fields
    assertEquals(fields.keys, stored.keys)
    fields.forEach { (name, value) -> assertEquals(value, stored[name], name) }
  }

  @Test
  fun `test POST sep31 transactions rejects a fields key the asset does not advertise`() {
    val fields = fieldsOfSerializedLength(255).apply { put("not_advertised", "x") }

    val ex = assertThrows<SepValidationException> { postWithFields(fields) }

    assertTrue(ex.message!!.contains("[not_advertised] is not an expected field"), ex.message)
  }

  @Test
  fun `test POST sep31 transactions rejects a 100000-character fields key without echoing it`() {
    // HackerOne #4252491: each new key of this size stayed in Hibernate's JSON mapper until
    // restart.
    // Since HackerOne #4292231 the JSON reader refuses a member name over 256 characters before
    // the body is bound, so this key never reaches the fields allowlist.
    val longKey = "k".repeat(100_000)
    val fields = fieldsOfSerializedLength(255).apply { put(longKey, "x") }

    val ex = assertThrows<SepValidationException> { postWithFields(fields) }

    assertTrue(ex.message!!.contains("The request body is too complex."), ex.message)
    assertFalse(ex.message!!.contains("k".repeat(65)), "the 400 must not echo the whole key")
  }

  @Test
  fun `test POST sep31 transactions rejects a 256-character fields key without echoing it`() {
    // The longest key the JSON reader lets through still reaches the allowlist, which names only
    // its first 64 characters.
    val longKey = "k".repeat(256)
    val fields = fieldsOfSerializedLength(255).apply { put(longKey, "x") }

    val ex = assertThrows<SepValidationException> { postWithFields(fields) }

    assertTrue(ex.message!!.contains("[${"k".repeat(64)}...] is not an expected field"), ex.message)
    assertFalse(ex.message!!.contains("k".repeat(65)), "the 400 must not echo the whole key")
  }

  @Test
  fun `test non-ASCII fields round trip`() {
    val fields = fieldsOfSerializedLength(300)
    fields["receiver_account_number"] = "José Ñandú 東京都 \uD83D\uDE80 ".repeat(20)

    val posted = postWithFields(fields)

    assertEquals(fields, platformApiClient.getTransaction(posted.id).fields)
  }

  @Test
  fun `test POST sep31 transactions persists a fields value of exactly 1024 characters`() {
    val fields =
      hashMapOf(
        "receiver_routing_number" to "r0123",
        "receiver_account_number" to "a".repeat(1024),
        "type" to "SWIFT"
      )

    val posted = postWithFields(fields)

    assertEquals(fields, platformApiClient.getTransaction(posted.id).fields)
  }

  @Test
  fun `test POST sep31 transactions refuses a fields value of 1025 characters as a 400`() {
    // HackerOne #4267842: an unbounded value is parsed again on every load of the row.
    val fields =
      hashMapOf(
        "receiver_routing_number" to "r0123",
        "receiver_account_number" to "a".repeat(1025),
        "type" to "SWIFT"
      )

    val ex = assertThrows<SepValidationException> { postWithFields(fields) }
    assertTrue(
      ex.message!!.contains(
        "fields.transaction value for [receiver_account_number] exceeds 1024 characters"
      )
    )
  }

  @Test
  fun `test POST sep31 transactions refuses a fields value holding a NUL as a 400`() {
    // HackerOne #4287827: PostgreSQL jsonb refuses U+0000, so the INSERT used to answer 500, and a
    // row stored before V37 with one could never be updated.
    val fields =
      hashMapOf(
        "receiver_routing_number" to "r0123",
        "receiver_account_number" to "123\u0000456",
        "type" to "SWIFT"
      )

    val ex = assertThrows<SepValidationException> { postWithFields(fields) }
    assertTrue(
      ex.message!!.contains(
        "fields.transaction value for [receiver_account_number] contains a NUL character"
      )
    )
  }

  @Test
  fun `test PATCH sep31 transactions merges fields past 255 characters`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val posted = createTx(senderCustomer, receiverCustomer)
    requestInfoUpdate(posted.id, "receiver_account_number")
    val longValue = "a".repeat(300)

    val patched =
      sep31Client.patchTransaction(
        posted.id,
        Sep31PatchTransactionRequest.builder()
          .fields(Sep31TxnFields(hashMapOf("receiver_account_number" to longValue)))
          .build()
      )

    assertEquals(PENDING_RECEIVER.status, patched.transaction.status)
    val stored = platformApiClient.getTransaction(posted.id).fields
    assertEquals(longValue, stored["receiver_account_number"])
    // The merge keeps the fields the PATCH did not mention.
    assertEquals("r0123", stored["receiver_routing_number"])
    assertEquals("SWIFT", stored["type"])
  }

  @Test
  fun `test required_info_updates past 255 characters persist`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val posted = createTx(senderCustomer, receiverCustomer)
    val requested =
      (1..10).associate {
        "receiver_bank_account_holder_name_$it" to
          AssetInfo.Field.builder()
            .description("Description $it of the field the receiving bank asks for again")
            .choices(if (it % 2 == 0) listOf("first", "second") else null)
            .optional(it % 3 == 0)
            .build()
      }

    requestInfoUpdate(posted.id, *requested.keys.toTypedArray(), fieldMetadata = requested)

    val stored = platformApiClient.getTransaction(posted.id).requiredInfoUpdatesFields
    assertEquals(requested.keys, stored.keys)
    requested.forEach { (name, expected) ->
      assertEquals(expected.description, stored[name]!!.description, "$name description")
      assertEquals(expected.choices, stored[name]!!.choices, "$name choices")
      assertEquals(expected.isOptional, stored[name]!!.isOptional, "$name optional")
    }
  }

  @Test
  fun testBadAsset() {
    val customer =
      GsonUtils.getInstance().fromJson(testCustomer1Json, Sep12PutCustomerRequest::class.java)
    val pr = sep12Client.putCustomer(customer)

    // Post Sep31 transaction.
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    txnRequest.assetCode = "bad-asset-code"
    txnRequest.receiverId = pr!!.id
    assertThrows<SepValidationException> { sep31Client.postTransaction(txnRequest) }
  }

  @Test
  fun `test returns 400 when no asset_code is given`() {
    // The asset lookup (and its 400 rejection) happens before any SEP-12 customer check, so a
    // mock sender/receiver id is enough -- no real customer needs to be registered.
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    txnRequest.assetCode = null
    assertThrows<SepValidationException> { sep31Client.postTransaction(txnRequest) }
  }

  @Test
  fun `test returns 400 when no amount is given`() {
    // amount validation happens before any SEP-12 customer check, so a mock sender/receiver id is
    // enough -- no real customer needs to be registered.
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    txnRequest.amount = null
    assertThrows<SepValidationException> { sep31Client.postTransaction(txnRequest) }
  }

  @Test
  fun `test requires a SEP-10 JWT`() {
    val unauthenticatedClient = Sep31Client(toml.getString("DIRECT_PAYMENT_SERVER"), "")
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    assertThrows<SepNotAuthorizedException> { unauthenticatedClient.postTransaction(txnRequest) }
  }

  @Test
  fun `test returns 404 for a non-existent transaction`() {
    assertThrows<SepNotFoundException> { sep31Client.getTransaction("not-an-id") }
  }

  @Test
  fun `test quotes_required rejects a transaction with no quote_id`() {
    // preValidateQuote's quote_id check runs before any SEP-12 customer check, so mock
    // sender/receiver ids are enough -- no real customer needs to be registered.
    val txnRequest = srtTxnRequest()
    txnRequest.quoteId = null
    val ex = assertThrows<SepValidationException> { sep31Client.postTransaction(txnRequest) }
    // The refusal must be the missing quote, not the fields check.
    assertTrue(ex.message!!.contains("quotes_required is set to true; quote id cannot be empty"))
  }

  /** SRT advertises no `fields` in /info, so a request for it carries an empty `transaction`. */
  private fun srtTxnRequest(): Sep31PostTransactionRequest {
    val txnRequest = gson.fromJson(postTxnRequest, Sep31PostTransactionRequest::class.java)
    txnRequest.assetCode = "SRT"
    txnRequest.assetIssuer = srtAssetIssuer
    txnRequest.fields = Sep31TxnFields(hashMapOf())
    return txnRequest
  }

  @Test
  fun `test quotes_required can create and fetch a transaction with a quote`() {
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val quote = sep38Client.postQuote("stellar:SRT:$srtAssetIssuer", "10", "iso4217:USD")

    val txnRequest = srtTxnRequest()
    txnRequest.senderId = senderCustomer.id
    txnRequest.receiverId = receiverCustomer.id
    txnRequest.quoteId = quote.id
    val postTxResponse = sep31Client.postTransaction(txnRequest)
    assertNotNull(postTxResponse.id)

    val rawTxnJson = fetchRawTransaction(postTxResponse.id)
    val fetchedTxn = gson.fromJson(rawTxnJson, Sep31GetTransactionResponse::class.java)
    assertEquals(postTxResponse.id, fetchedTxn.transaction.id)
    // Sep31EventProcessor.onTransactionCreated unconditionally calls request_onchain_funds as
    // soon as it sees the creation event, so this transaction may already have moved from
    // pending_receiver to pending_sender by the time this GET runs -- accept either rather than
    // pinning down that transient status.
    assertTrue(
      fetchedTxn.transaction.status == PENDING_RECEIVER.status ||
        fetchedTxn.transaction.status == PENDING_SENDER.status,
      "Expected status to be pending_receiver or pending_sender, was ${fetchedTxn.transaction.status}",
    )
    assertCompliesWithProtocolSchema(rawTxnJson, fetchedTxn)

    // Beyond id/status, verify the transaction actually reflects the quote used to create it --
    // rather than merely accepting quote_id while computing amounts independently.
    val transaction = fetchedTxn.transaction
    assertEquals(quote.id, transaction.quoteId)
    assertEquals(quote.sellAmount, transaction.amountIn)
    assertEquals(quote.sellAsset, transaction.amountInAsset)
    assertEquals(quote.buyAmount, transaction.amountOut)
    assertEquals(quote.buyAsset, transaction.amountOutAsset)
    assertEquals(quote.fee.total, transaction.feeDetails.total)
    assertEquals(quote.fee.asset, transaction.feeDetails.asset)
  }

  @Test
  @Order(40)
  fun `test patch, get and compare`() {
    // This test creates its own transaction instead of patching `savedTxn`: the Gradle retry
    // reruns only the failed method, where `savedTxn` (set by another test) is not initialized.
    val (senderCustomer, receiverCustomer) = mkCustomers()
    val txId = createTx(senderCustomer, receiverCustomer).id
    runBlocking { anchorReferenceServerClient.skipSep31AutoAdvance(txId) }
    // Sep31EventProcessor.onTransactionCreated moves the transaction to pending_sender on its own
    // (request_onchain_funds), whatever the skip registration says. Patching before that lands
    // races it and fails the optimistic lock, so wait for it; after it, nothing else moves the
    // transaction.
    awaitStatus(txId, PENDING_SENDER)

    val patch = gson.fromJson(patchRequest, PatchTransactionsRequest::class.java)
    patch.records[0].transaction.id = txId
    patchRetryingOnConflict(patch)

    // check if the patched transactions are as expected
    var afterPatch = platformApiClient.getTransaction(txId)
    assertEquals(afterPatch.id, txId)
    JSONAssert.assertEquals(expectedAfterPatch, json(afterPatch), LENIENT)

    // Test patch idempotency
    afterPatch = platformApiClient.getTransaction(txId)
    assertEquals(afterPatch.id, txId)
    JSONAssert.assertEquals(expectedAfterPatch, json(afterPatch), LENIENT)
  }

  private fun awaitStatus(txId: String, status: SepTransactionStatus) {
    val deadline = System.currentTimeMillis() + 60_000
    var current = platformApiClient.getTransaction(txId).status
    while (current != status && System.currentTimeMillis() < deadline) {
      Thread.sleep(250)
      current = platformApiClient.getTransaction(txId).status
    }
    assertEquals(status, current, "transaction $txId did not reach ${status.status} in 60 s")
  }

  /** Retries a PATCH the platform refused because a concurrent request changed the transaction. */
  private fun patchRetryingOnConflict(patch: PatchTransactionsRequest) {
    var attempt = 0
    while (true) {
      try {
        platformApiClient.patchTransaction(patch)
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
}

private const val srtAssetIssuer = "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"

private const val postTxnRequest =
  """{
    "amount": "10",
    "asset_code": "USDC",
    "asset_issuer": "GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    "receiver_id": "MOCK_RECEIVER_ID",
    "sender_id": "MOCK_SENDER_ID",
    "funding_method": "SEPA",
    "fields": {
        "transaction": {
            "receiver_routing_number": "r0123",
            "receiver_account_number": "a0456",
            "type": "SWIFT"
        }
    }
}"""

private const val expectedTxn =
  """
  {
  "transaction": {
    "status": "pending_receiver",
    "amount_in": "10",
    "amount_in_asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    "amount_out": "1071.4286",
    "amount_out_asset": "stellar:JPYC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
    "fee_details": {
      "total": "1.00",
      "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP",
      "details": [
        {
          "name": "Sell fee",
          "description": "Fee related to selling the asset.",
          "amount": "1.00"
        }
      ]
    }
  }
}
"""

private const val expectedSep31Info =
  """
  {
    "receive": {
      "JPYC": {
        "enabled": true,
        "quotes_supported": true,
        "quotes_required": false,
        "min_amount": 0,
        "max_amount": 1000000,
        "funding_methods": ["SEPA","SWIFT"]
      },
      "USDC": {
        "enabled": true,
        "quotes_supported": true,
        "quotes_required": false,
        "min_amount": 0,
        "max_amount": 10,
        "funding_methods": ["SEPA","SWIFT"],
        "fields": {
          "transaction": {
            "receiver_account_number": {
              "description": "Bank account number of the receiver.",
              "optional": false
            },
            "receiver_routing_number": {
              "description": "Bank routing number of the receiver.",
              "optional": true
            },
            "type": {
              "description": "Type of the receiver's bank transfer.",
              "optional": true,
              "choices": ["SEPA", "SWIFT"]
            }
          }
        }
      },
      "SRT": {
        "enabled": true,
        "quotes_supported": true,
        "quotes_required": true,
        "min_amount": 0,
        "max_amount": 1000000,
        "funding_methods": ["SEPA","SWIFT"]
      }
    }
  }
  """

private const val patchRequest =
  """
{
  "records": [
    {
      "transaction": {
        "id": "",
        "status": "completed",
        "message": "this is the message",
        "refunds": {
          "amount_refunded": {
            "amount": "1",
            "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
          },
          "amount_fee": {
            "amount": "0.1",
            "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
          },
          "payments": [
            {
              "id": 1,
              "amount": {
                "amount": "0.6",
                "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
              },
              "fee": {
                "amount": "0.1",
                "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
              }
            },
            {
              "id": 2,
              "amount": {
                "amount": "0.4",
                "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
              },
              "fee": {
                "amount": "0",
                "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
              }
            }
          ]
        }
      }
    }
  ]
}      
"""

private const val expectedAfterPatch =
  """
  {
  "sep": "31",
  "kind": "receive",
  "status": "completed",
  "amount_expected": {
    "amount": "10",
    "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
  },
  "amount_in": {
    "amount": "10",
    "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
  },
  "amount_out": {
    "amount": "1071.4286",
    "asset": "stellar:JPYC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
  },
  "fee_details": {
    "total": "1.00",
    "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
  },
  "message": "this is the message",
  "refunds": {
    "amount_refunded": {
      "amount": "1",
      "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    },
    "amount_fee": {
      "amount": "0.1",
      "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
    },
    "payments": [
      {
        "id": "1",
        "id_type": "stellar",
        "amount": {
          "amount": "0.6",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        },
        "fee": {
          "amount": "0.1",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        }
      },
      {
        "id": "2",
        "id_type": "stellar",
        "amount": {
          "amount": "0.4",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        },
        "fee": {
          "amount": "0",
          "asset": "stellar:USDC:GDQOE23CFSUMSVQK4Y5JHPPYK73VYCNHZHA7ENKCV37P6SUEO6XQBKPP"
        }
      }
    ]
  },
  "customers": {
    "sender": {
    },
    "receiver": {
    }
  },
  "creator": {
    "account": "GDJLBYYKMCXNVVNABOE66NYXQGIA5AC5D223Z2KF6ZEYK4UBCA7FKLTG"
  }
}
"""
