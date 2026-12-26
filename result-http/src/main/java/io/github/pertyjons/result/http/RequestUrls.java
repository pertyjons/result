package io.github.pertyjons.result.http;

import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;

/** Resolves expanded templates without resolving DNS names or exposing input in diagnostics. */
record RequestUrls(Optional<URI> base, boolean allowCrossOrigin) {
  private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

  RequestUrls withBase(String url) {
    URI uri = parse(url);
    if (uri.getRawQuery() != null) {
      throw new IllegalArgumentException("baseUrl must not contain a query");
    }
    if (uri.getRawFragment() != null) {
      throw new IllegalArgumentException("baseUrl must not contain a fragment");
    }
    URI normalized = url.endsWith("/") ? URI.create(url.substring(0, url.length() - 1)) : uri;
    return new RequestUrls(Optional.of(normalized), allowCrossOrigin);
  }

  String resolve(String path) {
    if (SCHEME.matcher(path).find()) {
      URI target = parse(path);
      if (!allowCrossOrigin && base.isPresent() && !sameOrigin(base.get(), target)) {
        throw new IllegalArgumentException("Cross-origin request requires allowCrossOrigin()");
      }
      return path;
    }
    URI root = base.orElseThrow(
        () -> new IllegalArgumentException("path is relative and no baseUrl is configured"));
    // Append rather than URI.resolve so //host stays in the path and the base path survives.
    String joined = path.isEmpty() ? root.toString()
        : root + "/" + (path.startsWith("/") ? path.substring(1) : path);
    parse(joined);
    return joined;
  }

  private static URI parse(String url) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException _) {
      // Both the JDK exception and its cause include the raw URL.
      throw new IllegalArgumentException("Malformed HTTP URL");
    }
    if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
      throw new IllegalArgumentException(
          "Expected an absolute HTTP(S) URL. Prefix relative paths containing ':' with '/'");
    }
    if (uri.getHost() == null || uri.getRawAuthority().endsWith(":")
        || uri.getPort() == 0 || uri.getPort() > 65535) {
      throw new IllegalArgumentException("Expected an absolute HTTP(S) URL with a valid host and port");
    }
    return uri;
  }

  private static boolean sameOrigin(URI base, URI target) {
    return base.getScheme().equalsIgnoreCase(target.getScheme())
        && base.getHost().equalsIgnoreCase(target.getHost())
        && effectivePort(base) == effectivePort(target);
  }

  private static int effectivePort(URI uri) {
    if (uri.getPort() != -1) {
      return uri.getPort();
    }
    return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
  }
}
