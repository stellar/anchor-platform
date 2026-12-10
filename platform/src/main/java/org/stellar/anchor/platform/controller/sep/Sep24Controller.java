package org.stellar.anchor.platform.controller.sep;

import static org.stellar.anchor.platform.utils.RequestLoggerFilter.ATTRIBUTE_CLIENT_IP_ADDRESS;
import static org.stellar.anchor.util.Log.*;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.SepExceptionResponse;
import org.stellar.anchor.api.sep.sep24.*;
import org.stellar.anchor.auth.WebAuthJwt;
import org.stellar.anchor.platform.condition.OnAllSepsEnabled;
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter;
import org.stellar.anchor.sep24.Sep24Service;

@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/sep24")
@OnAllSepsEnabled(seps = {"sep24"})
public class Sep24Controller {
  private final Sep24Service sep24Service;
  private final TransactionCreationRateLimiter rateLimiter;

  Sep24Controller(Sep24Service sep24Service, TransactionCreationRateLimiter rateLimiter) {
    this.sep24Service = sep24Service;
    this.rateLimiter = rateLimiter;
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/info",
      method = {RequestMethod.GET})
  public InfoResponse getInfo() {
    debug("/info");
    return sep24Service.getInfo();
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions/deposit/interactive",
      consumes = {MediaType.APPLICATION_JSON_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.POST})
  public InteractiveTransactionResponse deposit(
      HttpServletRequest request, @RequestBody HashMap<String, String> requestData)
      throws AnchorException, MalformedURLException, URISyntaxException {
    debug("/deposit", Sep24RequestLogView.from(requestData));
    WebAuthJwt token = SepRequestHelper.getToken(request);
    rateLimiter.checkAndRecord(token);
    requestData.put(ATTRIBUTE_CLIENT_IP_ADDRESS, SepRequestHelper.getClientIpAddress(request));
    InteractiveTransactionResponse itr = sep24Service.deposit(token, requestData);
    info("interactive redirection:", itr);
    return itr;
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions/deposit/interactive",
      method = {RequestMethod.POST},
      consumes = {MediaType.MULTIPART_FORM_DATA_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE})
  public InteractiveTransactionResponse depositAllType(HttpServletRequest request)
      throws AnchorException, MalformedURLException, URISyntaxException {
    HashMap<String, String> requestData = new HashMap<>();
    for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
      requestData.put(entry.getKey(), entry.getValue()[0]);
    }

    return deposit(request, requestData);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions/withdraw/interactive",
      consumes = {MediaType.APPLICATION_JSON_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.POST})
  public InteractiveTransactionResponse withdraw(
      HttpServletRequest request, @RequestBody HashMap<String, String> requestData)
      throws AnchorException, MalformedURLException, URISyntaxException {
    debug("/withdraw", Sep24RequestLogView.from(requestData));
    WebAuthJwt token = SepRequestHelper.getToken(request);
    rateLimiter.checkAndRecord(token);
    requestData.put(ATTRIBUTE_CLIENT_IP_ADDRESS, SepRequestHelper.getClientIpAddress(request));
    InteractiveTransactionResponse itr = sep24Service.withdraw(token, requestData);
    info("interactive redirection:", itr);
    return itr;
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions/withdraw/interactive",
      method = {RequestMethod.POST},
      consumes = {MediaType.MULTIPART_FORM_DATA_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE})
  public InteractiveTransactionResponse withdrawAllType(HttpServletRequest request)
      throws AnchorException, MalformedURLException, URISyntaxException {
    HashMap<String, String> requestData = new HashMap<>();
    for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
      requestData.put(entry.getKey(), entry.getValue()[0]);
    }

    return withdraw(request, requestData);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions",
      consumes = {MediaType.APPLICATION_JSON_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.GET})
  public GetTransactionsResponse getTransactions(
      HttpServletRequest request, @RequestBody(required = false) GetTransactionsRequest tr)
      throws SepException, MalformedURLException, URISyntaxException {
    debug("/transactions", tr);
    WebAuthJwt token = SepRequestHelper.getToken(request);
    return sep24Service.findTransactions(token, tr);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transactions",
      consumes = {MediaType.ALL_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.GET})
  public GetTransactionsResponse getTransactions(
      HttpServletRequest request,
      @RequestParam(value = "asset_code") String assetCode,
      @RequestParam(required = false, value = "kind") String kind,
      @RequestParam(required = false, value = "limit") String limit,
      @RequestParam(required = false, value = "paging_id") String pagingId,
      @RequestParam(required = false, value = "no_older_than") String noOlderThan,
      @RequestParam(required = false, value = "lang") String lang)
      throws MalformedURLException, URISyntaxException, SepException {
    Integer parsedLimit = SepRequestHelper.parseLimit(limit);
    debugF(
        "/transactions asset_code={} kind={} limit={} no_older_than={} paging_id={}",
        SepRequestHelper.forLog(assetCode),
        SepRequestHelper.forLog(kind),
        parsedLimit,
        SepRequestHelper.forLog(noOlderThan),
        SepRequestHelper.forLog(pagingId));
    GetTransactionsRequest gtr =
        GetTransactionsRequest.of(assetCode, kind, parsedLimit, noOlderThan, pagingId, lang);
    return getTransactions(request, gtr);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transaction",
      consumes = {MediaType.APPLICATION_JSON_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.GET})
  public Sep24GetTransactionResponse getTransaction(
      HttpServletRequest request, @RequestBody(required = false) GetTransactionRequest tr)
      throws SepException, IOException, URISyntaxException {
    debug("/transaction", tr);
    WebAuthJwt token = SepRequestHelper.getToken(request);

    return sep24Service.findTransaction(token, tr);
  }

  @CrossOrigin(origins = "*")
  @RequestMapping(
      value = "/transaction",
      consumes = {MediaType.ALL_VALUE},
      produces = {MediaType.APPLICATION_JSON_VALUE},
      method = {RequestMethod.GET})
  public Sep24GetTransactionResponse getTransaction(
      HttpServletRequest request,
      @RequestParam(required = false, value = "id") String id,
      @RequestParam(required = false, value = "external_transaction_id")
          String externalTransactionId,
      @RequestParam(required = false, value = "stellar_transaction_id") String stellarTransactionId,
      @RequestParam(required = false, value = "lang") String lang)
      throws SepException, IOException, URISyntaxException {
    debugF(
        "/transaction id={} external_transaction_id={} stellar_transaction_id={}",
        id,
        externalTransactionId,
        stellarTransactionId);
    GetTransactionRequest tr =
        new GetTransactionRequest(id, stellarTransactionId, externalTransactionId, lang);
    return getTransaction(request, tr);
  }

  @ExceptionHandler({MethodArgumentNotValidException.class, SepValidationException.class})
  @ResponseStatus(value = HttpStatus.BAD_REQUEST)
  SepExceptionResponse handleValidation(Exception ex) {
    return new SepExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler({SepNotFoundException.class})
  @ResponseStatus(value = HttpStatus.NOT_FOUND)
  SepExceptionResponse handleNotFound(Exception ex) {
    return new SepExceptionResponse(ex.getMessage());
  }
}
