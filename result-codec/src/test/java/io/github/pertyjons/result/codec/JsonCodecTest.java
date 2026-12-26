package io.github.pertyjons.result.codec;

import static io.github.pertyjons.result.assertj.ResultAssert.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.pertyjons.result.Result;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonCodecTest {
  @Test
  void genericDecodeChecksTheRuntimeRawClass() {
    JsonCodec lying =
        new JsonCodec() {
          @Override
          public Result<Object, CodecError> decode(String json, java.lang.reflect.Type type) {
            return Result.ok("not a list");
          }

          @Override
          public Result<String, CodecError> encode(Object value) {
            return Result.ok("");
          }
        };

    assertThat(lying.decode("[]", new TypeRef<List<String>>() {}))
        .hasError(CodecError.of("JSON codec produced java.lang.String, expected java.util.List"));
  }

  @Test
  void attemptDistinguishesMissingCallbackFromThrownExceptions() {
    assertThatThrownBy(() -> JsonCodec.attempt(null)).isInstanceOf(NullPointerException.class);
    var npe = new NullPointerException();
    assertThat(JsonCodec.attempt(() -> { throw npe; })).hasError(CodecError.of(npe));
    var fatal = new AssertionError();
    assertThatThrownBy(() -> JsonCodec.attempt(() -> { throw fatal; })).isSameAs(fatal);
    try {
      var interrupted = new InterruptedException();
      assertThat(JsonCodec.attempt(() -> { throw interrupted; })).hasError(CodecError.of(interrupted));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void attemptCapturesExceptionsNullAndValues() {
    assertThat(JsonCodec.attempt(() -> "x")).hasValue("x");
    assertThat(JsonCodec.attempt(() -> null)).hasError(CodecError.of("JSON codec produced null"));
    var boom = new IllegalStateException("boom");
    var error =
        JsonCodec.attempt(
                () -> {
                  throw boom;
                })
            .toOptionalError()
            .orElseThrow();
    assertThat(error.message()).isEqualTo("boom");
    assertThat(error.cause()).containsSame(boom);
    assertThat(error.toString()).isEqualTo("boom (java.lang.IllegalStateException)");
    assertThat(CodecError.of(new IllegalStateException()).message())
        .isEqualTo("java.lang.IllegalStateException");
  }
}
