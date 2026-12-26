package io.github.pertyjons.result.mqtt.paho.v3;

import static org.junit.jupiter.api.Assertions.*;

import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.Qos;
import io.github.pertyjons.result.mqtt.ResultMqttClient;
import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttAsyncClient;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;

class Paho3TransportTest {
  @Test
  void nativeFailureBeforeDisconnectNotification() {
    var cause = new MqttException(MqttException.REASON_CODE_CONNECTION_LOST);
    var error = assertInstanceOf(MqttError.Disconnected.class, Paho3Transport.failure(cause));
    assertSame(cause, error.cause().orElseThrow());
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
                  ((IMqttActionListener) args[3]).onSuccess(token);
                  return token;
                });
    var commands = Paho3Transport.commands(client);
    for (int i = 0; i < 20; i++)
      assertEquals(
          128,
          commands
              .submit("denied/" + i, Qos.AT_LEAST_ONCE, _ -> fail())
              .toCompletableFuture()
              .get(1, TimeUnit.SECONDS));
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
                false);
    try {
      var body = new CompletableFuture<byte[]>();
      var reg =
          ResultMqttClient.create(bridge)
              .subscribe("sensor/+")
              .bytes()
              .listenAsync(event -> body.complete(event.orElseThrow().payload()));
      var msg = new MqttMessage(new byte[] {1});
      assertFalse(Paho3Transport.messageArrived(bridge, "other", msg));
      assertTrue(Paho3Transport.messageArrived(bridge, "sensor/1", msg));
      msg.getPayload()[0] = 2;
      assertFalse(body.isDone());
      ack.complete(0);
      var sub = reg.result().get(2, TimeUnit.SECONDS).orElseThrow();
      assertArrayEquals(new byte[] {1}, body.get(2, TimeUnit.SECONDS));
      sub.unsubscribeAsync().get(2, TimeUnit.SECONDS).orElseThrow();
      assertFalse(Paho3Transport.messageArrived(bridge, "sensor/1", msg));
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
    var options = new org.eclipse.paho.client.mqttv3.MqttConnectOptions();
    options.setMqttVersion(org.eclipse.paho.client.mqttv3.MqttConnectOptions.MQTT_VERSION_3_1);
    assertThrows(
        IllegalArgumentException.class,
        () -> Paho3Transport.bind(new MqttTransport(), client, options, null));
  }

  @Test
  void disconnectedBeforeNativeNotificationTerminatesSubscriptionCommands() {
    var failure = new MqttException(MqttException.REASON_CODE_CLIENT_NOT_CONNECTED);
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
    var commands = Paho3Transport.commands(client);
    for (var qos : new Qos[] {Qos.AT_LEAST_ONCE, null}) {
      var result = commands.submit("topic", qos, _ -> fail()).toCompletableFuture();
      var error = assertThrows(CompletionException.class, result::join);
      assertSame(
          failure, assertInstanceOf(Subscriber.ConnectionLost.class, error.getCause()).getCause());
    }
  }
}
