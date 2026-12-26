import static java.util.concurrent.TimeUnit.SECONDS;

import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.Qos;
import io.github.pertyjons.result.mqtt.ResultMqttClient;
import io.github.pertyjons.result.mqtt.paho.v5.Paho5Transport;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.eclipse.paho.mqttv5.client.*;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.*;

/** Kept separate because Paho 3 and 5 use the same simple class names. */
final class Paho5Probe implements MqttCallback {
  private static final String TOPIC = "probe/paho5";
  private static final byte[] DATA = {0, 1, -1};
  private final MqttTransport bridge = new MqttTransport();
  private final CompletableFuture<Boolean> delivery = new CompletableFuture<>();
  private final CompletableFuture<MqttDisconnectResponse> closed = new CompletableFuture<>();

  // Paho 1.2.5 notifies blocking waiters before assigning the token's client.
  static CompletableFuture<IMqttToken> connect(
      MqttAsyncClient client, MqttConnectionOptions options) throws MqttException {
    var connected = new CompletableFuture<IMqttToken>();
    client.connect(
        options,
        null,
        new MqttActionListener() {
          public void onSuccess(IMqttToken token) {
            connected.complete(token);
          }

          public void onFailure(IMqttToken token, Throwable ex) {
            connected.completeExceptionally(ex);
          }
        });
    return connected;
  }

  static void run(String host, int port) throws Exception {
    var probe = new Paho5Probe();
    var client =
        new MqttAsyncClient("tcp://" + host + ":" + port, "probe-paho5", new MemoryPersistence());
    client.setCallback(probe);
    var options = new MqttConnectionOptions();
    options.setCleanStart(true);
    options.setSessionExpiryInterval(0L);
    options.setAutomaticReconnect(false);
    try (AutoCloseable _ = () -> client.close(true);
        AutoCloseable _ =
            () -> {
              if (client.isConnected()) client.disconnect().waitForCompletion(5000);
            }) {
      var connection = connect(client, options).get(5, SECONDS);
      AdapterChecks.run(
          Paho5Transport.bind(probe.bridge, client, options, connection), "paho5", true, true);
      var limits = connection.getResponseProperties();
      if (connection.getSessionPresent()
          || limits.getReceiveMaximum() != 8
          || limits.getMaximumPacketSize() != 16384L) {
        throw new AssertionError("Unexpected CONNACK");
      }
      for (int qos = 0; qos <= 2; qos++) {
        var message = new MqttMessage(DATA);
        message.setQos(qos);
        message.setRetained(true);
        var properties = new MqttProperties();
        properties.setContentType("application/octet-stream");
        properties.setCorrelationData(DATA);
        properties.setUserProperties(
            List.of(new UserProperty("key", "a"), new UserProperty("key", "b")));
        message.setProperties(properties);
        var token = client.publish(TOPIC, message);
        switch (qos) {
          case 0 -> {
            token.waitForCompletion(5000);
            if (token.getResponse() != null) throw new AssertionError("Unexpected QoS 0 response");
          }
          case 1 -> expect(token, MqttPubAck.class, 0x10);
          case 2 -> expect(token, MqttPubComp.class, 0, 0);
        }
      }
      expect(client.subscribe(TOPIC, 1), MqttSubAck.class, 1);
      if (!probe.delivery.get(5, SECONDS)) throw new AssertionError("Retained data or properties");
      expect(client.unsubscribe(TOPIC), MqttUnsubAck.class, 0);
      expect(client.publish("denied", DATA, 1, false), MqttPubAck.class, 0x87);

      // Run last. A negative PUBREC tears down this Paho connection.
      var denied =
          ResultMqttClient.create(probe.bridge)
              .publish("denied")
              .bytes(DATA)
              .qos(Qos.EXACTLY_ONCE)
              .sendAsync()
              .get(5, SECONDS)
              .toOptionalError()
              .orElseThrow();
      if (!(denied instanceof MqttError.Rejected r
          && r.packet() == MqttError.Packet.PUBREC
          && r.reasonCode() == 0x87)) throw new AssertionError(denied);
      var cause = probe.closed.get(5, SECONDS).getException();
      if (cause == null || cause.getReasonCode() != 0x87) {
        throw new AssertionError("Expected disconnect after PUBREC 0x87", cause);
      }
      System.out.println("Paho 5 denied QoS 2 disconnected with 0x87");
    }
  }

  static void expect(IMqttToken token, Class<? extends MqttWireMessage> packet, int... codes)
      throws MqttException {
    token.waitForCompletion(5000);
    if (!packet.isInstance(token.getResponse()) || !Arrays.equals(codes, token.getReasonCodes())) {
      throw new AssertionError(
          "Unexpected response "
              + token.getResponse()
              + " "
              + Arrays.toString(token.getReasonCodes()));
    }
    System.out.println("Paho 5 " + packet.getSimpleName() + " " + Arrays.toString(codes));
  }

  public void messageArrived(String topic, MqttMessage message) {
    if (Paho5Transport.messageArrived(bridge, topic, message)) return;
    var props = message.getProperties();
    delivery.complete(
        TOPIC.equals(topic)
            && message.isRetained()
            && Arrays.equals(DATA, message.getPayload())
            && "application/octet-stream".equals(props.getContentType())
            && Arrays.equals(DATA, props.getCorrelationData())
            && props.getUserProperties().stream()
                .map(UserProperty::getValue)
                .toList()
                .equals(List.of("a", "b")));
  }

  public void disconnected(MqttDisconnectResponse response) {
    bridge.disconnected(response.getException());
    closed.complete(response);
  }

  public void mqttErrorOccurred(MqttException error) {
    delivery.completeExceptionally(error);
  }

  public void deliveryComplete(IMqttToken token) {}

  public void connectComplete(boolean reconnect, String serverURI) {}

  public void authPacketArrived(int reasonCode, MqttProperties properties) {}
}
