package org.stellar.anchor.util;

import static org.stellar.anchor.util.Log.infoF;

import java.util.Map;
import org.stellar.anchor.api.exception.BadRequestException;

/**
 * Bounds the free-form field maps a wallet writes into a transaction ({@code fields.transaction} on
 * SEP-31 POST and PATCH, {@code transaction} on SEP-6 PATCH).
 *
 * <p>These maps are stored in a JSON column and parsed on every load of the row, so their size is
 * paid again on every read, not once on the write. The request-body cap is not a bound on that
 * cost: a control character is stored as a six-character escape, and a 1 MiB value became a 6 MB
 * column that cost 43.8 MiB per load (HackerOne #4267842).
 *
 * <p>A NUL is refused too. Hibernate binds these columns as {@code jsonb}, which cannot hold
 * U+0000: a row that holds one reads but can never be updated, and a payment matched to it held the
 * payment observer for good (HackerOne #4287827).
 */
public final class TransactionFieldsLimits {
  private TransactionFieldsLimits() {}

  /** Longest value, in characters, that one field may carry. */
  public static final int MAX_VALUE_LENGTH = 1024;

  /** Largest sum of the key lengths and value lengths of the whole map, in characters. */
  public static final int MAX_TOTAL_LENGTH = 8192;

  /** Longest part of a key that is repeated in an error message or a log line. */
  static final int MAX_ECHOED_KEY_LENGTH = 64;

  /** U+0000, which PostgreSQL {@code jsonb} and {@code text} refuse. */
  private static final char NUL = '\u0000';

  /**
   * Refuses a map with a key or value that contains U+0000, a value longer than {@link
   * #MAX_VALUE_LENGTH}, or keys and values that add up to more than {@link #MAX_TOTAL_LENGTH}
   * characters. Entries are checked in map order and the first one that breaks a rule is reported;
   * within an entry the NUL checks come first. A null map, null key or null value counts as empty.
   *
   * @param name the request field the map came from, used in the message
   * @param fields the map to check
   * @throws BadRequestException if a limit is exceeded; the message never repeats the value
   */
  public static void check(String name, Map<String, String> fields) throws BadRequestException {
    if (fields == null) {
      return;
    }

    long total = 0;
    for (Map.Entry<String, String> entry : fields.entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue();

      if (key != null && key.indexOf(NUL) >= 0) {
        infoF("{} has a key that contains a NUL character", name);
        throw new BadRequestException(name + " key contains a NUL character");
      }
      if (value != null && value.indexOf(NUL) >= 0) {
        infoF("{} value for [{}] contains a NUL character", name, echo(key));
        throw new BadRequestException(
            String.format("%s value for [%s] contains a NUL character", name, echo(key)));
      }

      int keyLength = key == null ? 0 : key.length();
      int valueLength = value == null ? 0 : value.length();

      if (valueLength > MAX_VALUE_LENGTH) {
        infoF(
            "{} value for [{}] has {} characters, more than {}; running total {} characters",
            name,
            echo(key),
            valueLength,
            MAX_VALUE_LENGTH,
            total + keyLength + valueLength);
        throw new BadRequestException(
            String.format(
                "%s value for [%s] exceeds %d characters", name, echo(key), MAX_VALUE_LENGTH));
      }

      total += keyLength + valueLength;
      if (total > MAX_TOTAL_LENGTH) {
        infoF(
            "{} reached {} characters at key [{}] with a value of {} characters, more than {} in"
                + " total",
            name,
            total,
            echo(key),
            valueLength,
            MAX_TOTAL_LENGTH);
        throw new BadRequestException(
            String.format("%s exceeds %d characters in total", name, MAX_TOTAL_LENGTH));
      }
    }
  }

  private static String echo(String key) {
    if (key == null || key.length() <= MAX_ECHOED_KEY_LENGTH) {
      return key;
    }
    return key.substring(0, MAX_ECHOED_KEY_LENGTH) + "...";
  }
}
