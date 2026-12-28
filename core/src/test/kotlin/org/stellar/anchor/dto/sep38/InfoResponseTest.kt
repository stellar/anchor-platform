package org.stellar.anchor.dto.sep38

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.api.asset.AssetInfo
import org.stellar.anchor.api.asset.Sep38Info
import org.stellar.anchor.api.sep.sep38.InfoResponse
import org.stellar.anchor.asset.DefaultAssetService

class InfoResponseTest {
  private lateinit var assets: List<AssetInfo>

  @BeforeEach
  fun setUp() {
    val rjas = DefaultAssetService.fromJsonResource("test_assets.json")
    assets = rjas.getAssets()
    assertEquals(4, assets.size)
  }

  @Test
  fun `test the InfoResponse construction`() {
    val infoResponse = InfoResponse(assets)
    assertEquals(4, infoResponse.assets.size)

    val assetMap = HashMap<String, InfoResponse.Asset>()
    infoResponse.assets.forEach { assetMap[it.asset] = it }
    assertEquals(4, assetMap.size)

    val stellarUSDC = assetMap["stellar:USDC:${TestAccounts.USDC_ISSUER}"]
    assertNotNull(stellarUSDC)
    assertNull(stellarUSDC!!.countryCodes)
    assertNull(stellarUSDC.sellDeliveryMethods)
    assertNull(stellarUSDC.buyDeliveryMethods)
    var wantAssets =
      listOf("iso4217:USD", "stellar:JPYC:${TestAccounts.CIRCLE_USDC_ISSUER_TESTNET}")
    assertTrue(stellarUSDC.exchangeableAssetNames.containsAll(wantAssets))
    assertTrue(wantAssets.containsAll(stellarUSDC.exchangeableAssetNames))

    val stellarJPYC = assetMap["stellar:JPYC:${TestAccounts.CIRCLE_USDC_ISSUER_TESTNET}"]
    assertNotNull(stellarJPYC)
    assertNull(stellarJPYC!!.countryCodes)
    assertNull(stellarJPYC.sellDeliveryMethods)
    assertNull(stellarJPYC.buyDeliveryMethods)
    wantAssets = listOf("iso4217:USD", "stellar:USDC:${TestAccounts.USDC_ISSUER}")
    assertTrue(stellarJPYC.exchangeableAssetNames.containsAll(wantAssets))
    assertTrue(wantAssets.containsAll(stellarJPYC.exchangeableAssetNames))

    val fiatUSD = assetMap["iso4217:USD"]
    assertNotNull(fiatUSD)
    assertEquals(listOf("US"), fiatUSD!!.countryCodes)
    val wantSellDeliveryMethod =
      Sep38Info.DeliveryMethod("WIRE", "Send USD directly to the Anchor's bank account.")
    assertEquals(listOf(wantSellDeliveryMethod), fiatUSD.sellDeliveryMethods)
    val wantBuyDeliveryMethod =
      Sep38Info.DeliveryMethod("WIRE", "Have USD sent directly to your bank account.")
    assertEquals(listOf(wantBuyDeliveryMethod), fiatUSD.buyDeliveryMethods)
    wantAssets =
      listOf(
        "stellar:JPYC:${TestAccounts.CIRCLE_USDC_ISSUER_TESTNET}",
        "stellar:USDC:${TestAccounts.USDC_ISSUER}"
      )
    assertTrue(fiatUSD.exchangeableAssetNames.containsAll(wantAssets))
    assertTrue(wantAssets.containsAll(fiatUSD.exchangeableAssetNames))

    val stellarNative = assetMap["stellar:native"]
    assertNotNull(stellarNative)
    assertNull(stellarNative!!.countryCodes)
    assertNull(stellarNative.sellDeliveryMethods)
    assertNull(stellarNative.buyDeliveryMethods)
    wantAssets = listOf("stellar:USDC:${TestAccounts.USDC_ISSUER}")
    assertTrue(stellarNative.exchangeableAssetNames.containsAll(wantAssets))
    assertTrue(wantAssets.containsAll(stellarNative.exchangeableAssetNames))
  }
}
