package io.github.pertyjons.result.http;

import io.github.pertyjons.result.http.HttpError.*;

final class HttpErrorExample {
  static String describe(HttpError error) {
    // @start region="message"
    String message = switch (error) {
      case Transport(var cause)      -> "network: " + cause.getMessage();
      case Timeout(var cause)        -> "timed out";
      case Interrupted()             -> "interrupted";
      case Status s                  -> "HTTP " + s.code() + ": " + s.body();
      case Decode(var codecError, _) -> "unreadable body: " + codecError.message();
    };
    // @end
    return message;
  }
}
