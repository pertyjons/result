import io.github.pertyjons.result.mqtt.MqttError;
import io.github.pertyjons.result.mqtt.MqttTransport;
import io.github.pertyjons.result.mqtt.Qos;
import io.github.pertyjons.result.mqtt.ResultMqttClient;
import java.time.Duration;
import java.util.List;

/** Shared contract executed through all public adapters against both Mosquitto versions. */
final class AdapterChecks {
  static void run(MqttTransport transport, String name, boolean v5, boolean qos2) throws Exception {
    var mqtt = ResultMqttClient.create(transport).timeout(Duration.ofSeconds(5));
    var publish = mqtt.publish("probe/adapter/{name}", name).text("Ö").retain(true);
    for (var level : Qos.values()) {
      var result = publish.qos(level).send();
      if (!qos2 && level == Qos.EXACTLY_ONCE) {
        if (!(result.toOptionalError().orElseThrow() instanceof MqttError.UnsupportedFeature)) {
          throw new AssertionError(result);
        }
      } else {
        var receipt = result.orElseThrow();
        var expected =
            !v5 || level == Qos.AT_MOST_ONCE
                ? List.of()
                : level == Qos.AT_LEAST_ONCE ? List.of(16) : List.of(0, 0);
        if (receipt.qos() != level || !receipt.reasonCodes().equals(expected)) {
          throw new AssertionError(receipt);
        }
      }
    }
    var props =
        publish
            .contentType("text/plain")
            .messageExpiry(Duration.ofSeconds(30))
            .responseTopic("probe/reply")
            .correlationData(new byte[] {1, 0})
            .userProperty("key", "a")
            .userProperty("key", "b")
            .qos(Qos.AT_LEAST_ONCE)
            .send();
    if (v5) {
      props.orElseThrow();
      var rejected =
          mqtt.publish("denied")
              .text("denied")
              .qos(Qos.AT_LEAST_ONCE)
              .send()
              .toOptionalError()
              .orElseThrow();
      if (!(rejected instanceof MqttError.Rejected r && r.reasonCode() == 0x87)) {
        throw new AssertionError(rejected);
      }
    } else if (!(props.toOptionalError().orElseThrow() instanceof MqttError.UnsupportedFeature)) {
      throw new AssertionError(props);
    }
    subscriptions(mqtt, name, v5);
    mqtt.publish("probe/adapter/{name}", name)
        .bytes(new byte[0])
        .retain(true)
        .qos(Qos.AT_LEAST_ONCE)
        .send()
        .orElseThrow();
    System.out.println("Publish adapter passed " + name);
  }

  private static void subscriptions(ResultMqttClient mqtt, String name, boolean v5)
      throws Exception {
    var retained = new java.util.concurrent.CompletableFuture<String>();
    var sub =
        mqtt.qos(Qos.AT_LEAST_ONCE)
            .subscribe("probe/adapter/" + name)
            .text()
            .listenAsync(
                event -> {
                  var msg = event.orElseThrow();
                  if (msg.retained()
                      && (!v5 || msg.properties().contentType().orElseThrow().equals("text/plain")))
                    retained.complete(msg.payload());
                })
            .result()
            .get(6, java.util.concurrent.TimeUnit.SECONDS)
            .orElseThrow();
    if (!retained.get(5, java.util.concurrent.TimeUnit.SECONDS).equals("Ö"))
      throw new AssertionError();
    var cleanup =
        sub.unsubscribeAsync().get(6, java.util.concurrent.TimeUnit.SECONDS).orElseThrow();
    if (!cleanup.acknowledged() || cleanup.reasonCode().isPresent() != v5)
      throw new AssertionError(cleanup);
    var json = new java.util.concurrent.CompletableFuture<List<String>>();
    var responder =
        mqtt.subscribe("probe/service/+")
            .json(new io.github.pertyjons.result.codec.TypeRef<List<String>>() {})
            .listenAsync(
                event -> {
                  var msg = event.orElseThrow();
                  json.complete(msg.payload());
                  var props = msg.properties();
                  if (v5)
                    mqtt.publishLiteral(props.responseTopic().orElseThrow())
                        .text("reply")
                        .correlationData(props.correlationData().orElseThrow())
                        .send()
                        .orElseThrow();
                })
            .result()
            .get(6, java.util.concurrent.TimeUnit.SECONDS)
            .orElseThrow();
    var request = mqtt.publish("probe/service/" + name).json(List.of("å"));
    if (v5) {
      var reply =
          request
              .requestAsync("probe/response")
              .get(6, java.util.concurrent.TimeUnit.SECONDS)
              .orElseThrow();
      if (!new String(reply.payload(), java.nio.charset.StandardCharsets.UTF_8).equals("reply"))
        throw new AssertionError();
    } else request.send().orElseThrow();
    if (!json.get(5, java.util.concurrent.TimeUnit.SECONDS).equals(List.of("å")))
      throw new AssertionError();
    responder.unsubscribeAsync().get(6, java.util.concurrent.TimeUnit.SECONDS).orElseThrow();
    System.out.println("Subscription and JSON passed " + name);
  }
}
