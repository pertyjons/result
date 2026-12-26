package io.github.pertyjons.result.mqtt.hivemq;

import static org.junit.jupiter.api.Assertions.*;

import com.hivemq.client.mqtt.exceptions.ConnectionClosedException;
import com.hivemq.client.mqtt.exceptions.MqttClientStateException;
import com.hivemq.client.mqtt.mqtt3.Mqtt3Client;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.PublishProperties;
import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.lang.reflect.Proxy;
import java.util.OptionalLong;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

class HiveMqTransportTest {
  @Test
  void nativeFailureBeforeDisconnectNotification() {
    var cause = new ConnectionClosedException("closed");
    var failure =
        HiveMqTransport.failure(new CompletionException(cause)).toOptionalError().orElseThrow();
    assertSame(
        cause, assertInstanceOf(MqttError.Disconnected.class, failure).cause().orElseThrow());
  }

  @Test
  void rejectsDisconnectedClientsBeforeBinding() {
    var bridge = new MqttTransport();
    var v3 = Mqtt3Client.builder().identifier("test3").buildAsync();
    var v5 = Mqtt5Client.builder().identifier("test5").buildAsync();
    assertThrows(
        IllegalArgumentException.class, () -> HiveMqTransport.bind(bridge, v3, null, null));
    assertThrows(
        IllegalArgumentException.class, () -> HiveMqTransport.bind(bridge, v5, null, null));
    assertTrue(bridge.unresolvedFilters().isEmpty());
  }

  @Test
  void subscriptionStateFailureBeforeDisconnectNotification() {
    var cause = new MqttClientStateException("disconnected");
    var error =
        assertThrows(
            Subscriber.ConnectionLost.class,
            () -> HiveMqTransport.negative(new CompletionException(cause)));
    assertSame(cause, error.getCause());
  }

  @Test
  void synchronousSubscriptionStateFailureAlsoSignalsDisconnect() {
    var cause = new MqttClientStateException("disconnected");
    var commands =
        HiveMqTransport.guard(
            (_, _, _) -> {
              throw cause;
            });
    var stage = commands.submit("topic", null, _ -> fail()).toCompletableFuture();
    var error = assertThrows(CompletionException.class, stage::join);
    assertSame(
        cause, assertInstanceOf(Subscriber.ConnectionLost.class, error.getCause()).getCause());
  }

  @Test
  void invalidMetadataCannotEscapeHiveMqCallback() {
    var original = Mqtt5Publish.builder().topic("topic").responseTopic("reply").build();
    var invalid =
        (Mqtt5Publish)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Mqtt5Publish.class},
                (_, method, args) ->
                    method.getName().equals("getMessageExpiryInterval")
                        ? OptionalLong.of(0x100000000L)
                        : method.invoke(original, args));
    assertEquals(PublishProperties.EMPTY, HiveMqTransport.properties(invalid));
    assertEquals("reply", HiveMqTransport.properties(original).responseTopic().orElseThrow());
  }
}
