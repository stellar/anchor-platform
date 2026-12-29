package org.stellar.anchor.platform.callback;

import static okhttp3.HttpUrl.get;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import okhttp3.*;
import okhttp3.HttpUrl.Builder;
import org.springframework.http.HttpStatus;
import org.stellar.anchor.api.callback.*;
import org.stellar.anchor.api.exception.AnchorException;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.exception.ServerErrorException;
import org.stellar.anchor.auth.AuthHelper;
import org.stellar.anchor.util.Log;

public class RestCustomerIntegration implements CustomerIntegration {
  /**
   * The longest value the lookup sends as a query parameter. Real values are far shorter (account
   * 69, memo 64, type 64); the ceiling keeps a value that slipped past the service from becoming a
   * multi-megabyte request line.
   */
  static final int MAX_QUERY_VALUE_LENGTH = 1024;

  private final String anchorEndpoint;
  private final OkHttpClient httpClient;
  private final AuthHelper authHelper;
  private final Gson gson;

  public RestCustomerIntegration(
      String anchorEndpoint, OkHttpClient httpClient, AuthHelper authHelper, Gson gson) {
    try {
      new URI(anchorEndpoint);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("invalid 'baseUri'");
    }

    this.anchorEndpoint = anchorEndpoint;
    this.httpClient = httpClient;
    this.authHelper = authHelper;
    this.gson = gson;
  }

  @Override
  public GetCustomerResponse getCustomer(GetCustomerRequest customerRequest)
      throws AnchorException {
    // prepare request
    Builder urlBuilder = getCustomerUrlBuilder();
    addQueryParameter(urlBuilder, "id", customerRequest.getId());
    addQueryParameter(urlBuilder, "account", customerRequest.getAccount());
    addQueryParameter(urlBuilder, "memo", customerRequest.getMemo());
    addQueryParameter(urlBuilder, "transaction_id", customerRequest.getTransactionId());
    addQueryParameter(urlBuilder, "memo_type", customerRequest.getMemoType());
    addQueryParameter(urlBuilder, "type", customerRequest.getType());
    addQueryParameter(urlBuilder, "lang", customerRequest.getLang());

    HttpUrl url = urlBuilder.build();

    // Make request
    try (Response response =
        PlatformIntegrationHelper.call(
            httpClient,
            PlatformIntegrationHelper.getRequestBuilder(authHelper).url(url).get().build())) {
      String responseContent = PlatformIntegrationHelper.getContent(response);

      if (response.code() != HttpStatus.OK.value()) {
        throw PlatformIntegrationHelper.httpError(responseContent, response.code(), gson);
      }

      GetCustomerResponse getCustomerResponse;
      try {
        getCustomerResponse = gson.fromJson(responseContent, GetCustomerResponse.class);
      } catch (Exception e) { // cannot read body from response
        throw new ServerErrorException("internal server error", e);
      }

      if (getCustomerResponse.getStatus() == null) {
        // log-and-throw: the exception hides from the caller which field is missing.
        Log.error("GET {callbackAPI}/customer response is missing the status field");
        throw new ServerErrorException(
            "internal server error: result from Anchor backend is invalid");
      }
      return getCustomerResponse;
    }
  }

  private static void addQueryParameter(Builder urlBuilder, String name, String value)
      throws BadRequestException {
    if (value == null) {
      return;
    }
    if (value.length() > MAX_QUERY_VALUE_LENGTH) {
      throw new BadRequestException("invalid customer lookup parameter");
    }
    urlBuilder.addQueryParameter(name, value);
  }

  @Override
  public PutCustomerResponse putCustomer(PutCustomerRequest putCustomerRequest)
      throws AnchorException {
    Request callbackRequest = createCallbackRequest(putCustomerRequest);

    // Call anchor
    try (Response response = PlatformIntegrationHelper.call(httpClient, callbackRequest)) {
      String responseContent = PlatformIntegrationHelper.getContent(response);

      if (!List.of(HttpStatus.OK.value(), HttpStatus.CREATED.value(), HttpStatus.ACCEPTED.value())
          .contains(response.code())) {
        throw PlatformIntegrationHelper.httpError(responseContent, response.code(), gson);
      }

      try {
        return gson.fromJson(responseContent, PutCustomerResponse.class);
      } catch (Exception e) {
        throw new ServerErrorException("internal server error", e);
      }
    }
  }

  private Request createCallbackRequest(PutCustomerRequest putCustomerRequest)
      throws AnchorException {
    boolean hasBinaryFields = false;

    /*
     * Check if the request has binary fields. If it does, we need to use multipart/form-data
     * instead of application/json.
     */
    for (Field field : putCustomerRequest.getClass().getDeclaredFields()) {
      if (!Modifier.isPrivate(field.getModifiers())) {
        field.setAccessible(true);
        try {
          Object value = field.get(putCustomerRequest);
          if (value instanceof byte[]) {
            hasBinaryFields = true;
            break;
          }
        } catch (IllegalAccessException e) {
          throw new BadRequestException("invalid request body");
        }
      }
    }

    if (hasBinaryFields) {
      MultipartBody requestBody = convertToMultipart(putCustomerRequest);
      return PlatformIntegrationHelper.getRequestBuilder(authHelper)
          .url(getCustomerUrlBuilder().build())
          .put(requestBody)
          .build();
    } else {
      RequestBody requestBody =
          RequestBody.create(gson.toJson(putCustomerRequest), MediaType.get("application/json"));
      return PlatformIntegrationHelper.getRequestBuilder(authHelper)
          .url(getCustomerUrlBuilder().build())
          .put(requestBody)
          .build();
    }
  }

  private MultipartBody convertToMultipart(PutCustomerRequest putCustomerRequest)
      throws AnchorException {
    MultipartBody.Builder builder = new MultipartBody.Builder().setType(MultipartBody.FORM);

    for (Field field : putCustomerRequest.getClass().getDeclaredFields()) {
      if (!Modifier.isPrivate(field.getModifiers())) {
        field.setAccessible(true);
        try {
          Object value = field.get(putCustomerRequest);
          if (value != null) {
            SerializedName serializedName = field.getAnnotation(SerializedName.class);
            String name = (serializedName != null) ? serializedName.value() : field.getName();

            if (value instanceof byte[]) {
              byte[] bytes = (byte[]) value;
              RequestBody fileBody =
                  RequestBody.create(bytes, MediaType.parse("application/octet-stream"));
              builder.addFormDataPart(name, field.getName(), fileBody);
            } else {
              builder.addFormDataPart(name, value.toString());
            }
          }
        } catch (IllegalAccessException e) {
          throw new BadRequestException("invalid request body");
        }
      }
    }

    return builder.build();
  }

  @Override
  public void deleteCustomer(String id) throws AnchorException {
    HttpUrl url = getCustomerUrlBuilder().addPathSegment(id).build();
    Request callbackRequest =
        PlatformIntegrationHelper.getRequestBuilder(authHelper).url(url).delete().build();

    // Call anchor
    try (Response response = PlatformIntegrationHelper.call(httpClient, callbackRequest)) {
      String responseContent = PlatformIntegrationHelper.getContent(response);

      if (!List.of(HttpStatus.OK.value(), HttpStatus.NO_CONTENT.value())
          .contains(response.code())) {
        throw PlatformIntegrationHelper.httpError(responseContent, response.code(), gson);
      }
    }
  }

  Builder getCustomerUrlBuilder() {
    return get(anchorEndpoint).newBuilder().addPathSegment("customer");
  }
}
