package org.stellar.anchor.util;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;

@SuppressWarnings("unused")
public class OkHttpUtil {
  public static final String APPLICATION_JSON_CHARSET_UTF_8 = "application/json; charset=utf-8";
  public static final MediaType TYPE_JSON = MediaType.parse(APPLICATION_JSON_CHARSET_UTF_8);
  private static final long DEFAULT_CONNECT_TIMEOUT_SECONDS = 5;
  private static final long DEFAULT_READ_TIMEOUT_SECONDS = 10;
  private static final long DEFAULT_CALL_TIMEOUT_SECONDS = 15;

  public static OkHttpClient buildClient() {
    return buildClient(Dns.SYSTEM);
  }

  public static OkHttpClient buildClient(Dns dns) {
    Objects.requireNonNull(dns, "dns must not be null");
    return new OkHttpClient.Builder()
        .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(DEFAULT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(DEFAULT_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .dns(dns)
        .build();
  }

  public static OkHttpClient buildClient(long callTimeoutMillis) {
    return new OkHttpClient.Builder()
        .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(DEFAULT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build();
  }

  public static OkHttpClient buildClient(Dns dns, long callTimeoutMillis) {
    Objects.requireNonNull(dns, "dns must not be null");
    return new OkHttpClient.Builder()
        .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(DEFAULT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .protocols(List.of(Protocol.HTTP_1_1))
        // The host is chosen by the caller: bound what the codec may read from it, because the
        // call timeout and the decoded body cap do not (an endless chunk-size line is buffered).
        .socketFactory(new ByteLimitedSocketFactory())
        .dns(dns)
        .build();
  }

  public static Request buildJsonPostRequest(String url, String requestBody) {
    return new Request.Builder()
        .url(url)
        .header("Content-Type", APPLICATION_JSON_CHARSET_UTF_8)
        .post(buildJsonRequestBody(requestBody))
        .build();
  }

  public static Request buildJsonPutRequest(String url, String requestBody) {
    return new Request.Builder()
        .url(url)
        .header("Content-Type", APPLICATION_JSON_CHARSET_UTF_8)
        .put(buildJsonRequestBody(requestBody))
        .build();
  }

  public static Request buildGetRequest(String url) {
    return new Request.Builder().url(url).get().build();
  }

  public static RequestBody buildJsonRequestBody(String payload) {
    return RequestBody.create(payload, TYPE_JSON);
  }
}
