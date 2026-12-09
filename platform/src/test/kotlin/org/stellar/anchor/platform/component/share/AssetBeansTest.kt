package org.stellar.anchor.platform.component.share

import io.mockk.every
import io.mockk.mockk
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.config.StellarNetworkConfig
import org.stellar.anchor.ledger.Horizon
import org.stellar.anchor.ledger.ResponseSizeLimitInterceptor
import org.stellar.anchor.ledger.StellarRpc
import org.stellar.anchor.platform.observer.stellar.SacToAssetMapper
import org.stellar.sdk.SorobanServer

class AssetBeansTest {
  private fun sorobanServerOf(mapper: SacToAssetMapper): SorobanServer {
    val field = SacToAssetMapper::class.java.getDeclaredField("sorobanServer")
    field.isAccessible = true
    return field.get(mapper) as SorobanServer
  }

  @Test
  fun `sacToAssetMapper reuses the ledger client's SorobanServer when the ledger client is RPC`() {
    val stellarRpc = StellarRpc("https://rpc.example.org")

    val mapper = AssetBeans().sacToAssetMapper(mockk(relaxed = true), stellarRpc)

    assertSame(stellarRpc.sorobanServer, sorobanServerOf(mapper))
  }

  @Test
  fun `sacToAssetMapper builds a plain SorobanServer when the ledger client is not RPC`() {
    val config =
      mockk<StellarNetworkConfig> {
        every { rpcUrl } returns "https://rpc.example.org"
        every { maxResponseBytes } returns StellarNetworkConfig.DEFAULT_MAX_RESPONSE_BYTES
      }

    val mapper = AssetBeans().sacToAssetMapper(config, mockk<Horizon>())

    assertNotNull(sorobanServerOf(mapper))
  }

  // S45SIM-14
  @Test
  fun `sacToAssetMapper bounds the answers of the SorobanServer it builds when the ledger client is not RPC`() {
    val limit = 2048L
    val latestLedger =
      """{"jsonrpc":"2.0","id":"1","result":{"id":"abc","protocolVersion":22,"sequence":100}}"""
    MockWebServer().use { server ->
      server.start()
      val config =
        mockk<StellarNetworkConfig> {
          every { rpcUrl } returns server.url("/").toString()
          every { maxResponseBytes } returns limit
        }
      val sorobanServer = sorobanServerOf(AssetBeans().sacToAssetMapper(config, mockk<Horizon>()))

      server.enqueue(MockResponse().setBody(latestLedger.padEnd(limit.toInt())))
      assertEquals(100, sorobanServer.latestLedger.sequence.toInt())

      server.enqueue(MockResponse().setBody(latestLedger.padEnd(limit.toInt() + 1)))
      val ex = assertThrows<RuntimeException> { sorobanServer.latestLedger }
      assertEquals(limit, ResponseSizeLimitInterceptor.findRefusal(ex)!!.limit)
    }
  }
}
