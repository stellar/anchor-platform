package org.stellar.anchor.platform.service

import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.asset.AssetService
import org.stellar.anchor.platform.data.JdbcSep24Transaction
import org.stellar.anchor.platform.utils.PlatformTransactionHelper

/**
 * ANCHOR-1669 (HackerOne #4294093), SEPLIST-06. `more_info_url` builds the Platform API response of
 * a transaction only to read the configured `txn_fields` from it.
 */
@ExtendWith(LockAndMockTest::class)
class UrlConstructorHelperTest {
  private val assetService = mockk<AssetService>(relaxed = true)

  private fun txn() =
    JdbcSep24Transaction().apply {
      transactionId = "txn_123"
      kind = "deposit"
      status = "incomplete"
    }

  @Test
  @LockAndMockStatic([PlatformTransactionHelper::class])
  fun `a null field list leaves the data unchanged and builds no platform response`() {
    val data = mutableMapOf("lang" to "en")

    UrlConstructorHelper.addTxnFields(assetService, data, txn(), null)

    assertEquals(mapOf("lang" to "en"), data)
    verify(exactly = 0) { PlatformTransactionHelper.toGetTransactionResponse(any(), any()) }
  }

  @Test
  @LockAndMockStatic([PlatformTransactionHelper::class])
  fun `an empty field list leaves the data unchanged and builds no platform response`() {
    val data = mutableMapOf("lang" to "en")

    UrlConstructorHelper.addTxnFields(assetService, data, txn(), emptyList())

    assertEquals(mapOf("lang" to "en"), data)
    verify(exactly = 0) { PlatformTransactionHelper.toGetTransactionResponse(any(), any()) }
  }

  @Test
  fun `a configured field is still added`() {
    val data = mutableMapOf("lang" to "en")

    UrlConstructorHelper.addTxnFields(assetService, data, txn(), listOf("kind", "status"))

    assertEquals(mapOf("lang" to "en", "kind" to "DEPOSIT", "status" to "incomplete"), data)
  }
}
