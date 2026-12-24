package org.stellar.anchor.api.shared

import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.stellar.anchor.TestAccounts

class StellarTransactionTest {
  companion object {
    private const val stellarUSDC = "stellar:USDC:${TestAccounts.USDC_ISSUER}"
  }

  private val createdAt = Instant.now()
  private val mockPayment1 =
    StellarPayment.builder()
      .id("1111")
      .amount(Amount("100.0000", stellarUSDC))
      .paymentType(StellarPayment.Type.PAYMENT)
      .sourceAccount(TestAccounts.PAYMENT_SOURCE)
      .destinationAccount(TestAccounts.PAYMENT_DESTINATION)
      .build()
  private val mockPayment2 =
    StellarPayment.builder()
      .id("2222")
      .amount(Amount("200.0000", stellarUSDC))
      .paymentType(StellarPayment.Type.PAYMENT)
      .sourceAccount(TestAccounts.PAYMENT_SOURCE)
      .destinationAccount(TestAccounts.PAYMENT_DESTINATION)
      .build()
  private val mockPayment3 =
    StellarPayment.builder()
      .id("3333")
      .amount(Amount("300.0000", stellarUSDC))
      .paymentType(StellarPayment.Type.PAYMENT)
      .sourceAccount(TestAccounts.PAYMENT_SOURCE)
      .destinationAccount(TestAccounts.PAYMENT_DESTINATION)
      .build()

  @Test
  fun `test addOrUpdateTransactions with empty tx list`() {
    var txList: List<StellarTransaction>? = null

    txList =
      StellarTransaction.addOrUpdateTransactions(
        txList,
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    val wantTxList =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    assertEquals(wantTxList, txList)
  }

  @Test
  fun `test addOrUpdateTransactions with existing identical tx`() {
    var txList: List<StellarTransaction>? =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    txList =
      StellarTransaction.addOrUpdateTransactions(
        txList,
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    val wantTxList =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    assertEquals(wantTxList, txList)
  }

  @Test
  fun `test addOrUpdateTransactions updating existing tx and payment`() {
    var txList: List<StellarTransaction>? =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .payments(listOf(StellarPayment.builder().id("1111").build()))
          .build()
      )

    txList =
      StellarTransaction.addOrUpdateTransactions(
        txList,
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    val wantTxList =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    assertEquals(wantTxList, txList)
  }

  @Test
  fun `test addOrUpdateTransactions updating existing tx by adding 2 payments`() {
    var txList: List<StellarTransaction>? =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1))
          .build()
      )

    txList =
      StellarTransaction.addOrUpdateTransactions(
        txList,
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment2, mockPayment3))
          .build()
      )

    val wantTxList =
      listOf(
        StellarTransaction.builder()
          .id("2b862ac297c93e2db43fc58d407cc477396212bce5e6d5f61789f963d5a11300")
          .memo("my-memo")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment1, mockPayment2, mockPayment3))
          .build()
      )

    assertEquals(wantTxList, txList)
  }

  @Test
  fun `test addOrUpdateTransactions by adding 2 tx`() {
    var txList: List<StellarTransaction>? =
      listOf(
        StellarTransaction.builder()
          .id("A")
          .payments(listOf(StellarPayment.builder().id("1111").build()))
          .build()
      )

    txList =
      StellarTransaction.addOrUpdateTransactions(
        txList,
        StellarTransaction.builder()
          .id("B")
          .memo("my-memo-b")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment2))
          .build(),
        StellarTransaction.builder()
          .id("C")
          .memo("my-memo-c")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment3))
          .build()
      )

    val wantTxList =
      listOf(
        StellarTransaction.builder()
          .id("A")
          .payments(listOf(StellarPayment.builder().id("1111").build()))
          .build(),
        StellarTransaction.builder()
          .id("B")
          .memo("my-memo-b")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment2))
          .build(),
        StellarTransaction.builder()
          .id("C")
          .memo("my-memo-c")
          .memoType("text")
          .createdAt(createdAt)
          .envelope("here_comes_the_envelope")
          .payments(listOf(mockPayment3))
          .build()
      )

    assertEquals(wantTxList, txList)
  }
}
