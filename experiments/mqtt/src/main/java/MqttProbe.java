import static com.hivemq.client.mqtt.datatypes.MqttQos.AT_LEAST_ONCE;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3Client;
import com.hivemq.client.mqtt.mqtt3.message.connect.Mqtt3Connect;
import com.hivemq.client.mqtt.mqtt3.message.subscribe.suback.Mqtt3SubAckReturnCode;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientConfig;
import com.hivemq.client.mqtt.mqtt5.advanced.interceptor.qos2.Mqtt5OutgoingQos2Interceptor;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5PubAckException;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5PubRecException;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult.*;
import com.hivemq.client.mqtt.mqtt5.message.publish.pubcomp.Mqtt5PubComp;
import com.hivemq.client.mqtt.mqtt5.message.publish.pubrec.Mqtt5PubRec;
import com.hivemq.client.mqtt.mqtt5.message.publish.pubrel.Mqtt5PubRel;
import com.hivemq.client.mqtt.mqtt5.message.publish.pubrel.Mqtt5PubRelBuilder;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAckReasonCode;
import com.hivemq.client.mqtt.mqtt5.message.unsubscribe.unsuback.Mqtt5UnsubAckReasonCode;
import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.ResultMqttClient;
import io.github.pertyjons.result.mqtt.hivemq.HiveMqTransport;
import io.github.pertyjons.result.mqtt.paho.v3.Paho3Transport;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

/** Integration experiment only. Use a disposable broker with the supplied ACL. */
public final class MqttProbe {
  private static final String HOST = "127.0.0.1";
  private static final int PORT = 18883;
  private static final byte[] DATA = {0, 1, -1};

  public static void main(String[] args) throws Exception {
    hive5();
    reconnect();
    hive3();
    paho();
    Paho5Probe.run(HOST, PORT);
    PubCompProbe.run();
  }

  private static void check(boolean ok, String detail) {
    if (!ok) throw new AssertionError(detail);
  }

  private static void retained(CompletableFuture<Boolean> delivery) throws Exception {
    check(delivery.get(5, SECONDS), "Expected retained binary payload");
  }

  private static void hive5() throws Exception {
    var bridge = new MqttTransport();
    var closed = new CompletableFuture<Void>();
    // A single outstanding QoS 2 publish lets the probe observe PUBCOMP without ambiguity.
    var complete = new CompletableFuture<Integer>();
    var observer =
        new Mqtt5OutgoingQos2Interceptor() {
          public void onPubRec(
              Mqtt5ClientConfig config,
              Mqtt5Publish msg,
              Mqtt5PubRec rec,
              Mqtt5PubRelBuilder rel) {}

          public void onPubRecError(Mqtt5ClientConfig config, Mqtt5Publish msg, Mqtt5PubRec rec) {}

          public void onPubComp(Mqtt5ClientConfig config, Mqtt5PubRel rel, Mqtt5PubComp comp) {
            complete.complete(comp.getReasonCode().getCode());
          }
        };
    var client =
        Mqtt5Client.builder()
            .identifier("probe-hive5")
            .serverHost(HOST)
            .serverPort(PORT)
            .advancedConfig()
            .interceptors()
            .outgoingQos2Interceptor(observer)
            .applyInterceptors()
            .applyAdvancedConfig()
            .addDisconnectedListener(
                context -> {
                  bridge.disconnected(context.getCause());
                  closed.complete(null);
                })
            .buildAsync();
    try (AutoCloseable _ =
        () -> {
          if (client.getState().isConnected()) client.disconnect().get(5, SECONDS);
          closed.get(5, SECONDS);
        }) {
      var connect = Mqtt5Connect.builder().cleanStart(true).sessionExpiryInterval(0).build();
      var ack = client.connect(connect).get(5, SECONDS);
      AdapterChecks.run(HiveMqTransport.bind(bridge, client, connect, ack), "hive5", true, false);
      var limits = ack.getRestrictions();
      check(!ack.isSessionPresent() && limits.getMaximumPacketSize() == 16384, "CONNACK");
      check(limits.getReceiveMaximum() == 8, "Unexpected Receive Maximum");
      System.out.println("HiveMQ 5 receive maximum " + limits.getReceiveMaximum());
      var topic = "probe/hive5";
      for (var qos : MqttQos.values()) {
        var result =
            client
                .publishWith()
                .topic(topic)
                .payload(DATA)
                .qos(qos)
                .retain(true)
                .send()
                .get(5, SECONDS);
        check(result.getError().isEmpty(), "Unexpected publish error");
        if (result instanceof Mqtt5Qos1Result one) {
          check(
              qos == AT_LEAST_ONCE && one.getPubAck().getReasonCode().getCode() == 0x10,
              "Expected PUBACK with no matching subscribers");
          System.out.println("PUBACK " + one.getPubAck().getReasonCode());
        } else if (result instanceof Mqtt5Qos2Result two) {
          check(
              qos == MqttQos.EXACTLY_ONCE && !two.getPubRec().getReasonCode().isError(),
              "Expected successful PUBREC");
          System.out.println(
              "PUBREC "
                  + two.getPubRec().getReasonCode()
                  + " PUBCOMP exposed "
                  + (two instanceof Mqtt5Qos2CompleteResult));
        } else {
          check(qos == MqttQos.AT_MOST_ONCE, "Missing acknowledgement");
        }
      }
      check(complete.get(5, SECONDS) == 0, "PUBCOMP interceptor");
      denied(client, AT_LEAST_ONCE);
      denied(client, MqttQos.EXACTLY_ONCE);
      var delivery = new CompletableFuture<Boolean>();
      var sub =
          client
              .subscribeWith()
              .topicFilter(topic)
              .qos(AT_LEAST_ONCE)
              .callback(
                  m ->
                      delivery.complete(m.isRetain() && Arrays.equals(DATA, m.getPayloadAsBytes())))
              .send()
              .get(5, SECONDS);
      check(sub.getReasonCodes().equals(List.of(Mqtt5SubAckReasonCode.GRANTED_QOS_1)), "SUBACK");
      retained(delivery);
      var unsub = client.unsubscribeWith().topicFilter(topic).send().get(5, SECONDS);
      check(unsub.getReasonCodes().equals(List.of(Mqtt5UnsubAckReasonCode.SUCCESS)), "UNSUBACK");
      System.out.println(
          "HiveMQ 5 retained " + sub.getReasonCodes() + " " + unsub.getReasonCodes());
    }
  }

  private static void denied(Mqtt5AsyncClient client, MqttQos qos) throws Exception {
    Throwable cause;
    try {
      var result =
          client.publishWith().topic("denied").payload(DATA).qos(qos).send().get(5, SECONDS);
      System.out.print("Result error ");
      cause = result.getError().orElseThrow();
    } catch (ExecutionException ex) {
      System.out.print("Exceptional future ");
      cause = ex.getCause();
    }
    int code =
        switch (cause) {
          case Mqtt5PubAckException ack -> ack.getMqttMessage().getReasonCode().getCode();
          case Mqtt5PubRecException rec -> rec.getMqttMessage().getReasonCode().getCode();
          default -> throw new AssertionError(cause);
        };
    check((qos == AT_LEAST_ONCE) == (cause instanceof Mqtt5PubAckException), "Wrong packet");
    check(code == 0x87, "Expected Not Authorized");
    System.out.println(cause.getClass().getSimpleName() + " " + code);
  }

  private static void hive3() throws Exception {
    var bridge = new MqttTransport();
    var closed = new CompletableFuture<Void>();
    var client =
        Mqtt3Client.builder()
            .identifier("probe-hive3")
            .serverHost(HOST)
            .serverPort(PORT)
            .addDisconnectedListener(
                context -> {
                  bridge.disconnected(context.getCause());
                  closed.complete(null);
                })
            .buildAsync();
    try (AutoCloseable _ =
        () -> {
          if (client.getState().isConnected()) client.disconnect().get(5, SECONDS);
          closed.get(5, SECONDS);
        }) {
      var connect = Mqtt3Connect.builder().cleanSession(true).build();
      var ack = client.connect(connect).get(5, SECONDS);
      AdapterChecks.run(HiveMqTransport.bind(bridge, client, connect, ack), "hive3", false, true);
      check(!ack.isSessionPresent(), "Unexpected session");
      var topic = "probe/hive3";
      for (var qos : MqttQos.values()) {
        client
            .publishWith()
            .topic(topic)
            .payload(DATA)
            .qos(qos)
            .retain(true)
            .send()
            .get(5, SECONDS);
      }
      var delivery = new CompletableFuture<Boolean>();
      var sub =
          client
              .subscribeWith()
              .topicFilter(topic)
              .qos(AT_LEAST_ONCE)
              .callback(
                  m ->
                      delivery.complete(m.isRetain() && Arrays.equals(DATA, m.getPayloadAsBytes())))
              .send()
              .get(5, SECONDS);
      check(
          sub.getReturnCodes().equals(List.of(Mqtt3SubAckReturnCode.SUCCESS_MAXIMUM_QOS_1)),
          "SUBACK");
      retained(delivery);
      client.unsubscribeWith().topicFilter(topic).send().get(5, SECONDS);
      System.out.println("HiveMQ 3.1.1 retained " + sub.getReturnCodes());
    }
  }

  private static void paho() throws Exception {
    var delivery = new CompletableFuture<Boolean>();
    var bridge = new MqttTransport();
    var topic = "probe/paho";
    var client =
        new MqttAsyncClient("tcp://" + HOST + ":" + PORT, "probe-paho", new MemoryPersistence());
    client.setCallback(
        new MqttCallback() {
          public void connectionLost(Throwable error) {
            bridge.disconnected(error);
            delivery.completeExceptionally(error);
          }

          public void deliveryComplete(IMqttDeliveryToken token) {}

          public void messageArrived(String name, MqttMessage m) {
            if (Paho3Transport.messageArrived(bridge, name, m)) return;
            delivery.complete(
                topic.equals(name) && m.isRetained() && Arrays.equals(DATA, m.getPayload()));
          }
        });
    var options = new MqttConnectOptions();
    options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
    options.setCleanSession(true);
    options.setAutomaticReconnect(false);
    try (AutoCloseable _ = () -> client.close(true);
        AutoCloseable _ =
            () -> {
              bridge.detachAsync().join();
              if (client.isConnected()) client.disconnect().waitForCompletion(5000);
            }) {
      var connected = new CompletableFuture<IMqttToken>();
      client.connect(
          options,
          null,
          new IMqttActionListener() {
            public void onSuccess(IMqttToken token) {
              connected.complete(token);
            }

            public void onFailure(IMqttToken token, Throwable ex) {
              connected.completeExceptionally(ex);
            }
          });
      var connection = connected.get(5, SECONDS);
      check(!connection.getSessionPresent(), "Unexpected session");
      AdapterChecks.run(
          Paho3Transport.bind(bridge, client, options, connection), "paho3", false, true);
      for (int qos = 0; qos <= 2; qos++) {
        client.publish(topic, DATA, qos, true).waitForCompletion(5000);
      }
      var registration = new CompletableFuture<IMqttToken>();
      client.subscribe(
          topic,
          1,
          null,
          new IMqttActionListener() {
            public void onSuccess(IMqttToken token) {
              registration.complete(token);
            }

            public void onFailure(IMqttToken token, Throwable ex) {
              registration.completeExceptionally(ex);
            }
          });
      var sub = registration.get(5, SECONDS);
      check(Arrays.equals(sub.getGrantedQos(), new int[] {1}), "Unexpected grant");
      retained(delivery);
      client.unsubscribe(topic).waitForCompletion(5000);
      System.out.println("Paho 3.1.1 retained " + Arrays.toString(sub.getGrantedQos()));
    }
  }

  // Session takeover makes the broker close each generation independently.
  private static void reconnect() throws Exception {
    var connect = Mqtt5Connect.builder().cleanStart(true).sessionExpiryInterval(0).build();
    for (int generation = 0; generation < 2; generation++) {
      var bridge = new MqttTransport();
      var client =
          Mqtt5Client.builder()
              .identifier("probe-reconnect")
              .serverHost(HOST)
              .serverPort(PORT)
              .addDisconnectedListener(event -> bridge.disconnected(event.getCause()))
              .buildAsync();
      var replacement =
          Mqtt5Client.builder()
              .identifier("probe-reconnect")
              .serverHost(HOST)
              .serverPort(PORT)
              .buildAsync();
      try {
        var ack = client.connect(connect).get(5, SECONDS);
        var mqtt = ResultMqttClient.create(HiveMqTransport.bind(bridge, client, connect, ack));
        var sub =
            mqtt.subscribe("probe/reconnect")
                .bytes()
                .listenAsync(_ -> {})
                .result()
                .get(5, SECONDS)
                .orElseThrow();
        replacement.connect(connect).get(5, SECONDS);
        var end = sub.termination().get(5, SECONDS);
        check(
            end.toOptionalError().orElseThrow() instanceof MqttError.Disconnected,
            "Missing disconnect");
      } finally {
        bridge.detachAsync().get(5, SECONDS);
        if (replacement.getState().isConnected()) replacement.disconnect().get(5, SECONDS);
        if (client.getState().isConnected()) client.disconnect().get(5, SECONDS);
      }
    }
    System.out.println("HiveMQ 5 disconnected both generations");
  }
}
