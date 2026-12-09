package org.stellar.anchor.api.sep;

import lombok.Data;

@Data
public class SepExceptionResponse {
  /**
   * Longest message an error answer carries. Some messages repeat a request value (an id, an
   * account, an asset); a request body can be a megabyte, and a slow reader keeps the request
   * thread blocked until the whole answer is read.
   */
  static final int MAX_ERROR_LENGTH = 1000;

  private static final String ELLIPSIS = "...";

  String error;

  public SepExceptionResponse(String error) {
    this.error =
        error == null || error.length() <= MAX_ERROR_LENGTH
            ? error
            : error.substring(0, MAX_ERROR_LENGTH - ELLIPSIS.length()) + ELLIPSIS;
  }
}
