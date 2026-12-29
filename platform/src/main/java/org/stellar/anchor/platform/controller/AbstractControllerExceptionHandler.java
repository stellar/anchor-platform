package org.stellar.anchor.platform.controller;

import static io.sentry.Sentry.*;
import static org.stellar.anchor.util.Log.*;

import jakarta.persistence.PersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.transaction.NotSupportedException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpMediaTypeException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.stellar.anchor.api.exception.*;
import org.stellar.anchor.api.sep.CustomerInfoNeededResponse;
import org.stellar.anchor.api.sep.SepExceptionResponse;
import org.stellar.anchor.platform.utils.JsonArrayLimitException;
import org.stellar.anchor.platform.utils.JsonStructureLimitException;
import org.stellar.anchor.platform.utils.RequestBodyReadDeadlineValve;
import org.stellar.anchor.platform.utils.RequestBodySizeLimitFilter;
import org.stellar.anchor.platform.utils.RpcUtil;

public abstract class AbstractControllerExceptionHandler {
  static final String INTERNAL_ERROR_MESSAGE = "An internal error occurred.";
  static final String MULTIPART_ERROR_MESSAGE = "The multipart request could not be read.";

  /** The longest exception message sent to Sentry, the same cap as the ERROR log line. */
  static final int MAX_SENTRY_MESSAGE = 1000;

  private static final String ELLIPSIS = "...";

  @ResponseStatus(HttpStatus.BAD_REQUEST)
  @ExceptionHandler({SepValidationException.class, BadRequestException.class})
  public SepExceptionResponse handleBadRequest(AnchorException ex) {
    debugF("Bad request: {}", ex.getMessage());
    return new SepExceptionResponse(ex.getMessage());
  }

  @ResponseStatus(HttpStatus.BAD_REQUEST)
  @ExceptionHandler(MissingServletRequestParameterException.class)
  public SepExceptionResponse handleMissingParams(MissingServletRequestParameterException ex) {
    debugF("Missing server request parameters: {}", ex.getMessage());
    String name = ex.getParameterName();
    return new SepExceptionResponse(String.format("The \"%s\" parameter is missing.", name));
  }

  /**
   * A request parameter that does not convert to its declared type is a client error. Spring puts
   * the rejected value into the exception message and its cause, so neither is logged nor echoed:
   * the answer names the parameter and the log line gives the length.
   */
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public SepExceptionResponse handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
    String name = ex.getName();
    if (ex.getValue() instanceof String) {
      debugF("Invalid request parameter: {}, length={}", name, ((String) ex.getValue()).length());
    } else {
      debugF("Invalid request parameter: {}", name);
    }
    return new SepExceptionResponse(String.format("The \"%s\" parameter is invalid.", name));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<?> handleRandomException(HttpMessageNotReadableException ex) {
    for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
      if (cause instanceof RequestBodySizeLimitFilter.RequestBodyTooLargeException) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .body(new SepExceptionResponse("The request body is too large."));
      }
      if (cause instanceof RequestBodyReadDeadlineValve.RequestBodyReadTimeoutException) {
        return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT)
            .body(new SepExceptionResponse("The request body took too long to arrive."));
      }
      if (cause instanceof JsonStructureLimitException) {
        JsonStructureLimitException limit = (JsonStructureLimitException) cause;
        warnLimit(limit.getLimitName(), limit.getLimit());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(new SepExceptionResponse("The request body is too complex."));
      }
      if (cause instanceof JsonArrayLimitException) {
        JsonArrayLimitException limit = (JsonArrayLimitException) cause;
        return handleArrayLimit(limit);
      }
    }
    // The message carries what the parser read (Gson's path names the member), so only its kind and
    // length are logged.
    Throwable root = ex;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    String message = ex.getMessage();
    debugF(
        "Spring is unable to read HTTP message: {}, length={}",
        root.getClass().getSimpleName(),
        message == null ? 0 : message.length());
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .body(new SepExceptionResponse("Your request body is wrong in some way."));
  }

  /**
   * A multipart body that Tomcat could not parse: malformed, over Tomcat's part limits, or refused
   * by {@link org.stellar.anchor.platform.utils.MultipartPartHeaderLimitValve}. The cause's message
   * repeats parts of the request, so the answer is a fixed text.
   */
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  @ExceptionHandler(MultipartException.class)
  public SepExceptionResponse handleMultipartError(MultipartException ex) {
    debugF("The multipart request could not be read: {}", ex.getMessage());
    return new SepExceptionResponse(MULTIPART_ERROR_MESSAGE);
  }

  @ResponseStatus(HttpStatus.FORBIDDEN)
  @ExceptionHandler({SepNotAuthorizedException.class, UnauthorizedException.class})
  public SepExceptionResponse handleAuthError(SepException ex) {
    debugF("SEP-10 authorization failure: {}", ex.getMessage());
    return new SepExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler(SepCustomerInfoNeededException.class)
  @ResponseStatus(value = HttpStatus.FORBIDDEN)
  public CustomerInfoNeededResponse handle(SepCustomerInfoNeededException ex) {
    debugF("Customer information is needed: {}", ex.getMessage());
    return new CustomerInfoNeededResponse(ex.getFields());
  }

  @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
  @ExceptionHandler(SepRateLimitExceededException.class)
  public SepExceptionResponse handleRateLimitExceeded(SepRateLimitExceededException ex) {
    debugF("Rate limit exceeded: {}", ex.getMessage());
    return new SepExceptionResponse(ex.getMessage());
  }

  @ResponseStatus(HttpStatus.NOT_IMPLEMENTED)
  @ExceptionHandler({SepNotImplementedException.class, NotSupportedException.class})
  public SepExceptionResponse handleNotImplementedError(Exception ex) {
    errorF("Not implemented: {}", ex.getMessage());
    return new SepExceptionResponse(ex.getMessage());
  }

  // HTTP code: 502
  // Received an invalid response from the upstream server.
  @ResponseStatus(HttpStatus.BAD_GATEWAY)
  @ExceptionHandler({ServerErrorException.class})
  public SepExceptionResponse handleServerErrorException(Exception ex) {
    // The throw sites do not log, so this entry carries the cause chain and the stack trace.
    errorEx("An upstream server returned an invalid response.", ex);
    captureException(ex);
    return new SepExceptionResponse(ex.getMessage());
  }

  @ExceptionHandler({
    SepNotFoundException.class,
    NotFoundException.class,
    NoResourceFoundException.class,
    NoHandlerFoundException.class
  })
  @ResponseStatus(value = HttpStatus.NOT_FOUND)
  SepExceptionResponse handleNotFound(Exception ex) {
    traceF("Not found: {}", ex.getMessage());
    return new SepExceptionResponse(ex.getMessage());
  }

  /**
   * The exceptions Spring MVC raises with a status of their own: 405, 415, 406, 400 for a missing
   * header or part, and any {@code ResponseStatusException}. Every type listed is an {@link
   * ErrorResponse}. A status below 500 is a client error, so it is answered as declared and not
   * sent to Sentry. A status of 500 or above is handled as an internal error.
   */
  @ExceptionHandler({
    HttpRequestMethodNotSupportedException.class,
    HttpMediaTypeException.class,
    ServletRequestBindingException.class,
    MissingServletRequestPartException.class,
    MethodArgumentNotValidException.class,
    ErrorResponseException.class
  })
  public ResponseEntity<SepExceptionResponse> handleSpringErrorResponse(Exception ex) {
    ErrorResponse error = (ErrorResponse) ex;
    HttpStatusCode status = error.getStatusCode();
    if (status.is5xxServerError()) {
      return ResponseEntity.internalServerError().body(handleInternalError(ex));
    }
    debugF("Request rejected: {}, status={}", ex.getClass().getSimpleName(), status.value());
    String detail = error.getBody().getDetail();
    // Set the content type so the body is written even when the Accept header excludes JSON.
    return ResponseEntity.status(status)
        .headers(error.getHeaders())
        .contentType(MediaType.APPLICATION_JSON)
        .body(new SepExceptionResponse(detail != null ? detail : error.getBody().getTitle()));
  }

  @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
  @ExceptionHandler({Exception.class})
  public SepExceptionResponse handleInternalError(Exception ex) {
    errorEx(ex);
    captureException(forSentry(ex));
    // A persistence failure's message carries the driver error and the SQL statement. The
    // operator keeps it in the log and in Sentry; the caller gets a fixed text.
    if (hasPersistenceCause(ex)) {
      return new SepExceptionResponse(INTERNAL_ERROR_MESSAGE);
    }
    return new SepExceptionResponse(ex.getMessage());
  }

  /**
   * The exception to send to Sentry: the original when every message in its cause chain fits in
   * {@link #MAX_SENTRY_MESSAGE} characters, otherwise a copy with each class name, the start of
   * each message and the original frames, so a request value inside a message is not sent whole.
   */
  static Throwable forSentry(Throwable ex) {
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    boolean fits = true;
    for (Throwable cause = ex; cause != null && visited.add(cause); cause = cause.getCause()) {
      String message = cause.getMessage();
      if (message != null && message.length() > MAX_SENTRY_MESSAGE) {
        fits = false;
        break;
      }
    }
    if (fits) {
      return ex;
    }
    return boundedCopy(ex, Collections.newSetFromMap(new IdentityHashMap<>()));
  }

  private static RuntimeException boundedCopy(Throwable ex, Set<Throwable> visited) {
    visited.add(ex);
    String message = ex.getMessage();
    String header = ex.getClass().getName();
    if (message != null) {
      if (message.length() > MAX_SENTRY_MESSAGE) {
        message = message.substring(0, MAX_SENTRY_MESSAGE - ELLIPSIS.length()) + ELLIPSIS;
      }
      header = header + ": " + message;
    }
    Throwable cause = ex.getCause();
    RuntimeException copy =
        new RuntimeException(
            header, cause == null || visited.contains(cause) ? null : boundedCopy(cause, visited));
    copy.setStackTrace(ex.getStackTrace());
    return copy;
  }

  private static boolean hasPersistenceCause(Throwable ex) {
    // The visited set ends the walk on a cyclic cause chain, which `initCause` can build.
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable cause = ex; cause != null && visited.add(cause); cause = cause.getCause()) {
      if (cause instanceof DataAccessException
          || cause instanceof TransactionException
          || cause instanceof PersistenceException
          || cause instanceof SQLException) {
        return true;
      }
    }
    return false;
  }

  private ResponseEntity<?> handleArrayLimit(JsonArrayLimitException limit) {
    if (limit.getMember() == null) {
      // A JSON-RPC batch over rpc.batch_size_limit keeps the answer it had before the body was
      // bounded: HTTP 200 with the batch limit error.
      warnLimit("rpc.batch_size_limit", limit.getLimit());
      return ResponseEntity.ok(List.of(RpcUtil.getRpcBatchLimitErrorResponse(limit.getLimit())));
    }
    warnLimit(limit.getMember(), limit.getLimit());
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .body(
            new SepExceptionResponse(
                String.format("The number of records exceeds the limit of %d.", limit.getLimit())));
  }

  /** Logs the refusal: the route, the limit and its value, never the body. */
  private static void warnLimit(String limitName, int limit) {
    String route = "unknown";
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes) {
      HttpServletRequest request =
          ((ServletRequestAttributes) RequestContextHolder.getRequestAttributes()).getRequest();
      route = request.getMethod() + " " + request.getRequestURI();
    }
    warnF("Rejecting {}: the request body exceeds the limit {} of {}", route, limitName, limit);
  }
}
