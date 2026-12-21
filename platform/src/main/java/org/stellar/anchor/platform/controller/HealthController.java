package org.stellar.anchor.platform.controller;

import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.stellar.anchor.api.exception.BadRequestException;
import org.stellar.anchor.api.platform.HealthCheckResponse;
import org.stellar.anchor.api.platform.HealthCheckStatus;
import org.stellar.anchor.platform.service.HealthCheckService;

public abstract class HealthController {
  /**
   * The longest `checks` value read. The tags are a handful of short words, so a longer value is
   * refused before it is split: Spring would otherwise make one string per comma (HackerOne
   * #4290311).
   */
  static final int MAX_CHECKS_LENGTH = 256;

  final HealthCheckService healthCheckService;

  protected HealthController(HealthCheckService healthCheckService) {
    this.healthCheckService = healthCheckService;
  }

  @RequestMapping(
      method = {RequestMethod.GET},
      produces = {MediaType.APPLICATION_JSON_VALUE})
  public ResponseEntity<HealthCheckResponse> health(
      @RequestParam(name = "checks", required = false) String checks) throws BadRequestException {
    HealthCheckResponse healthCheckResponse = healthCheckService.check(parseChecks(checks));

    boolean unhealthy =
        healthCheckResponse.getChecks().values().stream()
            .anyMatch(result -> result.getStatus() == HealthCheckStatus.RED);
    if (unhealthy) {
      return new ResponseEntity<>(healthCheckResponse, HttpStatus.INTERNAL_SERVER_ERROR);
    } else {
      return ResponseEntity.ok(healthCheckResponse);
    }
  }

  /**
   * Splits `checks` at each comma and trims each tag, as Spring's list binding did, after refusing
   * a value longer than {@link #MAX_CHECKS_LENGTH}. No value means all checks.
   */
  static List<String> parseChecks(String checks) throws BadRequestException {
    if (checks == null) {
      return List.of("all");
    }
    if (checks.length() > MAX_CHECKS_LENGTH) {
      throw new BadRequestException("The \"checks\" parameter is invalid.");
    }
    List<String> tags = new ArrayList<>();
    for (String tag : StringUtils.commaDelimitedListToStringArray(checks)) {
      tags.add(tag.trim());
    }
    return tags;
  }
}
