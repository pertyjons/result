package io.github.pertyjons.result;

final class FoldExample {
  static int[] lengths() {
    // @start region="fold"
    int success = Result.ok("hello").fold(String::length, e -> -1);             // → 5
    int failure = Result.error("fail", String.class).fold(String::length, e -> -1); // → -1
    // @end
    return new int[] {success, failure};
  }
}
