package org.stellar.anchor.platform.service;

import java.net.URI;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.SneakyThrows;
import org.apache.http.client.utils.URIBuilder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.stellar.anchor.MoreInfoUrlConstructor;
import org.stellar.anchor.SepTransaction;
import org.stellar.anchor.asset.AssetService;
import org.stellar.anchor.auth.JwtService;
import org.stellar.anchor.auth.MoreInfoUrlJwt;
import org.stellar.anchor.client.ClientConfig;
import org.stellar.anchor.client.ClientService;
import org.stellar.anchor.platform.config.MoreInfoUrlConfig;

public abstract class SimpleMoreInfoUrlConstructor implements MoreInfoUrlConstructor {
  private static final String CLIENTS_ATTRIBUTE =
      SimpleMoreInfoUrlConstructor.class.getName() + ".clients.";
  private static final int SCOPE = RequestAttributes.SCOPE_REQUEST;

  final AssetService assetService;
  final ClientService clientsService;
  final MoreInfoUrlConfig config;
  private final JwtService jwtService;

  public SimpleMoreInfoUrlConstructor(
      AssetService assetService,
      ClientService clientsService,
      MoreInfoUrlConfig config,
      JwtService jwtService) {
    this.assetService = assetService;
    this.clientsService = clientsService;
    this.config = config;
    this.jwtService = jwtService;
  }

  public abstract String construct(SepTransaction txn, String lang);

  /**
   * Finds the client of a transaction. A list request builds one more_info_url per listed row and
   * the rows of one caller usually share the client, so the answer (a {@code null} one included) is
   * kept in the attributes of the current HTTP request and the client service is asked once per
   * client. Nothing is kept beyond the request, so a client edited through the Platform API is seen
   * by the next request. Outside a request (event callbacks) the client service is asked every
   * time.
   */
  @SuppressWarnings("unchecked")
  ClientConfig findClient(String clientDomain, String webAuthAccount) {
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    if (attributes == null) {
      return clientsService.getClientConfigByDomainAndAccount(clientDomain, webAuthAccount);
    }
    String name = CLIENTS_ATTRIBUTE + System.identityHashCode(clientsService);
    Map<List<String>, Optional<ClientConfig>> clients;
    try {
      clients = (Map<List<String>, Optional<ClientConfig>>) attributes.getAttribute(name, SCOPE);
      if (clients == null) {
        clients = new ConcurrentHashMap<>();
        attributes.setAttribute(name, clients, SCOPE);
      }
    } catch (IllegalStateException e) {
      // The request is no longer active (it completed), so there is nothing to keep the answer in.
      return clientsService.getClientConfigByDomainAndAccount(clientDomain, webAuthAccount);
    }
    List<String> key = Arrays.asList(clientDomain, webAuthAccount);
    Optional<ClientConfig> client = clients.get(key);
    if (client == null) {
      client =
          Optional.ofNullable(
              clientsService.getClientConfigByDomainAndAccount(clientDomain, webAuthAccount));
      clients.put(key, client);
    }
    return client.orElse(null);
  }

  @SneakyThrows
  public String construct(
      String clientDomain,
      String memo,
      String webAuthAccount,
      String transactionId,
      SepTransaction txn,
      String lang) {

    MoreInfoUrlJwt token = getBaseToken(clientDomain, memo, webAuthAccount, transactionId);

    // add lang to token
    Map<String, String> data = new HashMap<>();
    data.put("lang", lang);
    // add txn_fields to token
    UrlConstructorHelper.addTxnFields(assetService, data, txn, config.getTxnFields());
    token.claim("data", data);

    // build url
    String baseUrl = config.getBaseUrl();
    URI uri = new URI(baseUrl);
    return new URIBuilder()
        .setScheme(uri.getScheme())
        .setHost(uri.getHost())
        .setPort(uri.getPort())
        .setPath(uri.getPath())
        .addParameter("transaction_id", transactionId)
        .addParameter("token", jwtService.encode(token))
        .build()
        .toURL()
        .toString();
  }

  public abstract MoreInfoUrlJwt getBaseToken(
      String clientDomain, String webAuthAccount, String webAuthAccountMemo, String transactionId);
}
