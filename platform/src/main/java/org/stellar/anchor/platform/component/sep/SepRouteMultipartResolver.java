package org.stellar.anchor.platform.component.sep;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.util.UrlPathHelper;

/**
 * Resolves multipart requests only on the SEP routes that accept a multipart body.
 *
 * <p>Spring's resolver parses every part of any request with a {@code multipart/} Content-Type
 * before the handler is chosen, whatever the route, and lazy resolution does not help because the
 * {@code @RequestParam} resolver reads the parts too. So a client with no token could make the
 * server parse parts on {@code /auth} (HackerOne #4298512). The routes below all sit behind the
 * SEP-10 token filter, which runs before the dispatcher; elsewhere a multipart body is never parsed
 * and the request fails on its Content-Type.
 */
public class SepRouteMultipartResolver extends StandardServletMultipartResolver {
  /** Method and path within the application; {@code {name}} is one non-empty path segment. */
  static final List<String> ROUTES =
      List.of(
          "PUT /sep12/customer",
          "DELETE /sep12/customer/{account}",
          "POST /sep24/transactions/deposit/interactive",
          "POST /sep24/transactions/withdraw/interactive");

  private static final List<Route> MATCHERS = ROUTES.stream().map(Route::parse).toList();

  @Override
  public boolean isMultipart(HttpServletRequest request) {
    if (!super.isMultipart(request)) {
      return false;
    }
    String method = request.getMethod();
    String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    return MATCHERS.stream().anyMatch(route -> route.matches(method, path));
  }

  private record Route(String method, Pattern path) {
    static Route parse(String route) {
      String[] parts = route.split(" ", 2);
      StringBuilder regex = new StringBuilder();
      for (String segment : parts[1].substring(1).split("/")) {
        regex.append('/');
        regex.append(
            segment.startsWith("{") && segment.endsWith("}") ? "[^/]+" : Pattern.quote(segment));
      }
      return new Route(parts[0], Pattern.compile(regex.toString()));
    }

    boolean matches(String method, String path) {
      return this.method.equals(method) && this.path.matcher(path).matches();
    }
  }
}
