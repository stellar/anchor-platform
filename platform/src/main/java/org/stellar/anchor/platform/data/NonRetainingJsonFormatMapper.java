package org.stellar.anchor.platform.data;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;
import org.hibernate.type.format.jackson.JacksonJsonFormatMapper;

/**
 * Hibernate's JSON column mapper, identical to its default except that the parser does not keep the
 * property names it reads.
 *
 * <p>Hibernate reads and writes every {@code @JdbcTypeCode(SqlTypes.JSON)} column through one
 * static Jackson mapper. With Jackson's default {@code CANONICALIZE_FIELD_NAMES} every property
 * name it parses goes into a table shared by the whole JVM, which only a restart empties; the table
 * limits how many names it keeps, not how long they are. A document whose property names are
 * attacker-chosen (for example the keys of a SEP-31 {@code fields} map) therefore fills the heap,
 * and each stored row refills the table whenever it is loaded. With the flag off the names are
 * ordinary strings that are collected with the document.
 */
public final class NonRetainingJsonFormatMapper implements FormatMapper {
  private final FormatMapper delegate = new JacksonJsonFormatMapper(newObjectMapper());

  /**
   * Hibernate's default ({@code new ObjectMapper().findAndRegisterModules()}) over a factory that
   * does not canonicalize field names.
   */
  public static ObjectMapper newObjectMapper() {
    JsonFactory factory =
        JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).build();
    return JsonMapper.builder(factory).build().findAndRegisterModules();
  }

  @Override
  public <T> T fromString(
      CharSequence charSequence, JavaType<T> javaType, WrapperOptions wrapperOptions) {
    return delegate.fromString(charSequence, javaType, wrapperOptions);
  }

  @Override
  public <T> String toString(T value, JavaType<T> javaType, WrapperOptions wrapperOptions) {
    return delegate.toString(value, javaType, wrapperOptions);
  }
}
