package org.stellar.anchor.platform.config;

import static java.lang.String.*;
import static org.stellar.anchor.platform.utils.ResourceHelper.*;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import java.io.IOException;
import lombok.Data;
import org.jetbrains.annotations.NotNull;
import org.springframework.validation.Errors;
import org.springframework.validation.Validator;
import org.stellar.anchor.config.event.*;

@Data
public class PropertyQueueConfig implements QueueConfig, Validator {
  QueueType type;
  KafkaConfig kafka;

  @Override
  public boolean supports(@NotNull Class<?> clazz) {
    return PropertyQueueConfig.class.isAssignableFrom(clazz);
  }

  @Override
  public void validate(@NotNull Object target, @NotNull Errors errors) {
    PropertyQueueConfig config = (PropertyQueueConfig) target;
    if (config.getType() == null) {
      errors.reject(
          "queue-type-empty", "queue.type is not defined. Please specify the type: KAFKA");
      return;
    }

    switch (config.getType()) {
      case KAFKA:
        validateKafka(config, errors);
        break;
      default:
        errors.reject("invalidType-queue-type", "queue.type must be 'KAFKA'");
    }
  }

  void validateKafka(PropertyQueueConfig config, Errors errors) {
    if (config.getKafka() == null) {
      errors.reject(
          "queue-kafka-empty",
          "queue.kafka is not defined. Please specify the Kafka configuration.");
    } else {
      KafkaConfig kafkaConfig = config.getKafka();
      if (isEmpty(kafkaConfig.getBootstrapServer())) {
        errors.reject(
            "kafka-bootstrap-server-empty",
            "queue.kafka.bootstrap_server is not defined. Please specify the Kafka bootstrap server.");
      }
      if (kafkaConfig.getRetries() < 0) {
        errors.reject(
            "kafka-retries-invalid", "queue.kafka.retries must be greater than or equal to 0.");
      }

      if (kafkaConfig.getLingerMs() < 0) {
        errors.reject(
            "kafka-linger-ms-invalid", "queue.kafka.linger_ms must be greater than or equal to 0.");
      }

      if (kafkaConfig.getBatchSize() <= 0) {
        errors.reject("kafka-batch-size-invalid", "queue.kafka.batch_size must be greater than 0.");
      }

      if (kafkaConfig.getPollTimeoutSeconds() <= 0) {
        errors.reject(
            "kafka-poll-timeout-seconds-invalid",
            "queue.kafka.poll_timeout_seconds must be greater than 0.");
      }

      if (kafkaConfig.getSecurityProtocol() == null) {
        errors.reject(
            "kafka-security-protocol-empty", "queue.kafka.security_protocol must be defined.");
      }

      if (kafkaConfig.getSecurityProtocol() == KafkaConfig.SecurityProtocol.SASL_PLAINTEXT) {
        if (kafkaConfig.getSaslMechanism() == null) {
          errors.reject(
              "kafka-sasl-mechanism-empty",
              "events.queue.kafka.sasl_mechanism must be defined when queue.kafka.security_protocol is SASL_PLAINTEXT.");
        }
      }

      if (Boolean.FALSE.equals(kafkaConfig.getSslVerifyCert())) {
        errors.reject(
            "kafka-ssl-verify-cert-false",
            "events.queue.kafka.ssl_verify_cert cannot be false: without certificate and host name"
                + " checks anyone on the network path to the broker can read and change the events."
                + " To trust a private certificate authority, set"
                + " events.queue.kafka.ssl_truststore_location.");
      }

      if (kafkaConfig.getSecurityProtocol() == KafkaConfig.SecurityProtocol.SASL_SSL) {
        if (kafkaConfig.getSaslMechanism() == null) {
          errors.reject(
              "kafka-sasl-mechanism-empty",
              "events.queue.kafka.sasl_mechanism must be defined when queue.kafka.security_protocol is SASL_SSL.");
        }
        if (isEmpty(kafkaConfig.getSslKeystoreLocation())) {
          errors.reject(
              "kafka-ssl-keystore-location-empty",
              "queue.kafka.ssl_keystore_location must be defined if queue.kafka.security_protocol is SASL_SSL.");
        } else {
          try {
            findFileThenResource(kafkaConfig.getSslKeystoreLocation());
          } catch (IOException e) {
            errors.reject(
                "kafka-ssl-keystore-location-not-found",
                format(
                    "queue.kafka.ssl_keystore_location file \"%s\" not found.",
                    kafkaConfig.getSslKeystoreLocation()));
          }
        }
        // Without a truststore, Kafka verifies the broker against the JVM default trust store.
        if (!isEmpty(kafkaConfig.getSslTruststoreLocation())) {
          try {
            findFileThenResource(kafkaConfig.getSslTruststoreLocation());
          } catch (IOException e) {
            errors.reject(
                "kafka-ssl-truststore-location-not-found",
                format(
                    "queue.kafka.ssl_truststore_location file \"%s\" not found.",
                    kafkaConfig.getSslTruststoreLocation()));
          }
        }
      }
    }
  }
}
