package io.github.pertyjons.result.mqtt.paho.v3;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.*;
import io.github.pertyjons.result.mqtt.MqttMessage;
import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.eclipse.paho.client.mqttv3.*;

/** Single-generation Paho adapter. Forward connectionLost and detach before graceful shutdown. */
public final class Paho3Transport {
  private Paho3Transport() {}

  /**
   * Supply the options used for connect and its successful token. Leave offline buffering off.
   * Forward incoming messages to {@link #messageArrived}.
   *
   * @param bridge fresh bridge registered before connecting
   * @param client connected client owned by the application
   * @param options unchanged connect options
   * @param connection token from the connect action listener’s onSuccess callback. Paho 1.2.5 can
   *     wake blocking waiters before it assigns the token’s client reference.
   * @return bound bridge
   */
  public static MqttTransport bind(
      MqttTransport bridge,
      IMqttAsyncClient client,
      MqttConnectOptions options,
      IMqttToken connection) {
    if (!client.isConnected()
        || options.getMqttVersion() != MqttConnectOptions.MQTT_VERSION_3_1_1
        || !options.isCleanSession()
        || options.isAutomaticReconnect()
        || !connection.isComplete()
        || connection.getException() != null
        || connection.getClient() != client
        || connection.getSessionPresent()
        || !(connection.getResponse()
            instanceof org.eclipse.paho.client.mqttv3.internal.wire.MqttConnack)) {
      throw new IllegalArgumentException("Expected a pinned clean MQTT 3.1.1 connection");
    }
    return bridge
        .bindCallbacks(
            client,
            Qos.EXACTLY_ONCE,
            true,
            (request, handoff, result) -> {
              if (!request.properties().isEmpty()) {
                result.complete(
                    Result.error(new MqttError.UnsupportedFeature("MQTT 5 properties")));
                return;
              }
              try {
                var payload = request.payload();
                handoff.run();
                client.publish(
                    request.topic(),
                    payload,
                    request.qos().ordinal(),
                    request.retain(),
                    null,
                    new IMqttActionListener() {
                      @Override
                      public void onSuccess(IMqttToken token) {
                        result.complete(Result.ok(new PublishReceipt(request.qos(), List.of())));
                      }

                      @Override
                      public void onFailure(IMqttToken token, Throwable cause) {
                        if (cause instanceof MqttException ex)
                          result.complete(Result.error(failure(ex)));
                        else result.completeExceptionally(cause);
                      }
                    });
              } catch (MqttException ex) {
                MqttError error =
                    switch (ex.getReasonCode()) {
                      case MqttException.REASON_CODE_MAX_INFLIGHT -> new MqttError.Busy();
                      case MqttException.REASON_CODE_CLIENT_NOT_CONNECTED ->
                          new MqttError.NotConnected();
                      default -> failure(ex);
                    };
                result.complete(Result.error(error));
              }
            })
        .subscriptions(commands(client), true, false);
  }

  static MqttError failure(MqttException ex) {
    return switch (ex.getReasonCode()) {
      case MqttException.REASON_CODE_CLIENT_DISCONNECTING,
          MqttException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED,
          MqttException.REASON_CODE_CONNECTION_LOST ->
          new MqttError.Disconnected(Optional.of(ex));
      default -> new MqttError.Transport(ex);
    };
  }

  /**
   * Forward every Paho messageArrived callback here, using the bridge for that connection. Paho
   * 1.2.5 retains per-filter native listeners after a rejected SUBACK.
   *
   * @param bridge generation installed before connect
   * @param topic absolute topic
   * @param msg incoming message
   * @return whether the bridge owns this topic
   */
  public static boolean messageArrived(
      MqttTransport bridge, String topic, org.eclipse.paho.client.mqttv3.MqttMessage msg) {
    return bridge.receive(
        new MqttMessage<>(
            topic,
            msg.getPayload(),
            Qos.values()[msg.getQos()],
            msg.isRetained(),
            PublishProperties.EMPTY));
  }

  private static Throwable translate(Throwable cause) {
    if (cause instanceof MqttException ex
        && (ex.getReasonCode() == MqttException.REASON_CODE_CLIENT_NOT_CONNECTED
            || failure(ex) instanceof MqttError.Disconnected))
      return new Subscriber.ConnectionLost(ex);
    return cause;
  }

  static Subscriber commands(IMqttAsyncClient client) {
    return (filter, qos, receive) -> {
      var result = new CompletableFuture<Integer>();
      var listener =
          new IMqttActionListener() {
            @Override
            public void onSuccess(IMqttToken token) {
              finish(token, null);
            }

            @Override
            public void onFailure(IMqttToken token, Throwable cause) {
              finish(token, cause);
            }

            private void finish(
                IMqttToken token, @org.jspecify.annotations.Nullable Throwable cause) {
              try {
                int[] codes = qos == null ? new int[] {0} : token.getGrantedQos();
                if (codes != null && codes.length == 1 && (cause == null || codes[0] >= 128))
                  result.complete(codes[0]);
                else
                  result.completeExceptionally(
                      cause == null
                          ? new IllegalStateException("Missing subscription acknowledgement")
                          : translate(cause));
              } catch (RuntimeException | Error failure) {
                result.completeExceptionally(failure);
              }
            }
          };
      try {
        if (qos == null) client.unsubscribe(filter, null, listener);
        else client.subscribe(filter, qos.ordinal(), null, listener);
      } catch (MqttException ex) {
        result.completeExceptionally(translate(ex));
      }
      return result;
    };
  }
}
