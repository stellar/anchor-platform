package org.stellar.anchor.platform.component.sep;

import static org.stellar.anchor.platform.utils.ResourceHelper.findFileThenResource;
import static org.stellar.anchor.util.StringHelper.isEmpty;

import com.google.gson.Gson;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;
import okhttp3.OkHttpClient.Builder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.stellar.anchor.api.callback.CustomerIntegration;
import org.stellar.anchor.api.callback.RateIntegration;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.platform.callback.RestCustomerIntegration;
import org.stellar.anchor.platform.callback.RestRateIntegration;
import org.stellar.anchor.platform.config.CallbackApiConfig;

@Configuration
public class ApiClientBeans {
  /**
   * The client for every Callback API call. It always verifies the business server's certificate
   * and host name: against {@code callback_api.ssl_truststore_location} when it is set, otherwise
   * against the JVM default trust store. {@code callback_api.check_certificate: false} is refused
   * by {@link CallbackApiConfig#validate} and has no effect here.
   */
  @Bean
  OkHttpClient httpClient(CallbackApiConfig callbackApiConfig)
      throws IOException, GeneralSecurityException {
    Builder builder =
        new Builder()
            .connectTimeout(10, TimeUnit.MINUTES)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(10, TimeUnit.MINUTES)
            .callTimeout(10, TimeUnit.MINUTES)
            .followRedirects(false)
            .followSslRedirects(false);

    String truststoreLocation = callbackApiConfig.getSslTruststoreLocation();
    if (!isEmpty(truststoreLocation)) {
      X509TrustManager trustManager =
          trustManager(truststoreLocation, callbackApiConfig.getSslTruststorePassword());
      SSLContext sslContext = SSLContext.getInstance("TLS");
      sslContext.init(null, new TrustManager[] {trustManager}, null);
      builder.sslSocketFactory(sslContext.getSocketFactory(), trustManager);
    }
    return builder.build();
  }

  static X509TrustManager trustManager(String location, String password)
      throws IOException, GeneralSecurityException {
    KeyStore truststore = KeyStore.getInstance(KeyStore.getDefaultType());
    try (InputStream in = new FileInputStream(findFileThenResource(location))) {
      truststore.load(in, password == null ? null : password.toCharArray());
    }
    TrustManagerFactory factory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(truststore);
    for (TrustManager manager : factory.getTrustManagers()) {
      if (manager instanceof X509TrustManager) {
        return (X509TrustManager) manager;
      }
    }
    throw new GeneralSecurityException(
        "No X509TrustManager for callback_api.ssl_truststore_location");
  }

  @Bean
  CustomerIntegration customerIntegration(
      CallbackApiConfig callbackApiConfig, OkHttpClient httpClient, Gson gson) {
    return new RestCustomerIntegration(
        callbackApiConfig.getBaseUrl(), httpClient, callbackApiConfig.buildAuthHelper(), gson);
  }

  @Bean
  RateIntegration rateIntegration(
      CallbackApiConfig callbackApiConfig,
      OkHttpClient httpClient,
      Gson gson,
      AssetService assetService) {
    return new RestRateIntegration(
        callbackApiConfig.getBaseUrl(),
        httpClient,
        callbackApiConfig.buildAuthHelper(),
        gson,
        assetService);
  }
}
