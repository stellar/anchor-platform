package org.stellar.anchor.util;

import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.Gson;
import io.micrometer.core.instrument.Metrics;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.stellar.anchor.config.PII;
import org.stellar.anchor.config.Secret;

/** Logging utility functions. */
@SuppressWarnings("unused")
public class Log {
  /**
   * The longest exception message {@link #errorEx(String, Throwable)} writes, the same cap the SEP
   * error answer uses. A request value inside an exception message is cut there.
   */
  static final int MAX_LOGGED_EXCEPTION_MESSAGE = 1000;

  private static final String ELLIPSIS = "...";
  private static final String CAUSE_CAPTION = "Caused by: ";
  private static final String SUPPRESSED_CAPTION = "Suppressed: ";

  static final Gson gson;

  static {
    LogExclusionStrategy strategy = new LogExclusionStrategy();
    gson = GsonUtils.builder().setExclusionStrategies(strategy).create();
  }

  /**
   * Send debug log.
   *
   * @param message the debug message.
   */
  public static void debug(final String message) {
    logMessageWithJson(message, null, getLogger()::debug);
  }

  /**
   * Send the msg as DEBUG log and detail as JSON.
   *
   * @param message the debug message.
   * @param detail The additional object to be logged.
   */
  public static void debug(final String message, final Object detail) {
    Logger logger = getLogger();
    if (logger.isDebugEnabled()) {
      logMessageWithJson(message, detail, logger::debug);
    }
  }

  /**
   * Send detail to INFO log in JSON format.
   *
   * @param detail The additional object to be logged.
   */
  public static void debug(final Object detail) {
    Logger logger = getLogger();
    if (logger.isDebugEnabled()) {
      logMessageWithJson(null, detail, logger::debug);
    }
  }

  /**
   * Send debug log with a specified format.
   *
   * @param format The format
   * @param args The arguments of the format
   */
  public static void debugF(final String format, final Object... args) {
    Logger logger = getLogger();
    logger.debug(format, args);
  }

  /**
   * Send message to ERROR log.
   *
   * @param msg The message
   */
  public static void error(final String msg) {
    Logger logger = getLogger();
    logger.error(msg);
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Send msg as ERROR log and detail in JSON format.
   *
   * @param message the debug message.
   * @param detail The additional object to be logged.
   */
  public static void error(final String message, final Object detail) {
    Logger logger = getLogger();
    if (detail instanceof Exception) {
      Exception ex = (Exception) detail;

      if (logger.isErrorEnabled()) {
        logMessageWithJson(
            message,
            Arrays.stream(ex.getStackTrace())
                .map(StackTraceElement::toString)
                .collect(Collectors.joining("\n")),
            logger::error);
      }
      return;
    } else if (logger.isErrorEnabled()) {
      logMessageWithJson(message, detail, logger::error);
    }
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Send detail to ERROR log in JSON format.
   *
   * @param detail The additional object to be logged.
   */
  public static void error(final Object detail) {
    Logger logger = getLogger();
    if (logger.isErrorEnabled()) {
      logMessageWithJson(null, detail, logger::error);
    }
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Send exception ERROR log.
   *
   * @param ex The exception.
   */
  public static void errorEx(final Throwable ex) {
    errorEx(null, ex);
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Send exception ERROR log with a message.
   *
   * @param ex The exception.
   * @param msg The error message.
   */
  public static void errorEx(final String msg, final Throwable ex) {
    Logger logger = getLogger();
    StringWriter sw = new StringWriter();
    PrintWriter pw = new PrintWriter(sw);
    if (msg != null) {
      pw.println(msg);
    }
    printStackTrace(ex, pw);
    pw.flush();
    logger.error(sw.toString());
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Writes the stack trace the way {@link Throwable#printStackTrace(PrintWriter)} does, with every
   * exception message cut to {@link #MAX_LOGGED_EXCEPTION_MESSAGE} characters. When every message
   * fits, the text is the same as {@code printStackTrace}'s.
   */
  static void printStackTrace(Throwable ex, PrintWriter pw) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    seen.add(ex);
    pw.println(header(ex));
    StackTraceElement[] trace = ex.getStackTrace();
    for (StackTraceElement element : trace) {
      pw.println("\tat " + element);
    }
    for (Throwable suppressed : ex.getSuppressed()) {
      printEnclosed(suppressed, pw, trace, SUPPRESSED_CAPTION, "\t", seen);
    }
    Throwable cause = ex.getCause();
    if (cause != null) {
      printEnclosed(cause, pw, trace, CAUSE_CAPTION, "", seen);
    }
  }

  private static void printEnclosed(
      Throwable ex,
      PrintWriter pw,
      StackTraceElement[] enclosingTrace,
      String caption,
      String prefix,
      Set<Throwable> seen) {
    if (!seen.add(ex)) {
      pw.println(prefix + caption + "[CIRCULAR REFERENCE: " + header(ex) + "]");
      return;
    }
    StackTraceElement[] trace = ex.getStackTrace();
    int m = trace.length - 1;
    int n = enclosingTrace.length - 1;
    while (m >= 0 && n >= 0 && trace[m].equals(enclosingTrace[n])) {
      m--;
      n--;
    }
    int framesInCommon = trace.length - 1 - m;
    pw.println(prefix + caption + header(ex));
    for (int i = 0; i <= m; i++) {
      pw.println(prefix + "\tat " + trace[i]);
    }
    if (framesInCommon != 0) {
      pw.println(prefix + "\t... " + framesInCommon + " more");
    }
    for (Throwable suppressed : ex.getSuppressed()) {
      printEnclosed(suppressed, pw, trace, SUPPRESSED_CAPTION, prefix + "\t", seen);
    }
    Throwable cause = ex.getCause();
    if (cause != null) {
      printEnclosed(cause, pw, trace, CAUSE_CAPTION, prefix, seen);
    }
  }

  /** {@link Throwable#toString()} with the message cut to the cap. */
  private static String header(Throwable ex) {
    String name = ex.getClass().getName();
    String message = ex.getLocalizedMessage();
    if (message == null) {
      return name;
    }
    if (message.length() > MAX_LOGGED_EXCEPTION_MESSAGE) {
      message = message.substring(0, MAX_LOGGED_EXCEPTION_MESSAGE - ELLIPSIS.length()) + ELLIPSIS;
    }
    return name + ": " + message;
  }

  /**
   * Send error log with a specified format.
   *
   * @param format The format
   * @param args The arguments of the format
   */
  public static void errorF(final String format, final Object... args) {
    Logger logger = getLogger();
    logger.error(format, args);
    Metrics.counter("logger", "type", "error").increment();
  }

  /**
   * Send msg as INFO log.
   *
   * @param message the debug message.
   */
  public static void info(final String message) {
    logMessageWithJson(message, null, getLogger()::info);
  }

  /**
   * Send msg as INFO log and detail in JSON format.
   *
   * @param message the debug message.
   * @param detail The additional object to be logged.
   */
  public static void info(final String message, final Object detail) {
    Logger logger = getLogger();
    if (logger.isInfoEnabled()) {
      logMessageWithJson(message, detail, logger::info);
    }
  }

  /**
   * Send detail to INFO log in JSON format.
   *
   * @param detail The additional object to be logged.
   */
  public static void info(final Object detail) {
    Logger logger = getLogger();
    if (logger.isInfoEnabled()) {
      logMessageWithJson(null, detail, logger::info);
    }
  }

  /**
   * Send INFO log with format.
   *
   * @param format The format
   * @param args The arguments of the format
   */
  public static void infoF(final String format, final Object... args) {
    Logger logger = getLogger();
    logger.info(format, args);
  }

  /**
   * Return a redacted version of the account, safe for logging. Values too short to truncate
   * without exposing them in full are masked instead of returned unchanged.
   *
   * @param account The Stellar account Id.
   * @return The shorter, or masked, version.
   */
  public static String shorter(final String account) {
    if (account == null || account.isEmpty()) {
      return account;
    }
    if (account.length() <= 11) {
      return "***";
    }
    return account.substring(0, 4) + "..." + account.substring(account.length() - 4);
  }

  /**
   * Send TRACE log.
   *
   * @param message the trace message.
   */
  public static void trace(final String message) {
    logMessageWithJson(message, null, getLogger()::trace);
  }

  /**
   * Send the msg as TRACE log and detail as JSON.
   *
   * @param message the trace message.
   * @param detail The additional object to be logged.
   */
  public static void trace(final String message, Object detail) {
    Logger logger = getLogger();
    if (logger.isTraceEnabled()) {
      logMessageWithJson(message, detail, logger::trace);
    }
  }

  /**
   * Send detail to TRACE log in JSON format.
   *
   * @param detail The additional object to be logged.
   */
  public static void trace(final Object detail) {
    Logger logger = getLogger();
    if (logger.isTraceEnabled()) {
      logMessageWithJson(null, detail, logger::trace);
    }
  }

  /**
   * Send TRACE log with format.
   *
   * @param format The format
   * @param args The arguments of the format
   */
  public static void traceF(final String format, final Object... args) {
    Logger logger = getLogger();
    logger.trace(format, args);
  }

  /**
   * Send message to WARN log.
   *
   * @param message The message
   */
  public static void warn(final String message) {

    logMessageWithJson(message, null, getLogger()::warn);
    Metrics.counter("logger", "type", "warn").increment();
  }

  /**
   * Send the msg as WARN log and detail as JSON.
   *
   * @param message the warn message.
   * @param detail The additional object to be logged.
   */
  public static void warn(final String message, Object detail) {
    Logger logger = getLogger();
    if (logger.isWarnEnabled()) {
      logMessageWithJson(message, detail, logger::warn);
    }
    Metrics.counter("logger", "type", "warn").increment();
  }

  /**
   * Send detail to WARN log in JSON format.
   *
   * @param detail The additional object to be logged.
   */
  public static void warn(final Object detail) {
    Logger logger = getLogger();
    if (logger.isWarnEnabled()) {
      logMessageWithJson(null, detail, logger::warn);
    }
    Metrics.counter("logger", "type", "warn").increment();
  }

  /**
   * Send exception WARN log.
   *
   * @param ex The exception.
   */
  public static void warnEx(final Throwable ex) {
    Logger logger = getLogger();
    StringWriter sw = new StringWriter();
    PrintWriter pw = new PrintWriter(sw);
    ex.printStackTrace(pw);
    logger.warn(sw.toString());
    Metrics.counter("logger", "type", "warn").increment();
  }

  /**
   * Send WARN log with format.
   *
   * @param format The format
   * @param args The arguments of the format
   */
  public static void warnF(final String format, final Object... args) {
    Logger logger = getLogger();
    logger.warn(format, args);
    Metrics.counter("logger", "type", "warn").increment();
  }

  public static Logger getLogger() {
    String cls = Thread.currentThread().getStackTrace()[3].getClassName();
    return LoggerFactory.getLogger(cls);
  }

  static void logMessageWithJson(
      final String message, final Object detail, final Consumer<String> output) {
    StringBuilder sb = new StringBuilder();
    if (message != null) {
      sb.append(message);
    }
    if (detail != null) {
      sb.append(gson.toJson(detail));
    }
    output.accept(sb.toString());
  }
}

class LogExclusionStrategy implements ExclusionStrategy {
  @Override
  public boolean shouldSkipField(FieldAttributes f) {
    // Skip if the field is annotated
    if (f.getAnnotation(PII.class) != null || f.getAnnotation(Secret.class) != null) {
      return true;
    }

    String readMethodName = String.format("get%s", StringUtils.capitalize(f.getName()));
    try {
      // Skip if the readMethod is annotated
      Class<?> cls = f.getDeclaringClass();
      Method readMethod = cls.getMethod(readMethodName);
      if (shouldSkipMethod(readMethod)) {
        return true;
      }

      // Skip if the readMethod of any class-implementing interface is annotated
      for (Class<?> ifc : cls.getInterfaces()) {
        readMethod = ifc.getMethod(readMethodName);
        if (shouldSkipMethod(readMethod)) {
          return true;
        }
      }
    } catch (NoSuchMethodException e) {
      // the field does not have a get method
    }

    return false;
  }

  @Override
  public boolean shouldSkipClass(Class<?> clazz) {
    return false;
  }

  boolean shouldSkipMethod(Method method) {
    return (method.isAnnotationPresent(PII.class) || method.isAnnotationPresent(Secret.class));
  }
}
