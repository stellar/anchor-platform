package org.stellar.anchor.platform.controller.sep;

import static org.stellar.anchor.filter.WebAuthJwtFilter.JWT_TOKEN;
import static org.stellar.anchor.platform.utils.RequestLoggerFilter.ATTRIBUTE_CLIENT_IP_ADDRESS;

import jakarta.servlet.http.HttpServletRequest;
import org.stellar.anchor.api.exception.SepValidationException;
import org.stellar.anchor.auth.WebAuthJwt;

public class SepRequestHelper {
  /** The longest text of an {@code int}: {@code -2147483648}. */
  static final int MAX_LIMIT_LENGTH = 11;

  /** The most characters of one request value a DEBUG line carries. */
  static final int MAX_LOGGED_VALUE_LENGTH = 256;

  private static final int LOGGED_PREFIX_LENGTH = 253;

  static final String INVALID_LIMIT = "The \"limit\" parameter is invalid.";

  /**
   * A request value for a DEBUG line: unchanged up to {@link #MAX_LOGGED_VALUE_LENGTH} characters,
   * otherwise its start and its length, so a value the route refuses is not copied whole first.
   */
  public static String forLog(String value) {
    if (value == null || value.length() <= MAX_LOGGED_VALUE_LENGTH) {
      return value;
    }
    return value.substring(0, LOGGED_PREFIX_LENGTH) + "...(length=" + value.length() + ")";
  }

  /**
   * Reads the {@code limit} request parameter. Spring would convert it before the controller runs
   * and copy the whole value into the conversion error, so it is taken as a String and parsed here,
   * after a length check.
   *
   * @return null when the parameter is absent or empty, the number otherwise
   * @throws SepValidationException when the value is longer than an int or is not an int
   */
  public static Integer parseLimit(String value) throws SepValidationException {
    if (value == null || value.isEmpty()) {
      return null;
    }
    if (value.length() > MAX_LIMIT_LENGTH) {
      throw new SepValidationException(INVALID_LIMIT);
    }
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException ex) {
      throw new SepValidationException(INVALID_LIMIT);
    }
  }

  /**
   * Reads a boolean flag such as {@code claimable_balances_supported}. Only {@code true}, in any
   * case, is true. Spring's converter lower-cases the whole value first, which is quadratic for
   * some characters; {@code equalsIgnoreCase} returns at once when the lengths differ.
   *
   * @return null when the parameter is absent or empty, otherwise whether it is {@code true}
   */
  public static Boolean parseFlag(String value) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    return "true".equalsIgnoreCase(value);
  }

  public static WebAuthJwt getToken(HttpServletRequest request) throws SepValidationException {
    WebAuthJwt token = (WebAuthJwt) request.getAttribute(JWT_TOKEN);
    if (token == null) {
      throw new SepValidationException(
          "missing web auth jwt token. Make sure the web auth jwt filter is invoked before the controller");
    }
    return token;
  }

  public static String getClientIpAddress(HttpServletRequest request) {
    return (String) request.getAttribute(ATTRIBUTE_CLIENT_IP_ADDRESS);
  }
}
