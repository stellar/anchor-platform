package org.stellar.anchor.platform.component.platform;

import com.google.gson.Gson;
import jakarta.servlet.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.converter.json.GsonHttpMessageConverter;
import org.stellar.anchor.api.exception.InvalidConfigException;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.JwtService;
import org.stellar.anchor.config.ClientsConfig;
import org.stellar.anchor.config.Sep24Config;
import org.stellar.anchor.config.Sep31Config;
import org.stellar.anchor.config.Sep6Config;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.filter.ApiKeyFilter;
import org.stellar.anchor.filter.NoneFilter;
import org.stellar.anchor.filter.PlatformAuthJwtFilter;
import org.stellar.anchor.platform.config.PlatformApiConfig;
import org.stellar.anchor.platform.config.PlatformServerConfig;
import org.stellar.anchor.platform.config.RpcConfig;
import org.stellar.anchor.platform.data.JdbcClientConfigRepo;
import org.stellar.anchor.platform.service.*;
import org.stellar.anchor.platform.utils.BoundedGsonHttpMessageConverter;
import org.stellar.anchor.platform.utils.FormBodySizeLimitFilter;
import org.stellar.anchor.platform.utils.RequestBodyReadDeadlineValve;
import org.stellar.anchor.platform.utils.RequestBodySizeLimitFilter;
import org.stellar.anchor.sep24.Sep24DepositInfoGenerator;
import org.stellar.anchor.sep24.Sep24TransactionStore;
import org.stellar.anchor.sep31.Sep31DepositInfoGenerator;
import org.stellar.anchor.sep31.Sep31TransactionStore;
import org.stellar.anchor.sep38.Sep38QuoteStore;
import org.stellar.anchor.sep6.Sep6DepositInfoGenerator;
import org.stellar.anchor.sep6.Sep6TransactionStore;

@Configuration
public class PlatformServerBeans {

  /**
   * Register anchor-to-platform token filter.
   *
   * @return Spring Filter Registration Bean
   */
  @Bean
  public FilterRegistrationBean<Filter> platformTokenFilter(
      PlatformServerConfig serverConfig, PlatformApiConfig apiConfig) {
    Filter anchorToPlatformFilter;
    String authSecret = serverConfig.getSecretConfig().getPlatformAuthSecret();
    switch (apiConfig.getAuth().getType()) {
      case JWT:
        JwtService jwtService = JwtService.builder().platformAuthSecret(authSecret).build();
        anchorToPlatformFilter =
            new PlatformAuthJwtFilter(jwtService, apiConfig.getAuth().getJwt().getHttpHeader());
        break;

      case API_KEY:
        anchorToPlatformFilter =
            new ApiKeyFilter(authSecret, apiConfig.getAuth().getApiKey().getHttpHeader());
        break;

      default:
        anchorToPlatformFilter = new NoneFilter();
        break;
    }

    FilterRegistrationBean<Filter> registrationBean = new FilterRegistrationBean<>();
    registrationBean.setFilter(anchorToPlatformFilter);
    return registrationBean;
  }

  /**
   * Limit the total time a request body may take to arrive. See {@link
   * RequestBodyReadDeadlineValve}.
   */
  @Bean
  public WebServerFactoryCustomizer<TomcatServletWebServerFactory>
      requestBodyReadDeadlineCustomizer(PlatformServerConfig platformServerConfig)
          throws InvalidConfigException {
    long seconds = platformServerConfig.getRequestBodyReadTimeoutSeconds();
    if (seconds <= 0) {
      throw new InvalidConfigException(
          "platform_server.request_body_read_timeout_seconds must be a positive number of seconds");
    }
    return RequestBodyReadDeadlineValve.customizer(seconds);
  }

  @Bean
  public FilterRegistrationBean<RequestBodySizeLimitFilter> requestBodySizeLimitFilter(
      PlatformServerConfig platformServerConfig) throws InvalidConfigException {
    long maxRequestBodySize = platformServerConfig.getMaxRequestBodySize();
    if (maxRequestBodySize <= 0) {
      throw new InvalidConfigException(
          "platform_server.max_request_body_size must be a positive number of bytes");
    }
    if (platformServerConfig.getMaxPatchRecords() <= 0) {
      throw new InvalidConfigException("platform_server.max_patch_records must be positive");
    }
    return RequestBodySizeLimitFilter.registration(maxRequestBodySize);
  }

  /**
   * Binds every Platform server JSON body through a reader that refuses a body as soon as it holds
   * too many values, nests too deep, or carries too many JSON-RPC requests or PATCH records. A bean
   * of this type replaces Spring Boot's own Gson converter.
   */
  @Bean
  public GsonHttpMessageConverter boundedGsonHttpMessageConverter(
      Gson gson, PlatformServerConfig platformServerConfig, RpcConfig rpcConfig)
      throws InvalidConfigException {
    if (platformServerConfig.getMaxJsonNodes() <= 0) {
      throw new InvalidConfigException("platform_server.max_json_nodes must be positive");
    }
    if (platformServerConfig.getMaxJsonDepth() <= 0) {
      throw new InvalidConfigException("platform_server.max_json_depth must be positive");
    }
    if (rpcConfig.getMaxJsonNodes() <= 0) {
      throw new InvalidConfigException("rpc.max_json_nodes must be positive");
    }
    return new BoundedGsonHttpMessageConverter(
        gson,
        BoundedGsonHttpMessageConverter.Limits.builder()
            .maxNodes(platformServerConfig.getMaxJsonNodes())
            .maxDepth(platformServerConfig.getMaxJsonDepth())
            .rpcMaxNodes(rpcConfig.getMaxJsonNodes())
            .batchSizeLimit(rpcConfig.getBatchSizeLimit())
            .maxPatchRecords(platformServerConfig.getMaxPatchRecords())
            .build());
  }

  @Bean
  public FilterRegistrationBean<FormBodySizeLimitFilter> formBodySizeLimitFilter(
      PlatformServerConfig platformServerConfig) throws InvalidConfigException {
    long maxFormBodySize = platformServerConfig.getMaxFormBodySize();
    if (maxFormBodySize <= 0) {
      throw new InvalidConfigException(
          "platform_server.max_form_body_size must be a positive number of bytes");
    }
    FilterRegistrationBean<FormBodySizeLimitFilter> registrationBean =
        new FilterRegistrationBean<>();
    registrationBean.setFilter(new FormBodySizeLimitFilter(maxFormBodySize));
    registrationBean.addUrlPatterns("/*");
    // Must run before Spring's FormContentFilter, which parses the form body, and before the token
    // filter.
    registrationBean.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registrationBean;
  }

  @Bean
  Sep31DepositInfoGenerator sep31DepositInfoGenerator(Sep31Config sep31Config)
      throws InvalidConfigException {
    switch (sep31Config.getDepositInfoGeneratorType()) {
      case SELF:
        return new Sep31DepositInfoSelfGenerator();
      case NONE:
        return new Sep31DepositInfoNoneGenerator();
      default:
        throw new RuntimeException(
            String.format(
                "sep31.deposit_info_generator_type: %s is not supported",
                sep31Config.getDepositInfoGeneratorType()));
    }
  }

  @Bean
  Sep24DepositInfoGenerator sep24DepositInfoGenerator(Sep24Config sep24Config)
      throws InvalidConfigException {
    switch (sep24Config.getDepositInfoGeneratorType()) {
      case SELF:
        return new Sep24DepositInfoSelfGenerator();
      case NONE:
        return new Sep24DepositInfoNoneGenerator();
      default:
        throw new RuntimeException(
            String.format(
                "sep24.deposit_info_generator_type: %s is not supported",
                sep24Config.getDepositInfoGeneratorType()));
    }
  }

  @Bean
  Sep6DepositInfoGenerator sep6DepositInfoGenerator(
      Sep6Config sep6Config, AssetService assetService) throws InvalidConfigException {
    switch (sep6Config.getDepositInfoGeneratorType()) {
      case SELF:
        return new Sep6DepositInfoSelfGenerator(assetService);
      case NONE:
        return new Sep6DepositInfoNoneGenerator();
      default:
        throw new RuntimeException(
            String.format(
                "sep6.deposit_info_generator_type: %s is not supported",
                sep6Config.getDepositInfoGeneratorType()));
    }
  }

  @Bean
  TransactionService transactionService(
      Sep6TransactionStore txn6Store,
      Sep24TransactionStore txn24Store,
      Sep31TransactionStore txn31Store,
      Sep38QuoteStore quoteStore,
      AssetService assetService,
      EventService eventService,
      Sep6DepositInfoGenerator sep6DepositInfoGenerator,
      Sep24DepositInfoGenerator sep24DepositInfoGenerator) {
    return new TransactionService(
        txn6Store,
        txn24Store,
        txn31Store,
        quoteStore,
        assetService,
        eventService,
        sep6DepositInfoGenerator,
        sep24DepositInfoGenerator);
  }

  @Bean
  ClientConfigService clientConfigService(
      ObjectProvider<JdbcClientConfigRepo> jdbcClientConfigRepoProvider) {
    return new ClientConfigService(jdbcClientConfigRepoProvider);
  }

  @Bean
  @ConditionalOnProperty(prefix = "clients", name = "type", havingValue = "db")
  CommandLineRunner clientConfigImportRunner(
      ClientsConfig clientsConfig, ClientConfigService clientConfigService) {
    return new ClientConfigImportRunner(clientsConfig, clientConfigService);
  }
}
