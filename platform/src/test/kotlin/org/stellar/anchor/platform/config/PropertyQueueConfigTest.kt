package org.stellar.anchor.platform.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.validation.BindException
import org.springframework.validation.Errors
import org.stellar.anchor.config.event.QueueConfig.QueueType
import org.stellar.anchor.platform.config.KafkaConfig.SaslMechanism.PLAIN
import org.stellar.anchor.platform.config.KafkaConfig.SecurityProtocol.PLAINTEXT
import org.stellar.anchor.platform.config.KafkaConfig.SecurityProtocol.SASL_SSL

class PropertyQueueConfigTest {
  private lateinit var configs: PropertyQueueConfig
  private lateinit var errors: Errors

  @BeforeEach
  fun setUp() {
    configs = PropertyQueueConfig()
    configs.type = QueueType.KAFKA
    configs.kafka = KafkaConfig()
    configs.kafka.bootstrapServer = "localhost:9092"
    configs.kafka.retries = 0
    configs.kafka.lingerMs = 100
    configs.kafka.batchSize = 10
    configs.kafka.pollTimeoutSeconds = 1
    configs.kafka.securityProtocol = PLAINTEXT

    errors = BindException(configs, "config")
  }

  @Test
  fun `test invalid null type`() {
    configs.type = null
    configs.validate(configs, errors)

    assertEquals(1, errors.errorCount)
    assertErrorCode(errors, "queue-type-empty")
    // QUEUE-03
    assertEquals(
      "queue.type is not defined. Please specify the type: KAFKA",
      errors.allErrors[0].defaultMessage
    )
  }

  @ParameterizedTest
  @ValueSource(strings = [""])
  @NullSource
  fun `test empty bootstrap servers`(bootstrapServer: String?) {
    configs.kafka.bootstrapServer = null
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-bootstrap-server-empty")
  }

  @Test
  fun `test bad retries`() {
    configs.kafka.retries = -1
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-retries-invalid")
  }

  @ParameterizedTest
  @ValueSource(ints = [-1, -100])
  fun `test bad linger ms`(lingerMs: Int) {
    configs.kafka.lingerMs = lingerMs
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-linger-ms-invalid")
  }

  @ParameterizedTest
  @ValueSource(ints = [0, -1])
  fun `test bad batch size`(batchSize: Int) {
    configs.kafka.batchSize = batchSize
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-batch-size-invalid")
  }

  @ParameterizedTest
  @ValueSource(ints = [0, -1])
  fun `test bad poll timeout`() {
    configs.kafka.pollTimeoutSeconds = -1
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-poll-timeout-seconds-invalid")
  }

  @ParameterizedTest
  @ValueSource(strings = [""])
  @NullSource
  fun `test invalid keystore`(sslKeystoreLocation: String?) {
    configs.kafka.saslMechanism = PLAIN
    configs.kafka.securityProtocol = SASL_SSL
    configs.kafka.sslKeystoreLocation = sslKeystoreLocation
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-ssl-keystore-location-empty")
  }

  @Test
  fun `test keystore not found()`() {
    configs.kafka.saslMechanism = PLAIN
    configs.kafka.securityProtocol = SASL_SSL
    configs.kafka.sslKeystoreLocation = "non-existent-keystore.jks"
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, "kafka-ssl-keystore-location-not-found")
  }

  // KTLS-03: an empty truststore location is allowed (JVM default trust store).
  @ParameterizedTest
  @ValueSource(strings = [""])
  @NullSource
  fun `test empty truststore is allowed`(sslTruststoreLocation: String?) {
    configs.kafka.saslMechanism = PLAIN
    configs.kafka.securityProtocol = SASL_SSL
    configs.kafka.sslKeystoreLocation = "classpath:secrets/keystore.jks"
    configs.kafka.sslTruststoreLocation = sslTruststoreLocation
    configs.validate(configs, errors)

    assertFalse(errors.allErrors.any { it.code == "kafka-ssl-truststore-location-empty" })
    assertFalse(errors.allErrors.any { it.code == "kafka-ssl-truststore-location-not-found" })
  }

  // KTLS-01: the opt-out is refused, whatever the protocol.
  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(KafkaConfig.SecurityProtocol::class)
  fun `test ssl_verify_cert false is refused`(protocol: KafkaConfig.SecurityProtocol) {
    configs.kafka.saslMechanism = PLAIN
    configs.kafka.securityProtocol = protocol
    configs.kafka.sslVerifyCert = false
    configs.validate(configs, errors)

    assertErrorCode(errors, "kafka-ssl-verify-cert-false")
    val message =
      errors.allErrors.first { it.code == "kafka-ssl-verify-cert-false" }.defaultMessage!!
    assertTrue(message.contains("ssl_verify_cert"), message)
  }

  @Test
  fun `test ssl_verify_cert true is accepted`() {
    configs.kafka.sslVerifyCert = true
    configs.validate(configs, errors)

    assertFalse(errors.allErrors.any { it.code == "kafka-ssl-verify-cert-false" })
  }

  @Test
  fun `test truststore not found()`() {
    configs.kafka.saslMechanism = PLAIN
    configs.kafka.securityProtocol = SASL_SSL
    configs.kafka.sslKeystoreLocation = "classpath:secrets/keystore.jks"
    configs.kafka.sslTruststoreLocation = "non-existent-truststore.jks"
    configs.validate(configs, errors)

    assertTrue(1 <= errors.errorCount)
    assertErrorCode(errors, 0, "kafka-ssl-truststore-location-not-found")
  }
}
