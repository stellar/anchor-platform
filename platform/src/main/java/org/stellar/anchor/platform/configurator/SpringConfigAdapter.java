package org.stellar.anchor.platform.configurator;

import static org.stellar.anchor.util.Log.warn;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import java.util.Properties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertiesPropertySource;
import org.stellar.anchor.api.exception.InvalidConfigException;

/**
 * The SpringConfigAdapter is the abstract base class of the configuration adapters that reads the
 * values from the configuration and sets the Spring environment fields.
 *
 * <p>The subclass of the SpringConfigAdapter must override the sendToSpring() function to read from
 * the configMap and sets up the Spring environment properly.
 *
 * <p>The SpringConfigAdapter is NOT thread-safe.
 */
public abstract class SpringConfigAdapter {
  final Properties props = new Properties();

  protected void set(String name, boolean value) {
    props.put(name, value);
  }

  protected void set(String name, int value) {
    props.put(name, value);
  }

  protected void set(String name, String value) {
    if (isEmpty(name) || isEmpty(value))
      warn(String.format("Ignored [%s]=[%s] spring configuration.", name, value));
    else props.setProperty(name, value);
  }

  protected void copy(ConfigMap config, String from, String to) throws InvalidConfigException {
    String value = config.getString(from);
    if (value == null) {
      throw new InvalidConfigException(String.format("config[%s] is not defined", from));
    }
    set(to, value);
  }

  /**
   * Refuses a value that is not an integer or not positive. Used for limits where Tomcat reads zero
   * or a negative number as "no limit". A missing key is left to {@link #copy}, which refuses it.
   */
  protected static void requirePositiveInt(ConfigMap config, String key)
      throws InvalidConfigException {
    String value = config.getString(key);
    if (value == null) {
      return;
    }
    int parsed;
    try {
      parsed = Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      parsed = 0;
    }
    if (parsed <= 0) {
      throw new InvalidConfigException(key + " must be a positive number");
    }
  }

  protected String get(String name) {
    return props.getProperty(name);
  }

  void updateSpringEnv(ConfigurableApplicationContext applicationContext, ConfigMap config)
      throws InvalidConfigException {
    props.clear();

    updateSpringEnv(config);

    applicationContext
        .getEnvironment()
        .getPropertySources()
        .addFirst(new PropertiesPropertySource(this.getClass().getSimpleName(), props));
  }

  abstract void updateSpringEnv(ConfigMap config) throws InvalidConfigException;

  /**
   * This method is called before {@link #validate(ConfigMap)}, which may already open a connection
   * to an external system. An adapter overrides it to refuse a start-up that the Spring environment
   * alone decides, with the properties the operator set outside the configuration file.
   *
   * @param environment The Spring environment, before this adapter adds its own properties
   * @param config The configuration map
   * @throws InvalidConfigException The start-up must stop
   */
  void preValidate(Environment environment, ConfigMap config) throws InvalidConfigException {}

  /**
   * This method is called to validate the configuration before Spring loads.
   *
   * <p>We should avoid the validations in this method if they can be done by the Spring
   * validations.
   *
   * @param config The configuration map
   * @throws InvalidConfigException Invalid configuration value exception
   */
  abstract void validate(ConfigMap config) throws InvalidConfigException;
}
