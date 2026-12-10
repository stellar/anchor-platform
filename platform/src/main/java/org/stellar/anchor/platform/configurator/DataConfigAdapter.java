package org.stellar.anchor.platform.configurator;

import static org.stellar.anchor.util.Log.error;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.stellar.anchor.api.exception.InvalidConfigException;
import org.stellar.anchor.platform.config.PropertySecretConfig;
import org.stellar.anchor.util.Log;

/**
 * This adapter manages Spring datasource and jpa configurations accoring to the config map. The
 * following lists Spring data configurations that we manage based on: <a
 * href="https://docs.spring.io/spring-boot/docs/current/reference/html/application-properties.html">https://docs.spring.io/spring-boot/docs/current/reference/html/application-properties.html</a>
 *
 * <p>Spring Datasource:
 *
 * <pre>
 * spring.datasource.driver-class-name:            The JDBC driver class name
 * spring.datasource.name:                         Datasource name to use if "generate-unique-name" is false. Defaults to "testdb" when using an embedded database, otherwise null.
 * spring.datasource.type:                         Fully qualified name of the connection pool implementation to use. By default, it is auto-detected from the classpath.
 * spring.datasource.url:                          JDBC URL of the database.
 * spring.datasource.username:                     Login username of the database.
 * spring.datasource.password:                     Login password of the database.
 * spring.datasource.generate-unique-name:         Whether to generate a random datasource name.
 * </pre>
 *
 * Spring Connection Pool Management
 *
 * <pre>
 * spring.datasource.hikari.connection-timeout = 20000 # maximum number of milliseconds that a client will wait for a connection
 * spring.datasource.hikari.minimum-idle= 10           # minimum number of idle connections maintained by HikariCP in a connection pool
 * spring.datasource.hikari.maximum-pool-size= 10      # maximum pool size
 * spring.datasource.hikari.idle-timeout=10000         # maximum idle time for connection
 * spring.datasource.hikari.max-lifetime= 1000         # maximum lifetime in milliseconds of a connection in the pool after it is closed.
 * spring.datasource.hikari.auto-commit =true          # default auto-commit behavior.
 * </pre>
 *
 * Spring JPA.
 *
 * <pre>
 * spring.jpa.database: 	                           Target database to operate on, auto-detected by default. Can be alternatively set using the "databasePlatform" property.
 * spring.jpa.database-platform:                       Name of the target database to operate on, auto-detected by default. Can be alternatively set using the "Database" enum.
 * spring.jpa.defer-datasource-initialization:         Whether to defer DataSource initialization until after any EntityManagerFactory beans have been created and initialized.: false
 * spring.jpa.generate-ddl:                            Whether to initialize the schema on startup. : false
 * spring.jpa.hibernate.ddl-auto:                      DDL mode. This is actually a shortcut for the "hibernate.hbm2ddl.auto" property. Defaults to "create-drop" when using an embedded database and no schema manager was detected. Otherwise, defaults to "none".
 * spring.jpa.hibernate.naming.implicit-strategy:      Fully qualified name of the implicit naming strategy.
 * spring.jpa.hibernate.naming.physical-strategy:      Fully qualified name of the physical naming strategy.
 * spring.jpa.hibernate.use-new-id-generator-mappings: Whether to use Hibernate's newer IdentifierGenerator for AUTO, TABLE and SEQUENCE. This is actually a shortcut for the "hibernate.id.new_generator_mappings" property. When not specified will default to "true".
 * spring.jpa.mapping-resources:                       Mapping resources (equivalent to "mapping-file" entries in persistence.xml).
 * spring.jpa.open-in-view:                            Register OpenEntityManagerInViewInterceptor. Binds a JPA EntityManager to the thread for the entire processing of the request. : false
 * spring.jpa.show-sql:                                Show SQL : false
 * </pre>
 */
public class DataConfigAdapter extends SpringConfigAdapter {
  public static final String DATABASE_H2 = "h2";
  public static final String DATABASE_SQLITE = "sqlite";
  public static final String DATABASE_AURORA = "aurora";
  public static final String DATABASE_POSTGRES = "postgres";
  static final String DEFAULT_SSL_MODE = "prefer";
  static final String POOL_DRIVER_PROPERTIES = "spring.datasource.hikari.data-source-properties";

  static final String POOL_JDBC_URL = "spring.datasource.hikari.jdbc-url";
  static final String POOL_DATA_SOURCE_CLASS_NAME =
      "spring.datasource.hikari.data-source-class-name";
  static final String POOL_DATA_SOURCE_JNDI = "spring.datasource.hikari.data-source-jndi";

  /** The `sslmode` values of the PostgreSQL JDBC driver. */
  static final List<String> SSL_MODES =
      List.of("disable", "allow", "prefer", "require", "verify-ca", "verify-full");

  final List<String> allFields =
      Arrays.asList(
          "spring.datasource.driver-class-name",
          "spring.datasource.name",
          "spring.datasource.type",
          "spring.datasource.url",
          "spring.datasource.username",
          "spring.datasource.password",
          "spring.datasource.generate-unique-name",
          "spring.datasource.hikari.connection-timeout ",
          "spring.datasource.hikari.minimum-idle",
          "spring.datasource.hikari.maximum-pool-size",
          "spring.datasource.hikari.idle-timeout",
          "spring.datasource.hikari.max-lifetime",
          "spring.datasource.hikari.auto-commit ",
          "spring.jpa.database",
          "spring.jpa.database-platform",
          "spring.jpa.defer-datasource-initialization",
          "spring.jpa.generate-ddl",
          "spring.jpa.hibernate.use-new-id-generator-mappings",
          "spring.jpa.open-in-view",
          "spring.jpa.show-sql",
          "spring.flyway.enabled");

  @Override
  void updateSpringEnv(ConfigMap config) throws InvalidConfigException {
    // Set our default value to start with
    setSpringDataDefaults();

    //
    // The following code block purposely kept long for easier understanding of how the Spring
    // database configurations are set.
    //
    String type = config.getString("data.type").toLowerCase();
    switch (type) {
      case DATABASE_H2:
        set("spring.datasource.driver-class-name", "org.h2.Driver");
        set("spring.datasource.embedded-database-connection", "H2");
        set("spring.datasource.name", "anchor-platform");
        set("spring.datasource.url", constructH2Url(config));
        set("spring.jpa.properties.hibernate.dialect", "org.hibernate.dialect.H2Dialect");
        break;
      case DATABASE_SQLITE:
        set("spring.datasource.driver-class-name", "org.sqlite.JDBC");
        set("spring.datasource.name", "anchor-platform");
        set(
            "spring.jpa.properties.hibernate.dialect",
            "org.stellar.anchor.platform.sqlite.SQLiteDialect");
        set("spring.jpa.generate-ddl", true);
        set("spring.jpa.hibernate.ddl-auto", "update");
        set("spring.datasource.url", constructSQLiteUrl(config));
        set(
            "spring.datasource.username",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME));
        set(
            "spring.datasource.password",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD));
        break;
      case DATABASE_AURORA:
        set("spring.datasource.driver-class-name", "org.postgresql.Driver");
        set("spring.datasource.name", "anchor-platform");
        set("spring.jpa.properties.hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        set(
            "spring.datasource.hikari.max-lifetime",
            840000); // 14 minutes because IAM tokens are valid for 15 min
        set("spring.datasource.url", constructPostgressUrl(config));
        set(
            "spring.datasource.username",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME));
        set(
            "spring.datasource.password",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD));
        configureFlyway(config);
        break;
      case DATABASE_POSTGRES:
        set("spring.datasource.driver-class-name", "org.postgresql.Driver");
        set("spring.datasource.name", "anchor-platform");
        set("spring.jpa.properties.hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        set("spring.datasource.url", constructPostgressUrl(config));
        set(
            "spring.datasource.username",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME));
        set(
            "spring.datasource.password",
            SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD));
        configureFlyway(config);
        break;
      default:
        Log.errorF("Invalid config[data.type]={}", type);
        throw new InvalidConfigException(String.format("Invalid config[data.type]=%s", type));
    }

    checkIfAllFieldsAreSet();
  }

  private void configureFlyway(ConfigMap config) {
    if (config.getString("data.flyway_enabled", "").equalsIgnoreCase("true")) {
      set("spring.flyway.enabled", true);
      set("spring.flyway.locations", "classpath:/db/migration");
      set(
          "spring.flyway.user",
          SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME));
      set(
          "spring.flyway.password",
          SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD));
      set("spring.flyway.url", constructPostgressUrl(config));
      set("spring.flyway.validate-migration-naming", true);
      boolean baselineOnMigrate =
          config.getString("data.flyway_baseline_on_migrate").equalsIgnoreCase("true");
      if (baselineOnMigrate) {
        set("spring.flyway.baseline-on-migrate", true);
        set("spring.flyway.baseline-version", "0");
      }
    } else {
      set("spring.jpa.generate-ddl", true);
      set("spring.jpa.hibernate.ddl-auto", "update");
    }
  }

  private String constructPostgressUrl(ConfigMap config) {
    String schema = config.getString("data.schema");
    if (isEmpty(schema)) {
      schema = "public";
    }
    String url =
        String.format(
            "jdbc:postgresql://%s/%s?currentSchema=%s&sslmode=%s",
            config.getString("data.server"),
            encode(config.getString("data.database")),
            encode(schema),
            encode(sslMode(config)));
    String rootCert = config.getString("data.ssl_root_cert");
    if (!isEmpty(rootCert)) {
      // A path reads better with its slashes; a slash inside a query value cannot start a
      // parameter.
      url += "&sslrootcert=" + encode(rootCert).replace("%2F", "/");
    }
    return url;
  }

  /** The `sslmode` of the database connection: `data.ssl_mode` in lower case, `prefer` if unset. */
  private String sslMode(ConfigMap config) {
    String mode = config.getString("data.ssl_mode");
    return isEmpty(mode) || mode.isBlank()
        ? DEFAULT_SSL_MODE
        : mode.trim().toLowerCase(Locale.ROOT);
  }

  /**
   * Percent-encodes a value of the database URL so that it stays one value: the driver decodes the
   * path and the query values it reads, so a `&`, `=`, `?` or `#` in an operator's value cannot
   * start another parameter.
   */
  private static String encode(String value) {
    return URLEncoder.encode(String.valueOf(value), StandardCharsets.UTF_8);
  }

  private String constructSQLiteUrl(ConfigMap config) {
    return String.format("jdbc:sqlite:%s.db", config.getString("data.database"));
  }

  private String constructH2Url(ConfigMap config) {
    return "jdbc:h2:mem:anchor-platform";
  }

  /**
   * Refuses a datasource URL, or a pool setting, that the operator set outside the `data.*`
   * configuration and that would stop the TLS settings of `data.*` from applying to every
   * connection:
   *
   * <ul>
   *   <li>`spring.datasource.url`, `spring.flyway.url` and `spring.datasource.hikari.jdbc-url` with
   *       a value different from the URL built from `data.*`. This adapter's own properties take
   *       precedence in the Spring environment, so the first two would be replaced without a word,
   *       together with the TLS mode they carry; the pool would use the third while the start-up
   *       check and Flyway use the built URL.
   *   <li>`spring.datasource.hikari.data-source-class-name` and `data-source-jndi`, which make the
   *       pool build its data source without looking at the URL at all.
   *   <li>`currentSchema` and every `ssl*` key under
   *       `spring.datasource.hikari.data-source-properties`. The driver gives the built URL
   *       priority over the pool's properties, and the built URL always carries `sslmode` and
   *       `currentSchema`, so the operator's value would be ignored for the pool and the start-up
   *       check and Flyway would not read it at all.
   * </ul>
   *
   * Every property is read through Spring's own {@link Binder}, over the property sources without
   * the one this adapter added, so any spelling that Spring binds to the property (letter case,
   * `data-source` or `dataSource`, environment variable) is seen. The messages name the property
   * and never print its value, which can carry a password.
   */
  @Override
  void preValidate(Environment environment, ConfigMap config) throws InvalidConfigException {
    String type = config.getString("data.type", DATABASE_H2).toLowerCase(Locale.ROOT);
    if (!type.equals(DATABASE_AURORA) && !type.equals(DATABASE_POSTGRES)) {
      return;
    }
    String built = constructPostgressUrl(config);
    try {
      Binder binder = operatorBinder(environment);
      for (String key : List.of("spring.datasource.url", "spring.flyway.url")) {
        String operatorValue = binder.bind(key, String.class).orElse(null);
        if (!isEmpty(operatorValue) && !operatorValue.equals(built)) {
          refuse(
              String.format(
                  "The property %s is set outside the data.* configuration and differs from the "
                      + "database URL built from it, so it would be replaced and its TLS settings "
                      + "ignored. Remove it and set data.ssl_mode and data.ssl_root_cert instead.",
                  key));
        }
      }
      String jdbcUrl = binder.bind(POOL_JDBC_URL, String.class).orElse(null);
      if (!isEmpty(jdbcUrl) && !jdbcUrl.equals(built)) {
        refuse(
            String.format(
                "The property %s is set outside the data.* configuration and differs from the "
                    + "database URL built from it, so the connection pool and the start-up check "
                    + "would use different URLs. Remove it and set data.ssl_mode and "
                    + "data.ssl_root_cert instead.",
                POOL_JDBC_URL));
      }
      for (String key : List.of(POOL_DATA_SOURCE_CLASS_NAME, POOL_DATA_SOURCE_JNDI)) {
        if (!isEmpty(binder.bind(key, String.class).orElse(null))) {
          refuse(
              String.format(
                  "The property %s is set outside the data.* configuration. With it the "
                      + "connection pool is created without the database URL built from data.*, so "
                      + "data.ssl_mode and data.ssl_root_cert would not apply to it. Remove it "
                      + "instead.",
                  key));
        }
      }
      Map<String, String> poolProperties =
          binder
              .bind(POOL_DRIVER_PROPERTIES, Bindable.mapOf(String.class, String.class))
              .orElse(Map.of());
      for (Map.Entry<String, String> property : poolProperties.entrySet()) {
        String name = property.getKey().toLowerCase(Locale.ROOT);
        boolean tlsOrSchema = name.startsWith("ssl") || name.equals("currentschema");
        if (tlsOrSchema && !isEmpty(property.getValue())) {
          refuse(
              String.format(
                  "The property %s.%s is set outside the data.* configuration. The database URL "
                      + "built from data.* takes priority over it, and the start-up check and the "
                      + "migrations do not read it, so it would not apply to every connection. "
                      + "Remove it and set data.ssl_mode, data.ssl_root_cert and data.schema "
                      + "instead.",
                  POOL_DRIVER_PROPERTIES, property.getKey()));
        }
      }
    } catch (BindException e) {
      // a value Spring cannot bind (a circular placeholder, a plain value where a map is expected)
      refuse(
          String.format(
              "The property %s could not be read: its value cannot be resolved or is not of the "
                  + "expected kind. Remove it and set data.ssl_mode, data.ssl_root_cert and "
                  + "data.schema instead.",
              e.getName()));
    }
  }

  /**
   * A binder over the property sources of the environment without the one this adapter added on an
   * earlier run, so that only what the operator set is read. Spring's own `configurationProperties`
   * view, which holds every source including that one, is ignored by {@link
   * ConfigurationPropertySources#from}.
   */
  private Binder operatorBinder(Environment environment) {
    if (!(environment instanceof ConfigurableEnvironment)) {
      // Spring binds only over a configurable environment, and ConfigManager always passes one
      throw new IllegalArgumentException("The Spring environment is not configurable");
    }
    String ownSource = getClass().getSimpleName();
    MutablePropertySources sources = new MutablePropertySources();
    for (PropertySource<?> source : ((ConfigurableEnvironment) environment).getPropertySources()) {
      if (!ownSource.equals(source.getName())) {
        sources.addLast(source);
      }
    }
    return new Binder(
        ConfigurationPropertySources.from(sources),
        new PropertySourcesPlaceholdersResolver(sources));
  }

  private static void refuse(String message) throws InvalidConfigException {
    error(message);
    throw new InvalidConfigException(message);
  }

  @Override
  void validate(ConfigMap config) throws InvalidConfigException {
    validateCredential(config);
    validateSslMode(config);
    validateConnection(config);
  }

  /**
   * Rejects an unknown `data.ssl_mode` and warns when the mode does not verify the certificate of
   * the database server. It runs before the first connection, which already sends the password.
   */
  void validateSslMode(ConfigMap config) throws InvalidConfigException {
    String type = config.getString("data.type").toLowerCase(Locale.ROOT);
    if (!type.equals(DATABASE_AURORA) && !type.equals(DATABASE_POSTGRES)) {
      return;
    }
    String mode = sslMode(config);
    if (!SSL_MODES.contains(mode)) {
      String msg =
          String.format(
              "Invalid config[data.ssl_mode]=%s. It must be one of: %s.",
              config.getString("data.ssl_mode"), String.join(", ", SSL_MODES));
      error(msg);
      throw new InvalidConfigException(msg);
    }
    if (mode.equals("verify-ca")) {
      Log.warn(
          "config[data.ssl_mode]=verify-ca checks the certificate chain of the database server "
              + "but not its host name, so any server with a certificate from the same CA is "
              + "accepted. This matters when that CA also signs other parties' servers. Set "
              + "data.ssl_mode to verify-full.");
    } else if (!mode.startsWith("verify")) {
      Log.warnF(
          "config[data.ssl_mode]={} does not verify the certificate of the database server, so the "
              + "database password goes to whoever answers at data.server. Set data.ssl_mode to "
              + "verify-full and data.ssl_root_cert to the root certificate of the database.",
          mode);
    }
  }

  void validateConnection(ConfigMap config) throws InvalidConfigException {
    String type = config.getString("data.type").toLowerCase();
    switch (type) {
      case DATABASE_H2:
      case DATABASE_SQLITE:
        // no need for connection validation.
        break;
      case DATABASE_AURORA:
      case DATABASE_POSTGRES:
        String url = constructPostgressUrl(config);
        try {
          Properties props = new Properties();
          props.setProperty(
              "user", SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME));
          props.setProperty(
              "password",
              SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD));
          DriverManager.getConnection(url, props);
        } catch (SQLException e) {
          error(e.getMessage());
          throw new InvalidConfigException(
              String.format("Unable to connect to database. url=%s", url));
        }
        break;
    }
  }

  void validateCredential(ConfigMap config) throws InvalidConfigException {
    String type = config.getString("data.type").toLowerCase();
    switch (type) {
      case DATABASE_H2:
        break;
      case DATABASE_SQLITE:
      case DATABASE_AURORA:
      case DATABASE_POSTGRES:
        if (isEmpty(SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_USERNAME))) {
          String msg =
              PropertySecretConfig.SECRET_DATA_USERNAME
                  + " is not set. Please provide the datasource username.";
          error(msg);
          throw new InvalidConfigException(msg);
        }
        if (isEmpty(SecretManager.getInstance().get(PropertySecretConfig.SECRET_DATA_PASSWORD))) {
          String msg =
              PropertySecretConfig.SECRET_DATA_PASSWORD
                  + " is not set. Please provide the datasource username.";
          error(msg);
          throw new InvalidConfigException(msg);
        }
        break;
    }
  }

  private void checkIfAllFieldsAreSet() {
    allFields.forEach(
        field -> {
          if (get(field) == null) {
            Log.debugF("{} is not set.", field);
          }
        });
  }

  void setSpringDataDefaults() {
    set("spring.datasource.generate-unique-name", "false");

    set("spring.datasource.hikari.connection-timeout ", 10000); // in ms
    set("spring.datasource.hikari.minimum-idle", 5);
    set("spring.datasource.hikari.maximum-pool-size", 10);
    set("spring.datasource.hikari.idle-timeout", 10000);
    set("spring.datasource.hikari.max-lifetime", 840000);
    set("spring.datasource.hikari.auto-commit ", true);

    set("spring.jpa.defer-datasource-initialization", false);
    set("spring.jpa.generate-ddl", false);
    set("spring.jpa.hibernate.use-new-id-generator-mappings", true);
    // Off: one persistence context for the whole request would let the commit of one JSON-RPC batch
    // item write the pending changes of another item that was rejected (ANCHOR-1587).
    set("spring.jpa.open-in-view", false);
    set("spring.jpa.show-sql", false);

    set("spring.flyway.enabled", false);
  }
}
