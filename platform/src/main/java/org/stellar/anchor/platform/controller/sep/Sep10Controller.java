package org.stellar.anchor.platform.controller.sep;

import static org.stellar.anchor.util.Log.*;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.SepAuthorizationExceptionResponse;
import org.stellar.anchor.api.sep.SepExceptionResponse;
import org.stellar.anchor.api.sep.sep10.ChallengeRequest;
import org.stellar.anchor.api.sep.sep10.ChallengeResponse;
import org.stellar.anchor.api.sep.sep10.ValidationRequest;
import org.stellar.anchor.api.sep.sep10.ValidationResponse;
import org.stellar.anchor.platform.condition.OnAllSepsEnabled;
import org.stellar.anchor.sep10.Sep10Service;
import org.stellar.sdk.exception.InvalidSep10ChallengeException;

@RestController
@CrossOrigin(origins = "*")
@OnAllSepsEnabled(seps = {"sep10"})
public class Sep10Controller {

  /** Longest exception message written to the log for a rejected request. */
  private static final int MAX_LOGGED_MESSAGE_LENGTH = 256;

  /** Longest text written for a rejected request, with its causes. */
  private static final int MAX_LOGGED_CAUSES_LENGTH = 2048;

  /** How many levels of causes are written. */
  private static final int MAX_LOGGED_CAUSE_DEPTH = 5;

  /** Characters that could start a new log line or change how a terminal shows it. */
  private static final Pattern CONTROL_CHARACTERS =
      Pattern.compile("[\\p{Cntrl}\\x{85}\\x{2028}\\x{2029}]");

  private static final String ELLIPSIS = "...";

  private final Sep10Service sep10Service;

  public Sep10Controller(Sep10Service sep10Service) {
    this.sep10Service = sep10Service;
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/auth",
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.GET})
  public ChallengeResponse createChallenge(
      @RequestParam(name = "account") String account,
      @RequestParam(required = false, name = "memo") String memo,
      @RequestParam(required = false, name = "home_domain") String homeDomain,
      @RequestParam(required = false, name = "client_domain") String clientDomain,
      @RequestHeader(required = false, name = "Authorization") String authorization)
      throws SepException, BadRequestException {
    debugF(
        "GET /auth account={} memo={} home_domain={}, client_domain={}",
        SepRequestHelper.forLog(account),
        SepRequestHelper.forLog(memo),
        SepRequestHelper.forLog(homeDomain),
        SepRequestHelper.forLog(clientDomain));
    ChallengeRequest challengeRequest =
        ChallengeRequest.builder()
            .account(account)
            .memo(memo)
            .homeDomain(homeDomain)
            .clientDomain(clientDomain)
            .build();
    return sep10Service.createChallenge(challengeRequest, authorization);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/auth",
      consumes = {MediaType.APPLICATION_FORM_URLENCODED_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.POST})
  public ValidationResponse validateChallenge(
      @RequestParam(name = "transaction") String transaction) throws SepException, IOException {
    debugF("POST /auth");
    return validateChallenge(ValidationRequest.of(transaction));
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/auth",
      consumes = {MediaType.APPLICATION_JSON_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.POST})
  public ValidationResponse validateChallenge(
      @RequestBody(required = false) ValidationRequest validationRequest)
      throws SepException, IOException {
    debug("POST /auth details:", validationRequest);
    return sep10Service.validateChallenge(validationRequest);
  }

  @ExceptionHandler({
    SepException.class,
    SepValidationException.class,
    InvalidSep10ChallengeException.class,
    URISyntaxException.class
  })
  @ResponseStatus(value = HttpStatus.BAD_REQUEST)
  public SepExceptionResponse handleSepValidationException(Exception ex) {
    // A client error needs no stack trace; the message can repeat a request value, so cut it. The
    // causes are the only record of why a client_domain could not be read.
    StringBuilder description = new StringBuilder();
    describe(ex, 0, description);
    infoF(
        "SEP-10 request rejected: {}",
        CONTROL_CHARACTERS
            .matcher(abbreviate(description.toString(), MAX_LOGGED_CAUSES_LENGTH))
            .replaceAll("_"));
    return new SepExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler({
    SepNotAuthorizedException.class,
  })
  @ResponseStatus(value = HttpStatus.FORBIDDEN)
  public SepAuthorizationExceptionResponse handleSepAuthorizationException(Exception ex) {
    errorEx(ex);
    return new SepAuthorizationExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler({
    SepMissingAuthHeaderException.class,
  })
  @ResponseStatus(value = HttpStatus.UNAUTHORIZED)
  public SepExceptionResponse handleSepMissingAuthHeaderExceptionException(Exception ex) {
    errorEx(ex);
    return new SepExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler(RestClientException.class)
  @ResponseStatus(value = HttpStatus.SERVICE_UNAVAILABLE)
  public SepExceptionResponse handleRestClientException(RestClientException ex) {
    errorEx(ex);
    return new SepExceptionResponse(ex.getMessage());
  }

  /** Appends the class and message of an exception, of its causes and of its suppressed ones. */
  private static void describe(Throwable ex, int depth, StringBuilder out) {
    out.append(ex.getClass().getSimpleName())
        .append(": ")
        .append(abbreviate(ex.getMessage(), MAX_LOGGED_MESSAGE_LENGTH));
    if (depth == MAX_LOGGED_CAUSE_DEPTH) {
      return;
    }
    if (ex.getCause() != null) {
      out.append("; caused by: ");
      describe(ex.getCause(), depth + 1, out);
    }
    for (Throwable suppressed : ex.getSuppressed()) {
      if (out.length() > MAX_LOGGED_CAUSES_LENGTH) {
        return;
      }
      out.append(" (suppressed: ");
      describe(suppressed, depth + 1, out);
      out.append(")");
    }
  }

  private static String abbreviate(String message, int max) {
    if (message == null || message.length() <= max) {
      return message;
    }
    return message.substring(0, max - ELLIPSIS.length()) + ELLIPSIS;
  }
}
