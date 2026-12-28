package org.stellar.anchor.util

import com.google.gson.JsonObject
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.MockK
import java.time.Instant
import java.util.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.skyscreamer.jsonassert.JSONAssert
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.asset.Sep31Info
import org.stellar.anchor.api.asset.StellarAssetInfo
import org.stellar.anchor.api.platform.PlatformTransactionData
import org.stellar.anchor.api.sep.SepTransactionStatus
import org.stellar.anchor.api.shared.*
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.sep24.PojoSep24RefundPayment
import org.stellar.anchor.sep24.PojoSep24Refunds
import org.stellar.anchor.sep24.PojoSep24Transaction
import org.stellar.anchor.sep31.PojoSep31RefundPayment
import org.stellar.anchor.sep31.PojoSep31Refunds
import org.stellar.anchor.sep31.PojoSep31Transaction
import org.stellar.anchor.sep6.PojoSep6Transaction

class TransactionMapperTest {
  companion object {
    private val stellarTransaction =
      StellarTransaction.builder()
        .id("id")
        .memo("memo")
        .memoType("text")
        .createdAt(Instant.now())
        .envelope("envelope")
        .payments(
          listOf(
            StellarPayment.builder()
              .id("id")
              .amount(Amount("100.0000", "USDC"))
              .paymentType(StellarPayment.Type.PAYMENT)
              .sourceAccount("fromAccount")
              .destinationAccount("toAccount")
              .build()
          )
        )
        .build()
  }

  @MockK(relaxed = true) private lateinit var assertService: AssetService
  val gson = GsonUtils.getInstance()

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    every { assertService.getAsset("USDC", "issuer") } returns
      StellarAssetInfo().apply { id = "stellar:USDC:issuer" }
  }

  @Test
  fun `test SEP-31 transaction mapping`() {
    val sepTxn =
      PojoSep31Transaction().apply {
        id = UUID.randomUUID().toString()
        status = "completed"
        statusEta = 10000
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        stellarMemo = "memo"
        stellarMemoType = "text"
        startedAt = Instant.now()
        completedAt = Instant.now()
        userActionRequiredBy = Instant.now()
        stellarTransactionId = "stellarTransactionId"
        stellarTransactions = listOf(stellarTransaction)
        externalTransactionId = "externalTransactionId"
        requiredInfoMessage = "requiredInfoMessage"
        requiredInfoUpdates =
          Sep31Info.Fields().apply {
            transaction = mapOf("field" to AssetInfo.Field("description", null, false))
          }
        quoteId = "quoteId"
        clientDomain = "clientDomain"
        clientName = "clientName"
        fields = mapOf("field" to "value")
        refunded = true
        refunds =
          PojoSep31Refunds().apply {
            amountRefunded = "90.0"
            amountFee = "10.0"
            refundPayments =
              listOf(
                PojoSep31RefundPayment().apply {
                  id = "id"
                  amount = "90.0"
                  fee = "10.0"
                }
              )
          }
        refunded = false
        updatedAt = Instant.now()
        transferReceivedAt = Instant.now()
        amountExpected = "100.0"
        receiverId = "receiverId"
        senderId = "senderId"
        creator = StellarId("id", "memo", "memo")
      }

    val actual = GsonUtils.getInstance().toJson(TransactionMapper.toGetTransactionResponse(sepTxn))
    val expectedPlatformTxn =
      PlatformTransactionData.builder()
        .id(sepTxn.id)
        .sep(PlatformTransactionData.Sep.SEP_31)
        .status(SepTransactionStatus.COMPLETED)
        .kind(PlatformTransactionData.Kind.RECEIVE)
        .amountExpected(Amount("100.0", "USDC"))
        .amountIn(Amount("100.0", "USDC"))
        .amountOut(Amount("100.0", "USD"))
        .feeDetails(FeeDetails("10.0", "USD"))
        .quoteId(sepTxn.quoteId)
        .startedAt(sepTxn.startedAt)
        .updatedAt(sepTxn.updatedAt)
        .completedAt(sepTxn.completedAt)
        .userActionRequiredBy(sepTxn.userActionRequiredBy)
        .transferReceivedAt(sepTxn.transferReceivedAt)
        .message(sepTxn.requiredInfoMessage)
        .requiredInfoUpdates(listOf("field"))
        .refunds(
          Refunds.builder()
            .amountRefunded(Amount("90.0", "USDC"))
            .amountFee(Amount("10.0", "USDC"))
            .payments(
              arrayOf(
                RefundPayment.builder()
                  .id("id")
                  .idType(RefundPayment.IdType.STELLAR)
                  .amount(Amount("90.0", "USDC"))
                  .fee(Amount("10.0", "USDC"))
                  .build()
              )
            )
            .build()
        )
        .stellarTransactions(listOf(stellarTransaction))
        .sourceAccount(sepTxn.fromAccount)
        .destinationAccount(sepTxn.toAccount)
        .externalTransactionId(sepTxn.externalTransactionId)
        .memo(sepTxn.stellarMemo)
        .memoType(sepTxn.stellarMemoType)
        .refundMemo(sepTxn.stellarMemo)
        .refundMemoType(sepTxn.stellarMemoType)
        .clientDomain(sepTxn.clientDomain)
        .clientName(sepTxn.clientName)
        .customers(sepTxn.customers)
        .creator(sepTxn.creator)
        .instructions(null)
        .build()

    val expectedJsonObject = gson.fromJson(gson.toJson(expectedPlatformTxn), JsonObject::class.java)
    // PlatformTransactionData's builder has no slot for the SEP-31-only `fields` and
    // `requiredInfoUpdatesFields` properties (both live on GetTransactionResponse instead), so add
    // them directly rather than switching this whole builder chain to GetTransactionResponse.
    expectedJsonObject.add("fields", gson.toJsonTree(sepTxn.fields))
    expectedJsonObject.add(
      "required_info_updates_fields",
      gson.toJsonTree(sepTxn.requiredInfoUpdates.transaction),
    )
    val expected = gson.toJson(expectedJsonObject)

    JSONAssert.assertEquals(expected, actual, true)
  }

  // WIRE-04
  @Test
  fun `test SEP-31 transaction mapping publishes the per-field metadata under one key`() {
    val metadata = mapOf("bank_name" to AssetInfo.Field("The bank's name", null, false))
    val sepTxn =
      PojoSep31Transaction().apply {
        id = UUID.randomUUID().toString()
        status = "pending_transaction_info_update"
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        startedAt = Instant.now()
        updatedAt = Instant.now()
        amountExpected = "100.0"
        receiverId = "receiverId"
        senderId = "senderId"
        requiredInfoUpdates = Sep31Info.Fields().apply { transaction = metadata }
      }

    val response = TransactionMapper.toGetTransactionResponse(sepTxn)
    val json = gson.toJsonTree(response).asJsonObject

    assertEquals(metadata, response.requiredInfoUpdatesFields)
    assertEquals(
      "The bank's name",
      json
        .getAsJsonObject("required_info_updates_fields")
        .getAsJsonObject("bank_name")
        .get("description")
        .asString,
    )
    assertEquals(
      listOf("required_info_updates_fields"),
      json.keySet().filter {
        it in setOf("required_info_updates_fields", "requiredInfoUpdatesFields")
      },
    )
  }

  @Test
  fun `test SEP-31 transaction mapping uses refund memo override when specified`() {
    val sepTxn =
      PojoSep31Transaction().apply {
        id = UUID.randomUUID().toString()
        status = "completed"
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        stellarMemo = "originalMemo"
        stellarMemoType = "text"
        refundMemo = "overrideMemo"
        refundMemoType = "id"
        startedAt = Instant.now()
        updatedAt = Instant.now()
        amountExpected = "100.0"
        receiverId = "receiverId"
        senderId = "senderId"
      }

    val actual = TransactionMapper.toGetTransactionResponse(sepTxn)

    assertEquals("overrideMemo", actual.refundMemo)
    assertEquals("id", actual.refundMemoType)
  }

  @Test
  fun `test SEP-31 transaction mapping falls back to the original memo when the refund memo override is incomplete`() {
    val sepTxn =
      PojoSep31Transaction().apply {
        id = UUID.randomUUID().toString()
        status = "completed"
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        stellarMemo = "originalMemo"
        stellarMemoType = "text"
        refundMemo = "overrideMemo"
        refundMemoType = null
        startedAt = Instant.now()
        updatedAt = Instant.now()
        amountExpected = "100.0"
        receiverId = "receiverId"
        senderId = "senderId"
      }

    val actual = TransactionMapper.toGetTransactionResponse(sepTxn)

    assertEquals("originalMemo", actual.refundMemo)
    assertEquals("text", actual.refundMemoType)
  }

  @Test
  fun `test SEP-31 transaction mapping treats an empty refund memo as absent`() {
    val sepTxn =
      PojoSep31Transaction().apply {
        id = UUID.randomUUID().toString()
        status = "completed"
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        stellarMemo = "originalMemo"
        stellarMemoType = "text"
        refundMemo = ""
        refundMemoType = ""
        startedAt = Instant.now()
        updatedAt = Instant.now()
        amountExpected = "100.0"
        receiverId = "receiverId"
        senderId = "senderId"
      }

    val actual = TransactionMapper.toGetTransactionResponse(sepTxn)

    assertEquals("originalMemo", actual.refundMemo)
    assertEquals("text", actual.refundMemoType)
  }

  @Test
  fun `test SEP-24 transaction mapping`() {
    val sepTxn =
      PojoSep24Transaction().apply {
        id = UUID.randomUUID().toString()
        transactionId = this.id
        status = "completed"
        kind = "deposit"
        amountExpected = "100.0"
        amountIn = "100.0"
        amountInAsset = "USDC"
        amountOut = "100.0"
        amountOutAsset = "USD"
        feeDetails = FeeDetails("10.0", "USD")
        quoteId = "quoteId"
        startedAt = Instant.now()
        updatedAt = Instant.now()
        completedAt = Instant.now()
        userActionRequiredBy = Instant.now()
        message = "message"
        refunds =
          PojoSep24Refunds().apply {
            amountRefunded = "90.0"
            amountFee = "10.0"
            refundPayments =
              listOf(
                PojoSep24RefundPayment().apply {
                  id = "id"
                  amount = "90.0"
                  fee = "10.0"
                }
              )
          }
        stellarTransactionId = "stellarTransactionId"
        stellarTransactions = listOf(stellarTransaction)
        externalTransactionId = "externalTransactionId"
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        memo = "memo"
        memoType = "text"
        refundMemo = "refundMemo"
        refundMemoType = "text"
        clientDomain = "clientDomain"
        clientName = "clientName"
        webAuthAccount = "webAuthAccount"
        webAuthAccountMemo = "webAuthAccount"
        withdrawAnchorAccount = "withdrawAnchorAccount"
        claimableBalanceSupported = true
        requestAssetCode = "USDC"
        requestAssetIssuer = "issuer"
      }

    val actual =
      GsonUtils.getInstance()
        .toJson(TransactionMapper.toGetTransactionResponse(sepTxn, assertService))
    val expected =
      GsonUtils.getInstance()
        .toJson(
          PlatformTransactionData.builder()
            .id(sepTxn.id)
            .sep(PlatformTransactionData.Sep.SEP_24)
            .status(SepTransactionStatus.COMPLETED)
            .kind(PlatformTransactionData.Kind.DEPOSIT)
            .amountExpected(Amount("100.0", "stellar:USDC:issuer"))
            .amountIn(Amount("100.0", "USDC"))
            .amountOut(Amount("100.0", "USD"))
            .feeDetails(FeeDetails("10.0", "USD"))
            .quoteId(sepTxn.quoteId)
            .startedAt(sepTxn.startedAt)
            .updatedAt(sepTxn.updatedAt)
            .completedAt(sepTxn.completedAt)
            .userActionRequiredBy(sepTxn.userActionRequiredBy)
            .transferReceivedAt(null)
            .message(sepTxn.message)
            .refunds(
              Refunds.builder()
                .amountRefunded(Amount("90.0", "USDC"))
                .amountFee(Amount("10.0", "USDC"))
                .payments(
                  arrayOf(
                    RefundPayment.builder()
                      .id("id")
                      .idType(RefundPayment.IdType.STELLAR)
                      .amount(Amount("90.0", "USDC"))
                      .fee(Amount("10.0", "USDC"))
                      .build()
                  )
                )
                .build()
            )
            .stellarTransactions(listOf(stellarTransaction))
            .sourceAccount(sepTxn.fromAccount)
            .destinationAccount(sepTxn.toAccount)
            .externalTransactionId(sepTxn.externalTransactionId)
            .memo(sepTxn.memo)
            .memoType(sepTxn.memoType)
            .refundMemo(sepTxn.refundMemo)
            .refundMemoType(sepTxn.refundMemoType)
            .clientDomain(sepTxn.clientDomain)
            .clientName(sepTxn.clientName)
            .customers(
              Customers.builder()
                .sender(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
                .receiver(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
                .build()
            )
            .creator(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
            .instructions(null)
            .build()
        )

    JSONAssert.assertEquals(expected, actual, true)
  }

  @Test
  fun `test SEP-6 transaction mapping`() {
    val sepTxn =
      PojoSep6Transaction().apply {
        id = UUID.randomUUID().toString()
        transactionId = this.id
        status = "completed"
        kind = "deposit"
        amountExpected = "100.0"
        amountIn = "100.0"
        amountInAsset = "USD"
        amountOut = "100.0"
        amountOutAsset = "USDC"
        feeDetails = FeeDetails("10.0", "USD")
        quoteId = "quoteId"
        startedAt = Instant.now()
        updatedAt = Instant.now()
        completedAt = Instant.now()
        userActionRequiredBy = Instant.now()
        transferReceivedAt = Instant.now()
        message = "message"
        refunds =
          Refunds.builder()
            .amountRefunded(Amount("90.0", "USDC"))
            .amountFee(Amount("10.0", "USDC"))
            .payments(
              arrayOf(
                RefundPayment.builder()
                  .id("id")
                  .idType(RefundPayment.IdType.STELLAR)
                  .amount(Amount("90.0", "USDC"))
                  .fee(Amount("10.0", "USDC"))
                  .build()
              )
            )
            .build()
        stellarTransactionId = "stellarTransactionId"
        stellarTransactions = listOf(stellarTransaction)
        externalTransactionId = "externalTransactionId"
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        memo = "memo"
        memoType = "text"
        refundMemo = "refundMemo"
        refundMemoType = "text"
        locationId = "store-42"
        clientDomain = "clientDomain"
        clientName = "clientName"
        webAuthAccount = "webAuthAccount"
        webAuthAccountMemo = "webAuthAccountMemo"
        withdrawAnchorAccount = "withdrawAnchorAccount"
        requestAssetCode = "USDC"
        requestAssetIssuer = "issuer"
        statusEta = 10000
        type = "bank_account"
        requiredInfoMessage = "requiredInfoMessage"
        requiredInfoUpdates = listOf("field")
        instructions =
          mapOf(
            "field" to InstructionField.builder().value("value").description("description").build()
          )
        feeDetails = FeeDetails("10.0", "USD")
        fields = mapOf("dest" to "123")
      }

    val actual =
      GsonUtils.getInstance()
        .toJson(TransactionMapper.toGetTransactionResponse(sepTxn, assertService))

    val platformTxn =
      PlatformTransactionData.builder()
        .id(sepTxn.id)
        .sep(PlatformTransactionData.Sep.SEP_6)
        .kind(PlatformTransactionData.Kind.DEPOSIT)
        .status(SepTransactionStatus.COMPLETED)
        .type("bank_account")
        .amountExpected(Amount("100.0", "stellar:USDC:issuer"))
        .amountIn(Amount("100.0", "USD"))
        .amountOut(Amount("100.0", "USDC"))
        .feeDetails(FeeDetails("10.0", "USD"))
        .quoteId(sepTxn.quoteId)
        .startedAt(sepTxn.startedAt)
        .updatedAt(sepTxn.updatedAt)
        .completedAt(sepTxn.completedAt)
        .userActionRequiredBy(sepTxn.userActionRequiredBy)
        .transferReceivedAt(sepTxn.transferReceivedAt)
        .message(sepTxn.message)
        .refunds(sepTxn.refunds)
        .stellarTransactions(listOf(stellarTransaction))
        .sourceAccount(sepTxn.fromAccount)
        .destinationAccount(sepTxn.toAccount)
        .externalTransactionId(sepTxn.externalTransactionId)
        .memo(sepTxn.memo)
        .memoType(sepTxn.memoType)
        .refundMemo(sepTxn.refundMemo)
        .refundMemoType(sepTxn.refundMemoType)
        .locationId("store-42")
        .clientDomain(sepTxn.clientDomain)
        .clientName(sepTxn.clientName)
        .requiredInfoMessage(sepTxn.requiredInfoMessage)
        .requiredInfoUpdates(sepTxn.requiredInfoUpdates)
        .customers(
          Customers.builder()
            .sender(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
            .receiver(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
            .build()
        )
        .creator(StellarId(null, sepTxn.webAuthAccount, sepTxn.webAuthAccountMemo))
        .build()

    val jsonString = gson.toJson(platformTxn)
    val jsonObject = gson.fromJson(jsonString, JsonObject::class.java)

    // Add the "funding_method" field
    jsonObject.addProperty("funding_method", sepTxn.type)
    // PlatformTransactionData's builder has no slot for `fields` (it lives on
    // GetTransactionResponse instead), so add it directly rather than switching this whole
    // builder chain to GetTransactionResponse.
    jsonObject.add("fields", gson.toJsonTree(sepTxn.fields))
    // Convert back to JSON string if needed
    val expectedJsonString = gson.toJson(jsonObject)

    JSONAssert.assertEquals(expectedJsonString, actual, true)
  }

  @Test
  fun `test SEP-6 transaction mapping omits fields and required info when unset`() {
    val sepTxn =
      PojoSep6Transaction().apply {
        id = UUID.randomUUID().toString()
        transactionId = this.id
        status = "pending_anchor"
        kind = "deposit"
        amountExpected = "100.0"
        amountIn = "100.0"
        amountInAsset = "USD"
        amountOut = "100.0"
        amountOutAsset = "USDC"
        feeDetails = FeeDetails("10.0", "USD")
        startedAt = Instant.now()
        updatedAt = Instant.now()
        fromAccount = "fromAccount"
        toAccount = "toAccount"
        webAuthAccount = "webAuthAccount"
        webAuthAccountMemo = "webAuthAccountMemo"
        requestAssetCode = "USDC"
        requestAssetIssuer = "issuer"
        type = "bank_account"
      }

    val actual =
      GsonUtils.getInstance()
        .toJson(TransactionMapper.toGetTransactionResponse(sepTxn, assertService))
    val actualJsonObject = gson.fromJson(actual, JsonObject::class.java)

    assertEquals(false, actualJsonObject.has("fields"))
    assertEquals(false, actualJsonObject.has("required_info_message"))
    assertEquals(false, actualJsonObject.has("required_info_updates"))
  }
}
