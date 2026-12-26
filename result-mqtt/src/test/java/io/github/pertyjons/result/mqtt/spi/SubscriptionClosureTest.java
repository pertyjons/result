package io.github.pertyjons.result.mqtt.spi;

import static org.junit.jupiter.api.Assertions.*;

import io.github.pertyjons.result.mqtt.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.*;

@Timeout(5)
class SubscriptionClosureTest {
  private final MqttTransport bridge =
      new MqttTransport()
          .bind(
              new Object(),
              Qos.EXACTLY_ONCE,
              true,
              (_, _) -> {
                throw new AssertionError();
              });

  @AfterEach
  void close() {
    bridge.disconnected(null);
    bridge.detachAsync().join();
  }

  @Test
  void rejectedBeforeNativeHandoffLeavesNoPendingFilter() {
    bridge.subscriptions(
        (_, _, _) -> CompletableFuture.failedFuture(new Subscriber.Closed()), true, true);
    var registration =
        ResultMqttClient.create(bridge).subscribe("topic").text().listenAsync(_ -> fail());
    assertInstanceOf(
        MqttError.Disconnected.class, registration.result().join().toOptionalError().orElseThrow());
    assertFalse(registration.unsubscribeAsync().join().orElseThrow().acknowledged());
    assertTrue(bridge.unresolvedFilters().isEmpty());
  }

  @Test
  void unsubscribeDuringClosureReportsConnectionLoss() {
    bridge.subscriptions(
        (_, qos, _) ->
            qos == null
                ? CompletableFuture.failedFuture(new Subscriber.Closed())
                : CompletableFuture.completedFuture(0),
        true,
        true);
    var sub =
        ResultMqttClient.create(bridge)
            .subscribe("topic")
            .text()
            .listenAsync(_ -> fail())
            .result()
            .join()
            .orElseThrow();
    assertInstanceOf(
        MqttError.Disconnected.class,
        sub.unsubscribeAsync().join().toOptionalError().orElseThrow());
    assertInstanceOf(
        MqttError.Disconnected.class, sub.termination().join().toOptionalError().orElseThrow());
  }
}
