package org.stellar.anchor.sep9;

import static org.stellar.anchor.util.Log.infoF;

import com.google.gson.annotations.SerializedName;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.stellar.anchor.api.callback.PutCustomerRequest;
import org.stellar.anchor.api.exception.SepValidationException;
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerRequest;

/**
 * The upper bound on a SEP-9 value that the SEP server forwards to the business server in a {@code
 * PUT /customer} callback.
 *
 * <p>The callback body is written as JSON, and Gson escapes each control character as a
 * six-character sequence, so a 1 MiB value costs more than 60 MiB of heap and a 6 MB body. Nothing
 * in the SEP-9 list comes near {@link #MAX_VALUE_LENGTH} characters, so a longer value is refused
 * before any callback instead of being copied.
 */
public final class Sep9ValueLimits {
  public static final int MAX_VALUE_LENGTH = 1024;

  /**
   * The SEP-9 keys that are forwarded as a String: the String fields of {@link PutCustomerRequest}
   * by wire name. The binary ones ({@code photo_id_front} and the others, a base64 string in the
   * request) go as multipart without JSON escaping, and the keys it has no field for are not
   * forwarded at all; both stay as they are.
   */
  private static final Set<String> BOUNDED_KEYS = stringFieldNames(PutCustomerRequest.class);

  private Sep9ValueLimits() {}

  /**
   * Checks the SEP-9 values taken from a SEP-24 request that are forwarded as Strings.
   *
   * @param sep9Values the SEP-9 values by key
   * @throws SepValidationException if a value is longer than {@link #MAX_VALUE_LENGTH}
   */
  public static void check(Map<String, String> sep9Values) throws SepValidationException {
    if (sep9Values == null) {
      return;
    }
    for (Map.Entry<String, String> entry : sep9Values.entrySet()) {
      if (BOUNDED_KEYS.contains(entry.getKey())) {
        reject(entry.getKey(), entry.getValue());
      }
    }
  }

  /**
   * Checks every String field of a SEP-12 PUT /customer request, including those of its superclass.
   * Binary fields are not Strings and are not checked.
   *
   * @param request the request
   * @throws SepValidationException if a String field is longer than {@link #MAX_VALUE_LENGTH}
   */
  public static void check(Sep12PutCustomerRequest request) throws SepValidationException {
    if (request == null) {
      return;
    }
    for (Class<?> type = request.getClass(); type != Object.class; type = type.getSuperclass()) {
      for (Field field : type.getDeclaredFields()) {
        if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) {
          continue;
        }
        field.setAccessible(true);
        String value;
        try {
          value = (String) field.get(request);
        } catch (IllegalAccessException e) {
          throw new SepValidationException("invalid request body");
        }
        reject(wireName(field), value);
      }
    }
  }

  private static Set<String> stringFieldNames(Class<?> type) {
    Set<String> names = new HashSet<>();
    for (Field field : type.getDeclaredFields()) {
      if (field.getType() == String.class && !Modifier.isStatic(field.getModifiers())) {
        names.add(wireName(field));
      }
    }
    return Set.copyOf(names);
  }

  private static String wireName(Field field) {
    SerializedName serializedName = field.getAnnotation(SerializedName.class);
    return serializedName != null ? serializedName.value() : field.getName();
  }

  private static void reject(String name, String value) throws SepValidationException {
    if (value != null && value.length() > MAX_VALUE_LENGTH) {
      // the name and the length only: the value is request data
      infoF(
          "SEP-9 value [{}] is {} characters, the limit is {}",
          name,
          value.length(),
          MAX_VALUE_LENGTH);
      throw new SepValidationException(name + " exceeds " + MAX_VALUE_LENGTH + " characters");
    }
  }
}
