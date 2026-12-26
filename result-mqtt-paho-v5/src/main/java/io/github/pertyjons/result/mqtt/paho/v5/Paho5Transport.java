package io.github.pertyjons.result.mqtt.paho.v5;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.*;
import io.github.pertyjons.result.mqtt.spi.*;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.locks.StampedLock;
import org.eclipse.paho.mqttv5.client.*;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.*;

/** Single-generation Paho 5 adapter. Forward disconnected events to the bridge. */
public final class Paho5Transport {
  private Paho5Transport() {}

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
      MqttConnectionOptions options,
      IMqttToken connection) {
    if (!client.isConnected()
        || !options.isCleanStart()
        || options.isAutomaticReconnect()
        || !connection.isComplete()
        || connection.getException() != null
        || connection.getClient() != client
        || connection.getSessionPresent()
        || !(connection.getResponse() instanceof MqttConnAck)
        || Optional.ofNullable(options.getSessionExpiryInterval()).orElse(0L) != 0) {
      throw new IllegalArgumentException("Expected a clean MQTT 5 connection");
    }
    var limits = connection.getResponseProperties();
    if (Optional.ofNullable(limits.getSessionExpiryInterval()).orElse(0L) != 0) {
      throw new IllegalArgumentException("Unexpected session expiry");
    }
    int max = Optional.ofNullable(limits.getMaximumQoS()).orElse(2);
    var gate = new StampedLock();
    return bridge
        .bindCallbacks(
            client,
            Qos.values()[max],
            limits.isRetainAvailable(),
            (request, handoff, completion) -> publish(client, request, gate, handoff, completion))
        .subscriptions(commands(client), limits.isWildcardSubscriptionsAvailable(), true);
  }

  static void publish(
      IMqttAsyncClient client,
      PublishRequest request,
      StampedLock gate,
      Runnable handoff,
      CompletableFuture<Result<PublishReceipt, MqttError>> result) {
    var msg = new MqttMessage(request.payload());
    msg.setQos(request.qos().ordinal());
    msg.setRetained(request.retain());
    var props = request.properties();
    var wire = new MqttProperties();
    props.expirySeconds().ifPresent(wire::setMessageExpiryInterval);
    props.contentType().ifPresent(wire::setContentType);
    props.correlationData().ifPresent(wire::setCorrelationData);
    props.responseTopic().ifPresent(wire::setResponseTopic);
    wire.setUserProperties(
        props.userProperties().stream().map(p -> new UserProperty(p.key(), p.value())).toList());
    msg.setProperties(wire);

    // PUBREC rejection may close the connection without a packet on the failing token.
    // Keep QoS 2 exclusive until native completion, even if the public deadline elapsed.
    long stamp = request.qos() == Qos.EXACTLY_ONCE ? gate.tryWriteLock() : gate.tryReadLock();
    if (stamp == 0) {
      result.complete(Result.error(new MqttError.Busy()));
      return;
    }
    // A refused handoff belongs to the exchange. No native callback can occur.
    try {
      handoff.run();
    } catch (RuntimeException | Error refusal) {
      gate.unlock(stamp);
      throw refusal;
    }
    var completion = new CompletableFuture<Result<PublishReceipt, MqttError>>();
    completion.whenComplete(
        (value, error) -> {
          gate.unlock(stamp);
          if (error == null) result.complete(value);
          else result.completeExceptionally(error);
        });
    try {
      client.publish(
          request.topic(),
          msg,
          null,
          new MqttActionListener() {
            @Override
            public void onSuccess(IMqttToken token) {
              try {
                completion.complete(receipt(request.qos(), token));
              } catch (RuntimeException | Error failure) {
                completion.completeExceptionally(failure);
              }
            }

            @Override
            public void onFailure(IMqttToken token, Throwable cause) {
              if (cause instanceof MqttException ex)
                completion.complete(Result.error(failure(request.qos(), ex)));
              else completion.completeExceptionally(cause);
            }
          });
    } catch (MqttException ex) {
      MqttError error =
          switch (ex.getReasonCode()) {
            case MqttClientException.REASON_CODE_MAX_INFLIGHT -> new MqttError.Busy();
            case MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED ->
                new MqttError.NotConnected();
            default -> failure(request.qos(), ex);
          };
      completion.complete(Result.error(error));
    } catch (RuntimeException | Error ex) {
      completion.completeExceptionally(ex);
      throw ex;
    }
  }

  static Result<PublishReceipt, MqttError> receipt(Qos qos, IMqttToken token) {
    if (qos == Qos.AT_MOST_ONCE) return Result.ok(new PublishReceipt(qos, List.of()));
    int[] codes = token.getReasonCodes();
    if (codes == null) throw new IllegalStateException("Missing MQTT 5 reason codes");
    if (qos == Qos.EXACTLY_ONCE
        && token.getResponse() instanceof MqttPubRec
        && codes.length == 1
        && codes[0] >= 128) {
      return Result.error(
          new MqttError.Rejected(MqttError.Packet.PUBREC, codes[0], Optional.empty()));
    }
    if (qos == Qos.AT_LEAST_ONCE
        && token.getResponse() instanceof MqttPubAck
        && codes.length == 1) {
      if (codes[0] >= 128)
        return Result.error(
            new MqttError.Rejected(MqttError.Packet.PUBACK, codes[0], Optional.empty()));
    } else if (qos == Qos.EXACTLY_ONCE
        && token.getResponse() instanceof MqttPubComp
        && codes.length == 2) {
      if (codes[0] >= 128)
        return Result.error(
            new MqttError.Rejected(MqttError.Packet.PUBREC, codes[0], Optional.empty()));
      if (codes[1] >= 128) return Result.error(new MqttError.Uncertain(codes[0], codes[1]));
    } else {
      throw new IllegalStateException("Missing MQTT 5 acknowledgement");
    }
    return Result.ok(new PublishReceipt(qos, Arrays.stream(codes).boxed().toList()));
  }

  static MqttError failure(Qos qos, MqttException ex) {
    return switch (ex.getReasonCode()) {
      case MqttClientException.REASON_CODE_CLIENT_DISCONNECTING,
          MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED,
          MqttClientException.REASON_CODE_CONNECTION_LOST,
          MqttClientException.REASON_CODE_SERVER_DISCONNECTED ->
          new MqttError.Disconnected(Optional.of(ex));
      // Paho 1.2.5 aborts the connection on a negative PUBREC and supplies its code
      // on the outstanding token. Only this exclusive QoS 2 publish can own that code.
      case 0x80, 0x83, 0x87, 0x90, 0x91, 0x97, 0x99 ->
          qos == Qos.EXACTLY_ONCE
              ? new MqttError.Rejected(MqttError.Packet.PUBREC, ex.getReasonCode(), Optional.of(ex))
              : new MqttError.Transport(ex);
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
  public static boolean messageArrived(MqttTransport bridge, String topic, MqttMessage msg) {
    return bridge.receive(
        topic,
        () ->
            new io.github.pertyjons.result.mqtt.MqttMessage<>(
                topic,
                msg.getPayload(),
                Qos.values()[msg.getQos()],
                msg.isRetained(),
                Subscriber.incomingProperties(() -> properties(msg))));
  }

  private static PublishProperties properties(MqttMessage msg) {
    var p = Optional.ofNullable(msg.getProperties()).orElseGet(MqttProperties::new);
    return new PublishProperties(
        p.getContentType(),
        p.getResponseTopic(),
        p.getCorrelationData(),
        Optional.ofNullable(p.getMessageExpiryInterval()).orElse(-1L),
        Optional.ofNullable(p.getUserProperties()).orElse(List.of()).stream()
            .map(u -> new PublishProperties.Property(u.getKey(), u.getValue()))
            .toList(),
        p.getPayloadFormat());
  }

  private static Throwable translate(Throwable cause) {
    if (cause instanceof MqttException ex
        && (ex.getReasonCode() == MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED
            || failure(Qos.AT_MOST_ONCE, ex) instanceof MqttError.Disconnected))
      return new Subscriber.ConnectionLost(ex);
    return cause;
  }

  static Subscriber commands(IMqttAsyncClient client) {
    return (filter, qos, receive) -> {
      var result = new CompletableFuture<Integer>();
      var listener =
          new MqttActionListener() {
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
                int[] codes = token.getReasonCodes();
                if (token.getResponse() instanceof MqttSubAck
                    || token.getResponse() instanceof MqttUnsubAck)
                  codes = token.getResponse().getReasonCodes();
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
