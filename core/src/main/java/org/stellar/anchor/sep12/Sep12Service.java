package org.stellar.anchor.sep12;

import static org.stellar.anchor.api.platform.PlatformTransactionData.Sep.SEP_12;
import static org.stellar.anchor.util.Log.infoF;
import static org.stellar.anchor.util.MetricConstants.*;
import static org.stellar.anchor.util.MetricConstants.SEP12_CUSTOMER;
import static org.stellar.anchor.util.SepHelper.isValidSepTransactionId;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.stellar.anchor.api.callback.*;
import org.stellar.anchor.api.event.AnchorEvent;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.platform.GetTransactionResponse;
import org.stellar.anchor.api.sep.sep12.*;
import org.stellar.anchor.api.shared.StellarId;
import org.stellar.anchor.apiclient.PlatformApiClient;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.client.ClientService;
import org.stellar.anchor.event.EventService;
import org.stellar.anchor.sep31.CustomerOwnershipReconciliation;
import org.stellar.anchor.sep31.OwnerKeyResolver;
import org.stellar.anchor.sep31.Sep31CustomerIdOwnerStore;
import org.stellar.anchor.sep9.Sep9ValueLimits;
import org.stellar.anchor.util.Log;
import org.stellar.anchor.util.MemoHelper;
import org.stellar.sdk.xdr.MemoType;

public class Sep12Service {
  // Ceilings applied before a caller's value reaches MemoHelper or the callback customer lookup.
  // The longest valid memo is 44 characters (base64 of a 32-byte hash), memo_type names are at
  // most 6, and the known customer types at most 15.
  static final int MAX_MEMO_LENGTH = 64;
  static final int MAX_MEMO_TYPE_LENGTH = 16;
  static final int MAX_TYPE_LENGTH = 64;

  private final CustomerIntegration customerIntegration;
  private final Counter sep12GetCustomerCounter =
      Metrics.counter(SEP12_CUSTOMER, TYPE, TV_SEP12_GET_CUSTOMER);
  private final Counter sep12PutCustomerCounter =
      Metrics.counter(SEP12_CUSTOMER, TYPE, TV_SEP12_PUT_CUSTOMER);
  private final Counter sep12DeleteCustomerCounter =
      Metrics.counter(SEP12_CUSTOMER, TYPE, TV_SEP12_DELETE_CUSTOMER);
  private final PlatformApiClient platformApiClient;
  private final EventService.Session eventSession;
  private final Sep31CustomerIdOwnerStore customerIdOwnerStore;
  private final OwnerKeyResolver ownerKeyResolver;

  public Sep12Service(
      CustomerIntegration customerIntegration,
      PlatformApiClient platformApiClient,
      EventService eventService,
      Sep31CustomerIdOwnerStore customerIdOwnerStore,
      ClientService clientService) {
    this.customerIntegration = customerIntegration;
    this.platformApiClient = platformApiClient;
    this.eventSession =
        eventService.createSession(this.getClass().getName(), EventService.EventQueue.TRANSACTION);
    this.customerIdOwnerStore = customerIdOwnerStore;
    this.ownerKeyResolver = new OwnerKeyResolver(clientService);

    Log.info("Sep12Service initialized.");
  }

  public Sep12GetCustomerResponse getCustomer(WebAuthJwt token, Sep12GetCustomerRequest request)
      throws AnchorException {
    fillIdentityFromToken(request, token);
    validateGetOrPutRequest(request, token);

    GetCustomerResponse response =
        customerIntegration.getCustomer(GetCustomerRequest.from(request));
    Sep12GetCustomerResponse res = GetCustomerResponse.to(response);

    // increment counter
    sep12GetCustomerCounter.increment();
    return res;
  }

  public Sep12PutCustomerResponse putCustomer(WebAuthJwt token, Sep12PutCustomerRequest request)
      throws AnchorException {
    // Before anything reads or copies the values: a long value costs far more heap when it is
    // written as the PUT /customer body than it takes in the request.
    Sep9ValueLimits.check(request);

    boolean isNewCustomer = request.getId() == null && request.getTransactionId() == null;

    fillIdentityFromToken(request, token);

    validateGetOrPutRequest(request, token);

    if (StringUtils.isNotEmpty(request.getBirthDate())) {
      if (!isValidISO8601Date(request.getBirthDate())) {
        throw new SepValidationException(
            "Invalid 'birth_date'. Expected format: YYYY-MM-DD (e.g., 1987-12-11)");
      }
    }
    if (StringUtils.isNotEmpty(request.getIdIssueDate())) {
      if (!isValidISO8601Date(request.getIdIssueDate())) {
        throw new SepValidationException(
            "Invalid 'id_issue_date'. Expected format: YYYY-MM-DD (e.g., 1987-12-11)");
      }
    }
    if (StringUtils.isNotEmpty(request.getIdExpirationDate())) {
      if (!isValidISO8601Date(request.getIdExpirationDate())) {
        throw new SepValidationException(
            "Invalid 'id_expiration_date'. Expected format: YYYY-MM-DD (e.g., 1987-12-11)");
      }
    }

    if (isNewCustomer) {
      GetCustomerResponse existing;
      try {
        existing =
            customerIntegration.getCustomer(
                GetCustomerRequest.builder()
                    .account(request.getAccount())
                    .memo(request.getMemo())
                    .memoType(request.getMemoType())
                    .type(request.getType())
                    .build());
      } catch (NotFoundException e) {
        existing = null;
      } catch (Exception e) {
        throw new ServerErrorException("unable to verify customer ownership", e);
      }

      if (existing != null
          && existing.getId() != null
          && customerIdOwnerStore.isClaimed(existing.getId())
          && !customerIdOwnerStore.verify(
              existing.getId(), ownerKeyResolver.ownerKey(token), token.getOwnerMemo())
          && !CustomerOwnershipReconciliation.tryReconcile(
              customerIdOwnerStore,
              ownerKeyResolver,
              customerIntegration,
              existing.getId(),
              token,
              request.getType())) {
        throw new SepNotAuthorizedException(
            "customer id returned by the business server is already claimed by another client");
      }
    }

    PutCustomerResponse updatedCustomer =
        customerIntegration.putCustomer(PutCustomerRequest.from(request));

    String clientName = token.getClientName();

    if (isNewCustomer) {
      String ownerMemo = token.getOwnerMemo();
      String claimant = ownerKeyResolver.ownerKey(token);

      if (!customerIdOwnerStore.isClaimed(updatedCustomer.getId())) {
        GetCustomerResponse callbackCustomer;
        try {
          callbackCustomer =
              customerIntegration.getCustomer(
                  GetCustomerRequest.builder()
                      .account(request.getAccount())
                      .memo(request.getMemo())
                      .memoType(request.getMemoType())
                      .type(request.getType())
                      .build());
        } catch (Exception e) {
          throw new ServerErrorException("unable to verify customer ownership", e);
        }
        if (callbackCustomer == null || !updatedCustomer.getId().equals(callbackCustomer.getId())) {
          throw new SepNotAuthorizedException(
              "customer id returned by the business server is already claimed by another client");
        }
      }

      boolean owned =
          customerIdOwnerStore.verifyOrClaim(updatedCustomer.getId(), claimant, ownerMemo);

      if (!owned
          && !CustomerOwnershipReconciliation.tryReconcile(
              customerIdOwnerStore,
              ownerKeyResolver,
              customerIntegration,
              updatedCustomer.getId(),
              token,
              request.getType())) {
        throw new SepNotAuthorizedException(
            "customer id returned by the business server is already claimed by another client");
      }
    }

    eventSession.publish(
        AnchorEvent.builder()
            .id(UUID.randomUUID().toString())
            .sep(SEP_12.getSep().toString())
            .type(AnchorEvent.Type.CUSTOMER_UPDATED)
            .clientName(clientName)
            .clientDomain(token.getClientDomain())
            .customer(GetCustomerResponse.to(updatedCustomer))
            .build());

    // increment counter
    sep12PutCustomerCounter.increment();
    return Sep12PutCustomerResponse.builder().id(updatedCustomer.getId()).build();
  }

  /**
   * A request that names no customer means the one the token identifies: its account and, when the
   * token carries a memo or a muxed id, that memo.
   */
  private static void fillIdentityFromToken(Sep12CustomerRequestBase request, WebAuthJwt token) {
    if (request.getAccount() == null
        && token.getAccount() != null
        && request.getId() == null
        && request.getTransactionId() == null) {
      request.setAccount(token.getAccount());

      if (request.getMemo() == null && token.getOwnerMemo() != null) {
        request.setMemo(token.getOwnerMemo());
        request.setMemoType(MemoHelper.memoTypeAsString(MemoType.MEMO_ID));
      }
    }
  }

  public void deleteCustomer(WebAuthJwt token, String account, String memo, String memoType)
      throws AnchorException {
    boolean isAccountAuthenticated =
        Stream.of(token.getAccount(), token.getMuxedAccount())
            .filter(Objects::nonNull)
            .anyMatch(tokenAccount -> Objects.equals(tokenAccount, account));

    boolean isMemoMissingAuthentication = false;
    String muxedAccountId = Objects.toString(token.getMuxedAccountId(), null);
    boolean isOwnMuxedAddress =
        muxedAccountId != null && Objects.equals(token.getMuxedAccount(), account);
    if (muxedAccountId != null) {
      if (isOwnMuxedAddress) {
        // The muxed address already names the sub-account, so the memo may be left out.
        isMemoMissingAuthentication = memo != null && !Objects.equals(muxedAccountId, memo);
      } else {
        isMemoMissingAuthentication = !Objects.equals(muxedAccountId, memo);
      }
    } else if (token.getAccountMemo() != null) {
      isMemoMissingAuthentication = !Objects.equals(token.getAccountMemo(), memo);
    }

    if (!isAccountAuthenticated || isMemoMissingAuthentication) {
      infoF("Requester ({}) not authorized to delete account ({})", token.getAccount(), account);
      throw new SepNotAuthorizedException(
          String.format(
              "Not authorized to delete account [%s] with memo [%s]", account, abbreviate(memo)));
    }

    // PUT stores a muxed caller's customer as (base account, muxed id, "id"); look it up the same
    // way. A memo sent without its type is an id memo, as on GET and PUT.
    String lookupAccount = account;
    String lookupMemo = memo;
    String lookupMemoType = memoType;
    if (isOwnMuxedAddress) {
      lookupAccount = token.getAccount();
      lookupMemo = muxedAccountId;
      lookupMemoType = MemoHelper.memoTypeAsString(MemoType.MEMO_ID);
    } else if (StringUtils.isEmpty(memo)) {
      // As on GET and PUT, a memo type means nothing without a memo.
      lookupMemo = null;
      lookupMemoType = null;
    } else {
      if (memoType == null || token.getOwnerMemo() != null) {
        // SEP-12: when the token carries a memo, the memo type can be ignored, as on GET and PUT.
        lookupMemoType = MemoHelper.memoTypeAsString(MemoType.MEMO_ID);
      }
      checkMemo(lookupMemo, lookupMemoType);
    }

    boolean existingCustomerMatch = false;
    GetCustomerResponse existingCustomer =
        customerIntegration.getCustomer(
            GetCustomerRequest.builder()
                .account(lookupAccount)
                .memo(lookupMemo)
                .memoType(lookupMemoType)
                .build());
    if (existingCustomer != null && existingCustomer.getId() != null) {
      existingCustomerMatch = true;
      verifyCustomerIdOwner(existingCustomer.getId(), token);
      customerIntegration.deleteCustomer(existingCustomer.getId());
    }

    if (!existingCustomerMatch) {
      infoF(
          "No existing customer found for account={} memo={} memoType={}",
          lookupAccount,
          lookupMemo,
          lookupMemoType);
      throw new SepNotFoundException("User not found.");
    }

    // increment counter
    sep12DeleteCustomerCounter.increment();
  }

  private static final String ERR_CUSTOMER_ID_NOT_AUTHORIZED = "not authorized for customer id";

  /**
   * A customer id claimed in the owner registry belongs to the identity that registered it (client
   * name, account and memo). Like GET and PUT by id, a DELETE only reaches it for that identity or
   * for a legacy-key owner the business server confirms. An unclaimed id is the caller's by the
   * lookup that found it.
   */
  private void verifyCustomerIdOwner(String customerId, WebAuthJwt token)
      throws SepNotAuthorizedException {
    if (customerIdOwnerStore.isClaimed(customerId)
        && !customerIdOwnerStore.verify(
            customerId, ownerKeyResolver.ownerKey(token), token.getOwnerMemo(), false)
        && !CustomerOwnershipReconciliation.tryReconcile(
            customerIdOwnerStore, ownerKeyResolver, customerIntegration, customerId, token, null)) {
      throw new SepNotAuthorizedException(ERR_CUSTOMER_ID_NOT_AUTHORIZED);
    }
  }

  void validateGetOrPutRequest(Sep12CustomerRequestBase requestBase, WebAuthJwt token)
      throws SepException {
    if (requestBase.getType() != null && requestBase.getType().length() > MAX_TYPE_LENGTH) {
      throw new SepValidationException("Invalid 'type'");
    }
    boolean isIdPath = false;
    boolean isSep31TransactionLookup =
        requestBase.getTransactionId() != null
            && ("sep31-sender".equals(requestBase.getType())
                || "sep31-receiver".equals(requestBase.getType()));
    if (requestBase.getTransactionId() != null) {
      if (!isValidSepTransactionId(requestBase.getTransactionId())) {
        throw new SepNotAuthorizedException("The transaction specified does not exist");
      }
      try {
        // `transactionId` should be used in conjunction with customer type `type` (sep6,
        // sep31-sender, sep-31-receiver) to get the customer account and memo
        GetTransactionResponse txn =
            platformApiClient.getTransactionByRpc(requestBase.getTransactionId());

        // Verify transaction ownership.
        // SEP-31 stores the muxed M-address in creator.account, while SEP-6/24 store the
        // base G-address. Match against the corresponding token field accordingly.
        StellarId creator = txn.getCreator();
        String creatorAccount = creator != null ? creator.getAccount() : null;
        String tokenAccount =
            creatorAccount != null && creatorAccount.startsWith("M")
                ? token.getMuxedAccount()
                : token.getAccount();
        if (creator == null
            || !Objects.equals(creatorAccount, tokenAccount)
            || !Objects.equals(creator.getMemo(), token.getAccountMemo())) {
          throw new Exception("ownership check failed");
        }

        StellarId customer =
            "sep31-receiver".equals(requestBase.getType())
                ? txn.getCustomers().getReceiver()
                : txn.getCustomers().getSender();
        requestBase.setId(customer.getId());
        requestBase.setAccount(customer.getAccount());
        requestBase.setMemo(customer.getMemo());
      } catch (Exception e) {
        throw new SepNotAuthorizedException("The transaction specified does not exist");
      }
    }

    if (requestBase.getId() != null) {
      isIdPath = true;

      if (customerIdOwnerStore.isClaimed(requestBase.getId())) {
        // Same relaxation as SEP-31 `sender_id`/`receiver_id`, except for a custodial client, whose
        // owner key is shared by every end user so the memo alone keeps them apart.
        OwnerKeyResolver.Owner owner = ownerKeyResolver.resolve(token);
        boolean ignoreMemo = isSep31TransactionLookup && !owner.custodial();
        if (!customerIdOwnerStore.verify(
                requestBase.getId(), owner.key(), token.getOwnerMemo(), ignoreMemo)
            && !CustomerOwnershipReconciliation.tryReconcile(
                customerIdOwnerStore,
                ownerKeyResolver,
                customerIntegration,
                requestBase.getId(),
                token,
                requestBase.getType())) {
          throw new SepNotAuthorizedException(ERR_CUSTOMER_ID_NOT_AUTHORIZED);
        }

        requestBase.setAccount(null);
        requestBase.setMemo(null);
      } else {
        try {
          String tokenMemo =
              token.getMuxedAccountId() != null
                  ? token.getMuxedAccountId().toString()
                  : token.getAccountMemo();

          GetCustomerResponse owned =
              customerIntegration.getCustomer(
                  GetCustomerRequest.builder()
                      .memo(tokenMemo)
                      .memoType(tokenMemo != null ? "id" : null)
                      .account(token.getAccount())
                      .type(requestBase.getType())
                      .build());

          if (owned == null || !requestBase.getId().equals(owned.getId())) {
            throw new SepNotAuthorizedException(ERR_CUSTOMER_ID_NOT_AUTHORIZED);
          }

          requestBase.setAccount(token.getAccount());
        } catch (SepNotAuthorizedException e) {
          throw e;
        } catch (Exception e) {
          // log-and-throw: the 403 does not carry the cause, so this is its only record.
          Log.warnEx(e);
          throw new SepNotAuthorizedException(ERR_CUSTOMER_ID_NOT_AUTHORIZED);
        }
      }
    }

    try {
      validateRequestAndTokenAccounts(requestBase, token);

      if (!isIdPath) {
        validateRequestAndTokenMemos(requestBase, token);
      }

      updateRequestMemoAndMemoType(requestBase, token);
    } catch (SepException e) {
      if (isIdPath) throw new SepNotAuthorizedException(ERR_CUSTOMER_ID_NOT_AUTHORIZED);
      throw e;
    }
  }

  void validateRequestAndTokenAccounts(
      @NotNull Sep12CustomerRequestBase requestBase, @NotNull WebAuthJwt token)
      throws SepException {
    // Validate request.account - SEP-12 says: This field should match the `sub` value of the
    // decoded SEP-10 JWT.
    String tokenAccount = token.getAccount();
    String tokenMuxedAccount = token.getMuxedAccount();
    String customerAccount = requestBase.getAccount();
    if (customerAccount != null
        && Stream.of(tokenAccount, tokenMuxedAccount).noneMatch(customerAccount::equals)) {
      infoF(
          "Neither tokenAccount ({}) nor tokenMuxedAccount ({}) match customerAccount ({})",
          tokenAccount,
          tokenMuxedAccount,
          customerAccount);
      throw new SepNotAuthorizedException(
          "The account specified does not match authorization token");
    }
  }

  void validateRequestAndTokenMemos(Sep12CustomerRequestBase requestBase, @NotNull WebAuthJwt token)
      throws SepException {
    String tokenSubMemo = token.getAccountMemo();
    String tokenMuxedAccountId = Objects.toString(token.getMuxedAccountId(), null);
    String tokenMemo = tokenMuxedAccountId != null ? tokenMuxedAccountId : tokenSubMemo;
    // SEP-12 says: If the JWT's `sub` field does not contain a muxed account or memo then the memo
    // request parameters may contain any value.
    if (tokenMemo == null) {
      return;
    }

    // SEP-12 says: If a memo is present in the decoded JWT's `sub` value, it must match this
    // parameter value. If a muxed account is used as the JWT's `sub` value, memos sent in requests
    // must match the 64-bit integer subaccount ID of the muxed account. See the Shared Account's
    // section for more information.
    String requestMemo = requestBase.getMemo();
    if (Objects.equals(tokenMemo, requestMemo)) {
      return;
    }

    infoF(
        "request memo (length {}) does not match token memo ID ({}) authorized via SEP-10",
        requestMemo == null ? 0 : requestMemo.length(),
        tokenMemo);
    throw new SepNotAuthorizedException(
        "The memo specified does not match the memo ID authorized via SEP-10");
  }

  void updateRequestMemoAndMemoType(@NotNull Sep12CustomerRequestBase requestBase, WebAuthJwt token)
      throws SepException {
    String memo = requestBase.getMemo();
    if (memo == null) {
      requestBase.setMemoType(null);
      return;
    }
    String memoTypeId = MemoHelper.memoTypeAsString(MemoType.MEMO_ID);
    String memoType = Objects.toString(requestBase.getMemoType(), memoTypeId);
    // SEP-12 says: If a memo is present in the decoded JWT's `sub` value, this parameter
    // (memoType) can be ignored:
    if (token.getAccountMemo() != null || token.getMuxedAccountId() != null) {
      memoType = MemoHelper.memoTypeAsString(MemoType.MEMO_ID);
    }

    checkMemo(memo, memoType);

    requestBase.setMemo(memo);
    requestBase.setMemoType(memoType);
  }

  /** Refuses a memo or memo type that cannot be valid. The messages never repeat the value. */
  private static void checkMemo(String memo, String memoType) throws SepValidationException {
    if (memoType != null && memoType.length() > MAX_MEMO_TYPE_LENGTH) {
      infoF("Invalid memo_type (length {})", memoType.length());
      throw new SepValidationException("Invalid 'memo_type'");
    }
    if (memo.length() > MAX_MEMO_LENGTH) {
      infoF("Invalid memo (length {}) for memo_type ({})", memo.length(), memoType);
      throw new SepValidationException("Invalid 'memo' for 'memo_type'");
    }
    try {
      MemoHelper.makeMemo(memo, memoType);
    } catch (Exception e) {
      infoF("Invalid memo (length {}) for memo_type ({})", memo.length(), memoType);
      throw new SepValidationException("Invalid 'memo' for 'memo_type'");
    }
  }

  private static String abbreviate(String value) {
    if (value == null || value.length() <= MAX_MEMO_LENGTH) {
      return value;
    }
    return value.substring(0, MAX_MEMO_LENGTH) + "...";
  }

  private boolean isValidISO8601Date(String dateStr) {
    try {
      LocalDate.parse(dateStr);
      return true;
    } catch (DateTimeParseException e) {
      try {
        ZonedDateTime.parse(dateStr);
        return true;
      } catch (DateTimeParseException e2) {
        return false;
      }
    }
  }
}
