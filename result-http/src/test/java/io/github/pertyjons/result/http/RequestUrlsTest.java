package io.github.pertyjons.result.http;

import static io.github.pertyjons.result.assertj.ResultAssert.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RequestUrlsTest {
  private final ResultHttpClient api = ResultHttpClient.DEFAULT.baseUrl("https://example.com/v1");

  @ParameterizedTest
  @CsvSource({
      "https://example.com/v1, HTTPS://EXAMPLE.COM:443/direct",
      "http://example.com:80/v1, http://example.com/direct",
      "https://[2001:DB8::1], https://[2001:db8::1]:443/direct",
      "https://example.com:8443, https://user@example.com:8443/direct?x=y#z"
  })
  void absoluteSameOriginReplacesBasePath(String base, String target) {
    assertThat(api.baseUrl(base).get(target).toHttpRequest().uri().toString()).isEqualTo(target);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://example.com.evil.test", "https://example.com.",
      "https://example.com:8443", "http://example.com:443", "https://example.com@evil.test"})
  void everyEntryPointEnforcesOriginBeforeSending(String url) {
    assertThatThrownBy(() -> api.get(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.head(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.delete(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.post(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.put(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.patch(url)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.method("OPTIONS", url)).isInstanceOf(IllegalArgumentException.class);
    assertThat(api.allowCrossOrigin().get(url).toHttpRequest().uri().toString()).isEqualTo(url);
  }

  @Test
  void explainsHowToDisambiguateAColonInTheFirstSegment() {
    assertThatThrownBy(() -> api.get("users:batch?secret"))
        .hasMessageContaining("Prefix relative paths").hasMessageNotContaining("secret");
    assertThat(api.get("/users:batch").toHttpRequest().uri().getPath()).isEqualTo("/v1/users:batch");
  }

  @Test
  void comparesExpandedHostAndKeepsNetworkPathsRelative() {
    assertThatThrownBy(() -> api.get("https://{host}/", "other.test"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> api.baseUrl("https://[::1]").get("https://[0:0:0:0:0:0:0:1]"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(api.get("//other.test/path").toHttpRequest().uri().toString())
        .isEqualTo("https://example.com/v1//other.test/path");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ftp://example.com", "https:host/x", "https:/host/x", "https:///path",
      "http://host:/", "https://host:0", "http://host:65536", "https://host/p\nfoo",
      "https://host/p\rfoo", "https://secret@other.test/%zz?token=secret"})
  void invalidUrlsAreRejectedEvenWithOptInOrNoBase(String url) {
    assertThatThrownBy(() -> api.baseUrl(url)).isInstanceOf(IllegalArgumentException.class)
        .hasNoCause().hasMessageNotContaining("secret");
    for (var client : List.of(api, api.allowCrossOrigin(), ResultHttpClient.DEFAULT)) {
      assertThatThrownBy(() -> client.get(url)).isInstanceOf(IllegalArgumentException.class)
          .hasNoCause().hasMessageNotContaining("secret");
    }
  }

  @Test
  void validationErrorsOmitSensitiveInput() {
    String url = "https://secret@other.test/path?token=secret";
    assertThatThrownBy(() -> api.header("Authorization", "secret").get(url))
        .hasNoCause().hasMessageNotContainingAny("secret", "other.test", "token");
    assertThatThrownBy(() -> api.baseUrl(url)).hasNoCause().hasMessageNotContaining("secret");
    assertThatThrownBy(() -> api.get("/bad path?secret")).hasNoCause().hasMessageNotContaining("secret");
    assertThatThrownBy(() -> api.get("/{id}?secret")).hasNoCause().hasMessageNotContaining("secret");
  }

  @Test
  void optInSurvivesAllConfigurationCopiesAndPreservesHeaders() throws Exception {
    try (var first = new TestServer(); var second = new TestServer()) {
      var events = new AtomicInteger();
      var calls = new AtomicInteger();
      var header = new AtomicReference<String>();
      second.on("/target", exchange -> {
        calls.incrementAndGet();
        header.set(exchange.getRequestHeaders().getFirst("Authorization"));
        TestServer.respond(exchange, 200, "");
      });
      var original = api.baseUrl(first.url()).observe(_ -> events.incrementAndGet());
      String target = second.url() + "/target";
      var derived = original.allowCrossOrigin().allowCrossOrigin().baseUrl(first.url())
          .client(api.client()).timeout(Duration.ofSeconds(5)).deadline(Duration.ofSeconds(10))
          .successWhen(code -> code == 200).codec(new FakeCodec()).maxErrorBodyBytes(10)
          .header("Authorization", "synthetic").withoutHeader("Other")
          .observe(_ -> events.incrementAndGet());
      assertThatThrownBy(() -> original.get(target)).isInstanceOf(IllegalArgumentException.class);
      assertThat(events.get()).isZero();
      assertThat(calls.get()).isZero();
      assertThat(derived.get(target).send()).isOk();
      assertThat(calls.get()).isOne();
      assertThat(events.get()).isOne();
      assertThat(header.get()).isEqualTo("synthetic");
    }
  }
}
