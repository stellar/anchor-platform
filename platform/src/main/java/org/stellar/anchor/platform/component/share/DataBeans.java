package org.stellar.anchor.platform.component.share;

import java.time.Clock;
import org.hibernate.cfg.MappingSettings;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.stellar.anchor.auth.NonceStore;
import org.stellar.anchor.platform.configurator.FlywayChecksumCompatibilityCallback;
import org.stellar.anchor.platform.data.*;
import org.stellar.anchor.platform.job.NonceCleanupJob;
import org.stellar.anchor.platform.observer.stellar.JdbcStellarPaymentStreamerCursorStore;
import org.stellar.anchor.platform.observer.stellar.PaymentObservingAccountStore;
import org.stellar.anchor.sep31.Sep31CustomerIdOwnerStore;
import org.stellar.anchor.sep38.Sep38QuoteStore;

@Configuration
public class DataBeans {
  @Bean
  FlywayChecksumCompatibilityCallback flywayChecksumCompatibilityCallback() {
    return new FlywayChecksumCompatibilityCallback();
  }

  /**
   * Hibernate reads and writes every JSON column through one JVM-wide Jackson mapper that keeps
   * each property name it parses until the process restarts. This replaces it, in every server that
   * builds the JPA layer (all four scan this package), with one that keeps none; see {@link
   * NonRetainingJsonFormatMapper}.
   */
  @Bean
  HibernatePropertiesCustomizer jsonFormatMapperCustomizer() {
    return properties ->
        properties.put(MappingSettings.JSON_FORMAT_MAPPER, new NonRetainingJsonFormatMapper());
  }

  @Bean
  JdbcSep6TransactionStore sep6TransactionStore(JdbcSep6TransactionRepo sep6TransactionRepo) {
    return new JdbcSep6TransactionStore(sep6TransactionRepo);
  }

  @Bean
  JdbcSep24TransactionStore sep24TransactionStore(JdbcSep24TransactionRepo sep24TransactionRepo) {
    return new JdbcSep24TransactionStore(sep24TransactionRepo);
  }

  @Bean
  JdbcSep31TransactionStore sep31TransactionStore(JdbcSep31TransactionRepo txnRepo) {
    return new JdbcSep31TransactionStore(txnRepo);
  }

  @Bean
  Sep38QuoteStore sep38QuoteStore(JdbcSep38QuoteRepo quoteRepo) {
    return new JdbcSep38QuoteStore(quoteRepo);
  }

  @Bean
  Sep31CustomerIdOwnerStore sep31CustomerIdOwnerStore(JdbcSep31CustomerIdOwnerRepo repo) {
    return new JdbcSep31CustomerIdOwnerStore(repo);
  }

  @Bean
  JdbcSep12CallbackStatusStore sep12CallbackStatusStore(JdbcSep12CallbackStatusRepo repo) {
    return new JdbcSep12CallbackStatusStore(repo, Clock.systemUTC());
  }

  @Bean
  JdbcStellarPaymentStreamerCursorStore stellarPaymentStreamerCursorStore(
      PaymentStreamerCursorRepo paymentStreamerCursorRepo) {
    return new JdbcStellarPaymentStreamerCursorStore(paymentStreamerCursorRepo);
  }

  @Bean
  public PaymentObservingAccountStore observingAccountStore(PaymentObservingAccountRepo repo) {
    return new PaymentObservingAccountStore(repo);
  }

  @Bean
  JdbcNonceStore nonceStore(JdbcNonceRepo nonceRepo) {
    return new JdbcNonceStore(nonceRepo);
  }

  // Registered here (rather than in PlatformServerBeans) and scheduling enabled on both
  // SepServer and PlatformServer: SEP-10's /auth traffic -- the nonce table's primary writer --
  // is served by SepServer, which can run standalone without a PlatformServer instance, so the
  // cleanup job must be reachable there too or SEP-server-only deployments never reap these rows.
  // A deployment that runs both servers in one process (e.g. `--sep-server --platform-server`)
  // ends up with two independently-scheduled instances of this job, each in its own Spring
  // context; both querying the same table is harmless (DELETE is idempotent, and this table is
  // small and indexed by expires_at), just mildly redundant -- an acceptable trade-off for the
  // job being reachable in every supported topology rather than only some.
  @Bean
  public NonceCleanupJob nonceCleanupJob(NonceStore nonceStore) {
    return new NonceCleanupJob(nonceStore, Clock.systemUTC());
  }
}
