package org.stellar.anchor.platform.utils;

import java.util.List;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Removes Spring's Kotlin serialization converters from the converters an MVC server uses.
 *
 * <p>Spring registers them whenever kotlinx-serialization is on the classpath, which it is when the
 * service runner starts the servers, and places them ahead of the Gson converter. They read a plain
 * {@code Map} or {@code List} body, such as the {@code HashMap<String, String>} of the SEP-24
 * interactive routes, without any limit, so such a body never reached {@link
 * BoundedGsonHttpMessageConverter}. The servers bind JSON with Gson, so nothing is lost by dropping
 * them, and every body is read through the bounded converter again.
 */
public class KotlinSerializationConverterRemover implements WebMvcConfigurer {
  // Matched by name: the classes cannot be loaded when kotlinx-serialization is not on the
  // classpath. They live in sub-packages of this one (json, cbor, protobuf).
  static final String CONVERTER_PACKAGE = "org.springframework.http.converter.";
  static final String CONVERTER_SIMPLE_NAME_PREFIX = "KotlinSerialization";

  @Override
  public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
    converters.removeIf(KotlinSerializationConverterRemover::isKotlinSerializationConverter);
  }

  static boolean isKotlinSerializationConverter(HttpMessageConverter<?> converter) {
    Class<?> type = converter.getClass();
    return type.getName().startsWith(CONVERTER_PACKAGE)
        && type.getSimpleName().startsWith(CONVERTER_SIMPLE_NAME_PREFIX);
  }
}
