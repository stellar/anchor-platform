package org.stellar.anchor.api.shared

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.stellar.anchor.TestAccounts

class StellarPaymentTest {
  companion object {
    private const val stellarUSDC = "stellar:USDC:${TestAccounts.USDC_ISSUER}"
  }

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
  fun `test addOrUpdatePayments with empty payment list`() {
    var paymentList: List<StellarPayment>? = null

    paymentList = StellarPayment.addOrUpdatePayments(paymentList, mockPayment1)

    val wantPaymentList = listOf(mockPayment1)

    assertEquals(wantPaymentList, paymentList)
  }

  @Test
  fun `test addOrUpdatePayments with existing identical payment`() {
    var paymentList: List<StellarPayment>? = listOf(mockPayment1)

    paymentList = StellarPayment.addOrUpdatePayments(paymentList, mockPayment1)

    val wantPaymentList = listOf(mockPayment1)

    assertEquals(wantPaymentList, paymentList)
  }

  @Test
  fun `test addOrUpdatePayments updating existing payment`() {
    // mockPayment1 with incomplete information:
    var paymentList: List<StellarPayment>? = listOf(StellarPayment.builder().id("1111").build())

    paymentList = StellarPayment.addOrUpdatePayments(paymentList, mockPayment1)

    val wantPaymentList = listOf(mockPayment1)

    assertEquals(wantPaymentList, paymentList)
  }

  @Test
  fun `test addOrUpdatePayments adding 2 payments`() {
    var paymentList: List<StellarPayment>? = listOf(mockPayment1)

    paymentList = StellarPayment.addOrUpdatePayments(paymentList, mockPayment2, mockPayment3)

    val wantPaymentList = listOf(mockPayment1, mockPayment2, mockPayment3)

    assertEquals(wantPaymentList, paymentList)
  }
}
