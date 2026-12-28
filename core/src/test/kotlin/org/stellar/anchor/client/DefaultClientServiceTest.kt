package org.stellar.anchor.client

import com.google.gson.JsonSyntaxException
import org.apache.commons.io.FilenameUtils
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.skyscreamer.jsonassert.JSONAssert
import org.skyscreamer.jsonassert.JSONCompareMode
import org.stellar.anchor.TestAccounts
import org.stellar.anchor.asset.DefaultAssetService
import org.stellar.anchor.client.DefaultClientService.gson

class DefaultClientServiceTest {
  @BeforeEach fun setup() {}

  @ParameterizedTest
  @ValueSource(strings = ["test_clients.yaml", "test_clients.json"])
  fun `test file format clients config loading and listing`(filename: String) {
    lateinit var dcs: DefaultClientService
    when (FilenameUtils.getExtension(filename)) {
      "yaml" -> dcs = DefaultClientService.fromYamlResourceFile(filename)
      "json" -> dcs = DefaultClientService.fromJsonResourceFile(filename)
    }

    // check listing function.
    val clients = dcs.getAllClients()
    Assertions.assertEquals(3, clients.size)
    JSONAssert.assertEquals(expectedAllClientsJson, gson.toJson(clients), JSONCompareMode.LENIENT)
  }

  @Test
  fun `test invalid file format`() {
    assertThrows<JsonSyntaxException> {
      DefaultAssetService.fromJsonResource("test_clients_file_format_not_valid.yaml.bad")
    }
  }

  private val expectedAllClientsJson =
    """
      [
        {
          "name": "referenceCustodial",
          "signing_keys": ["${TestAccounts.LEDGER_PAYMENT_DESTINATION}"]
        },
        {
          "name": "stellar_anchor_tests",
          "signing_keys": ["${TestAccounts.CUSTODIAL_SIGNING_KEY_2}"]
        },
        {
          "name": "reference",
          "domains": ["wallet-server:8092"],
          "callback_urls": {
            "sep6": "http://wallet-server:8092/sep6",
            "sep24": "http://wallet-server:8092/sep24",
            "sep31": "http://wallet-server:8092/sep31",
            "sep12": "http://wallet-server:8092/sep12"
          }
        }
      ]
    """
      .trimIndent()
}
