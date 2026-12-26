package io.github.pertyjons.result.mqtt.paho.v5;

import static org.junit.jupiter.api.Assertions.*;

import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.PublishProperties;
import io.github.pertyjons.result.mqtt.Qos;
import io.github.pertyjons.result.mqtt.ResultMqttClient;
import io.github.pertyjons.result.mqtt.spi.PublishRequest;
import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import org.eclipse.paho.mqttv5.client.IMqttAsyncClient;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttActionListener;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.junit.jupiter.api.Test;

class Paho5TransportTest {
  @Test
  void nativeFailureBeforeDisconnectNotification() {
    var cause = new MqttException(MqttClientException.REASON_CODE_SERVER_DISCONNECTED);
    var error =
        assertInstanceOf(
            MqttError.Disconnected.class, Paho5Transport.failure(Qos.EXACTLY_ONCE, cause));
    assertSame(cause, error.cause().orElseThrow());
  }

  @Test
  void onlyAttributeNegativePubRecToExclusiveQos2() {
    var denied = new MqttException(0x87);
    var error =
        assertInstanceOf(
            MqttError.Rejected.class, Paho5Transport.failure(Qos.EXACTLY_ONCE, denied));
    assertEquals(MqttError.Packet.PUBREC, error.packet());
    assertEquals(0x87, error.reasonCode());
    assertSame(denied, error.cause().orElseThrow());
    assertInstanceOf(MqttError.Transport.class, Paho5Transport.failure(Qos.AT_LEAST_ONCE, denied));
  }

  @Test
  void rejectedSubscriptionsNeverInstallPerFilterCallbacks() throws Exception {
    var loader = getClass().getClassLoader();
    var token =
        (IMqttToken)
            Proxy.newProxyInstance(
                loader,
                new Class<?>[] {IMqttToken.class},
                (_, method, _) ->
                    switch (method.getName()) {
                      case "getGrantedQos", "getReasonCodes" -> new int[] {128};
                      case "getResponse" -> null;
                      default -> throw new AssertionError(method);
                    });
    var client =
        (IMqttAsyncClient)
            Proxy.newProxyInstance(
                loader,
                new Class<?>[] {IMqttAsyncClient.class},
                (_, method, args) -> {
                  assertEquals("subscribe", method.getName());
                  assertEquals(
                      4, args.length, "Paho retains any per-filter callback on a denied SUBACK");
                  assertInstanceOf(String.class, args[0]);
                  ((MqttActionListener) args[3]).onSuccess(token);
                  return token;
                });
    var commands = Paho5Transport.commands(client);
    for (int i = 0; i < 20; i++)
      assertEquals(
          128,
          commands
              .submit("denied/" + i, Qos.AT_LEAST_ONCE, _ -> fail())
              .toCompletableFuture()
              .get(1, TimeUnit.SECONDS));
  }

  @Test
  void refusedHandoffReleasesQos2() throws Exception {
    var gate = new StampedLock();
    var client =
        (IMqttAsyncClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {IMqttAsyncClient.class},
                (_, method, _) -> {
                  throw new AssertionError(method);
                });
    var message =
        new PublishRequest("probe", new byte[0], Qos.EXACTLY_ONCE, false, PublishProperties.EMPTY);
    assertThrows(
        java.util.concurrent.CancellationException.class,
        () ->
            Paho5Transport.publish(
                client,
                message,
                gate,
                () -> {
                  throw new java.util.concurrent.CancellationException();
                },
                new CompletableFuture<>()));
    assertFalse(gate.isWriteLocked());
  }

  @Test
  void forwardsEarlyMessagesAndSnapshotsNativePayloads() throws Exception {
    var ack = new CompletableFuture<Integer>();
    var bridge =
        new MqttTransport()
            .bind(
                new Object(),
                Qos.EXACTLY_ONCE,
                true,
                (_, _) -> {
                  throw new AssertionError();
                })
            .subscriptions(
                (_, qos, _) -> qos == null ? CompletableFuture.completedFuture(0) : ack,
                true,
                true);
    try {
      var body = new CompletableFuture<byte[]>();
      var reg =
          ResultMqttClient.create(bridge)
              .subscribe("sensor/+")
              .bytes()
              .listenAsync(event -> body.complete(event.orElseThrow().payload()));
      var msg = new MqttMessage(new byte[] {1});
      assertFalse(Paho5Transport.messageArrived(bridge, "other", msg));
      assertTrue(Paho5Transport.messageArrived(bridge, "sensor/1", msg));
      msg.getPayload()[0] = 2;
      assertFalse(body.isDone());
      ack.complete(0);
      var sub = reg.result().get(2, TimeUnit.SECONDS).orElseThrow();
      assertArrayEquals(new byte[] {1}, body.get(2, TimeUnit.SECONDS));
      sub.unsubscribeAsync().get(2, TimeUnit.SECONDS).orElseThrow();
      assertFalse(Paho5Transport.messageArrived(bridge, "sensor/1", msg));
    } finally {
      bridge.disconnected(null);
      bridge.detachAsync().get(2, TimeUnit.SECONDS);
    }
  }

  @Test
  void rejectsUnsupportedConnectionOptionsBeforeBinding() {
    var client =
        (IMqttAsyncClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {IMqttAsyncClient.class},
                (_, method, _) -> {
                  assertEquals("isConnected", method.getName());
                  return true;
                });
    var options = new org.eclipse.paho.mqttv5.client.MqttConnectionOptions();
    options.setAutomaticReconnect(true);
    assertThrows(
        IllegalArgumentException.class,
        () -> Paho5Transport.bind(new MqttTransport(), client, options, null));
  }

  @Test
  void mapsMaxInflightToBusyAndReleasesGate() {
    var client =
        (IMqttAsyncClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {IMqttAsyncClient.class},
                (_, method, _) -> {
                  assertEquals("publish", method.getName());
                  throw new MqttException(MqttClientException.REASON_CODE_MAX_INFLIGHT);
                });
    var gate = new StampedLock();
    var bridge =
        new MqttTransport()
            .bindCallbacks(
                client,
                Qos.EXACTLY_ONCE,
                true,
                (req, handoff, completion) ->
                    Paho5Transport.publish(client, req, gate, handoff, completion));
    try {
      var result =
          ResultMqttClient.create(bridge)
              .timeout(Duration.ofSeconds(2))
              .publish("topic")
              .text("body")
              .qos(Qos.EXACTLY_ONCE)
              .send();
      assertInstanceOf(MqttError.Busy.class, result.toOptionalError().orElseThrow());
      assertFalse(gate.isWriteLocked());
    } finally {
      bridge.detachAsync().join();
    }
  }

  @Test
  void interpretsPubAckCodesEvenOnNativeSuccess() throws Exception {
    for (int code : new int[] {16, 135}) {
      var packet =
          new org.eclipse.paho.mqttv5.common.packet.MqttPubAck(code, 1, new MqttProperties());
      var token =
          (IMqttToken)
              Proxy.newProxyInstance(
                  getClass().getClassLoader(),
                  new Class<?>[] {IMqttToken.class},
                  (_, method, _) ->
                      switch (method.getName()) {
                        case "getReasonCodes" -> new int[] {code};
                        case "getResponse" -> packet;
                        default -> throw new AssertionError(method);
                      });
      var result = Paho5Transport.receipt(Qos.AT_LEAST_ONCE, token);
      if (code == 16) assertEquals(java.util.List.of(code), result.orElseThrow().reasonCodes());
      else
        assertEquals(
            new MqttError.Rejected(MqttError.Packet.PUBACK, code, java.util.Optional.empty()),
            result.toOptionalError().orElseThrow());
    }
  }

  @Test
  void disconnectedBeforeNativeNotificationTerminatesSubscriptionCommands() {
    var failure = new MqttException(MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED);
    var client =
        (IMqttAsyncClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {IMqttAsyncClient.class},
                (_, method, _) -> {
                  assertTrue(
                      method.getName().equals("subscribe")
                          || method.getName().equals("unsubscribe"));
                  throw failure;
                });
    var commands = Paho5Transport.commands(client);
    for (var qos : new Qos[] {Qos.AT_LEAST_ONCE, null}) {
      var result = commands.submit("topic", qos, _ -> fail()).toCompletableFuture();
      var error = assertThrows(CompletionException.class, result::join);
      assertSame(
          failure, assertInstanceOf(Subscriber.ConnectionLost.class, error.getCause()).getCause());
    }
  }

  @Test
  void ignoresUnownedMetadataAndSanitizesInvalidOwnedMetadata() throws Exception {
    var bridge =
        new MqttTransport()
            .bind(new Object(), Qos.EXACTLY_ONCE, true, (_, _) -> fail())
            .subscriptions((_, _, _) -> CompletableFuture.completedFuture(0), true, true);
    try {
      var events = new LinkedBlockingQueue<io.github.pertyjons.result.mqtt.MqttMessage<byte[]>>();
      ResultMqttClient.create(bridge)
          .subscribe("sensor/+")
          .bytes()
          .listenAsync(e -> events.add(e.orElseThrow()))
          .result()
          .get(2, TimeUnit.SECONDS)
          .orElseThrow();
      var reads = new AtomicInteger();
      var props =
          new MqttProperties() {
            @Override
            public String getResponseTopic() {
              reads.incrementAndGet();
              return "invalid/+";
            }
          };
      props.setCorrelationData(new byte[] {2});
      var msg = new MqttMessage(new byte[] {1});
      msg.setProperties(props);
      assertFalse(Paho5Transport.messageArrived(bridge, "unowned", msg));
      assertEquals(0, reads.get());
      assertTrue(Paho5Transport.messageArrived(bridge, "sensor/1", msg));
      var message = events.poll(2, TimeUnit.SECONDS);
      assertNotNull(message);
      assertArrayEquals(new byte[] {1}, message.payload());
      assertEquals(PublishProperties.EMPTY, message.properties());
      assertEquals(1, reads.get());
      var valid = new MqttProperties();
      valid.setResponseTopic("reply");
      msg.setProperties(valid);
      assertTrue(Paho5Transport.messageArrived(bridge, "sensor/1", msg));
      assertEquals(
          "reply", events.poll(2, TimeUnit.SECONDS).properties().responseTopic().orElseThrow());
    } finally {
      bridge.detachAsync().get(2, TimeUnit.SECONDS);
    }
  }
}
