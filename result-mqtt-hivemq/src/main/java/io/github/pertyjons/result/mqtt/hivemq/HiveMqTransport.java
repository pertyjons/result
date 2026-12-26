package io.github.pertyjons.result.mqtt.hivemq;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.exceptions.ConnectionClosedException;
import com.hivemq.client.mqtt.exceptions.MqttClientStateException;
import com.hivemq.client.mqtt.exceptions.MqttSessionExpiredException;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import com.hivemq.client.mqtt.mqtt3.message.connect.Mqtt3Connect;
import com.hivemq.client.mqtt.mqtt3.message.connect.connack.Mqtt3ConnAck;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperties;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5DisconnectException;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5PubAckException;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAck;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.*;
import io.github.pertyjons.result.mqtt.spi.*;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;

/**
 * Attach once after a successful clean connect. Pass the original CONNECT and CONNACK. Register a
 * disconnected listener on the builder forwarding to MqttTransport.disconnected.
 */
public final class HiveMqTransport {
  private HiveMqTransport() {}

  /**
   * Bind a clean MQTT 3.1.1 connection.
   *
   * @param bridge fresh bridge registered before connecting
   * @param client connected client owned by the application
   * @param connect CONNECT used for this connection
   * @param ack successful CONNACK for this connection
   * @return bound bridge
   */
  public static MqttTransport bind(
      MqttTransport bridge, Mqtt3AsyncClient client, Mqtt3Connect connect, Mqtt3ConnAck ack) {
    if (!client.getState().isConnected()
        || ack.getReturnCode().isError()
        || !connect.isCleanSession()
        || ack.isSessionPresent()
        || client.getConfig().getAutomaticReconnect().isPresent()) {
      throw new IllegalArgumentException("Expected a clean connected MQTT 3.1.1 client");
    }
    return bridge
        .bind(
            client,
            Qos.EXACTLY_ONCE,
            true,
            (request, handoff) -> {
              if (!request.properties().isEmpty()) {
                return CompletableFuture.completedFuture(
                    Result.error(new MqttError.UnsupportedFeature("MQTT 5 properties")));
              }
              var message =
                  client
                      .publishWith()
                      .topic(request.topic())
                      .payload(request.payload())
                      .qos(MqttQos.values()[request.qos().ordinal()])
                      .retain(request.retain());
              handoff.run();
              return message
                  .send()
                  .handle(
                      (_, error) ->
                          error == null
                              ? Result.ok(new PublishReceipt(request.qos(), List.of()))
                              : failure(error));
            })
        .subscriptions(
            guard(
                (filter, qos, receive) -> {
                  if (qos == null)
                    return client
                        .unsubscribeWith()
                        .topicFilter(filter)
                        .send()
                        .handle((_, error) -> error == null ? 0 : negative(error));
                  return client
                      .subscribeWith()
                      .topicFilter(filter)
                      .qos(MqttQos.values()[qos.ordinal()])
                      .callback(
                          m ->
                              receive.accept(
                                  new MqttMessage<>(
                                      m.getTopic().toString(),
                                      m.getPayloadAsBytes(),
                                      Qos.values()[m.getQos().getCode()],
                                      m.isRetain(),
                                      PublishProperties.EMPTY)))
                      .send()
                      .handle(
                          (response, error) ->
                              error == null
                                  ? response.getReturnCodes().getFirst().getCode()
                                  : negative(error));
                }),
            true,
            false);
  }

  /**
   * Bind MQTT 5. QoS 2 is disabled until PUBCOMP can be reliably correlated.
   *
   * @param bridge fresh bridge registered before connecting
   * @param client connected client owned by the application
   * @param connect CONNECT used for this connection
   * @param ack successful CONNACK for this connection
   * @return bound bridge
   */
  public static MqttTransport bind(
      MqttTransport bridge, Mqtt5AsyncClient client, Mqtt5Connect connect, Mqtt5ConnAck ack) {
    if (!client.getState().isConnected()
        || !connect.isCleanStart()
        || ack.isSessionPresent()
        || connect.getSessionExpiryInterval() != 0
        || ack.getSessionExpiryInterval().orElse(0) != 0
        || client.getConfig().getAutomaticReconnect().isPresent()
        || ack.getReasonCode().isError()) {
      throw new IllegalArgumentException("Expected a clean connected MQTT 5 client");
    }
    var limits = ack.getRestrictions();
    var max = limits.getMaximumQos().getCode() == 0 ? Qos.AT_MOST_ONCE : Qos.AT_LEAST_ONCE;
    return bridge
        .bind(
            client,
            max,
            limits.isRetainAvailable(),
            (request, handoff) -> publish(client, request, handoff))
        .subscriptions(
            guard(
                (filter, qos, receive) -> {
                  if (qos == null)
                    return client
                        .unsubscribeWith()
                        .topicFilter(filter)
                        .send()
                        .handle(
                            (response, error) ->
                                error == null
                                    ? response.getReasonCodes().getFirst().getCode()
                                    : negative(error));
                  return client
                      .subscribeWith()
                      .topicFilter(filter)
                      .qos(MqttQos.values()[qos.ordinal()])
                      .callback(
                          m -> {
                            var props = properties(m);
                            receive.accept(
                                new MqttMessage<>(
                                    m.getTopic().toString(),
                                    m.getPayloadAsBytes(),
                                    Qos.values()[m.getQos().getCode()],
                                    m.isRetain(),
                                    props));
                          })
                      .send()
                      .handle(
                          (response, error) ->
                              error == null
                                  ? response.getReasonCodes().getFirst().getCode()
                                  : negative(error));
                }),
            limits.isWildcardSubscriptionAvailable(),
            true);
  }

  // A client can reject a command before returning its completion stage.
  static Subscriber guard(Subscriber commands) {
    return (filter, qos, receive) -> {
      try {
        return commands.submit(filter, qos, receive);
      } catch (MqttClientStateException failure) {
        return CompletableFuture.failedFuture(new Subscriber.ConnectionLost(failure));
      }
    };
  }

  static PublishProperties properties(Mqtt5Publish m) {
    return Subscriber.incomingProperties(() -> readProperties(m));
  }

  private static PublishProperties readProperties(Mqtt5Publish m) {
    return new PublishProperties(
        m.getContentType().map(Object::toString).orElse(null),
        m.getResponseTopic().map(Object::toString).orElse(null),
        m.getCorrelationData()
            .map(
                buffer -> {
                  byte[] copy = new byte[buffer.remaining()];
                  buffer.duplicate().get(copy);
                  return copy;
                })
            .orElse(null),
        m.getMessageExpiryInterval().orElse(-1),
        m.getUserProperties().asList().stream()
            .map(
                u ->
                    new PublishProperties.Property(u.getName().toString(), u.getValue().toString()))
            .toList(),
        m.getPayloadFormatIndicator().map(i -> i.getCode() == 1).orElse(false));
  }

  static int negative(Throwable error) {
    if (error instanceof CompletionException wrapped && wrapped.getCause() != null)
      return negative(wrapped.getCause());
    if (error instanceof com.hivemq.client.mqtt.mqtt3.exceptions.Mqtt3SubAckException e)
      return e.getMqttMessage().getReturnCodes().getFirst().getCode();
    if (error instanceof com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5SubAckException e)
      return e.getMqttMessage().getReasonCodes().getFirst().getCode();
    if (error instanceof com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5UnsubAckException e)
      return e.getMqttMessage().getReasonCodes().getFirst().getCode();
    if (error instanceof Error fatal) throw fatal;
    if (error instanceof MqttClientStateException
        || error instanceof ConnectionClosedException
        || error instanceof MqttSessionExpiredException
        || error instanceof Mqtt5DisconnectException) throw new Subscriber.ConnectionLost(error);
    throw new CompletionException(error);
  }

  private static CompletionStage<Result<PublishReceipt, MqttError>> publish(
      Mqtt5AsyncClient client, PublishRequest request, Runnable handoff) {
    var msg =
        client
            .publishWith()
            .topic(request.topic())
            .payload(request.payload())
            .qos(MqttQos.values()[request.qos().ordinal()])
            .retain(request.retain());
    var props = request.properties();
    props.expirySeconds().ifPresent(msg::messageExpiryInterval);
    props.contentType().ifPresent(msg::contentType);
    props.correlationData().ifPresent(msg::correlationData);
    props.responseTopic().ifPresent(msg::responseTopic);
    var users = Mqtt5UserProperties.builder();
    props.userProperties().forEach(p -> users.add(p.key(), p.value()));
    msg.userProperties(users.build());
    handoff.run();
    return msg.send()
        .handle(
            (response, error) -> {
              if (error != null) return failure(error);
              if (response.getError().isPresent())
                return failure(response.getError().orElseThrow());
              if (response instanceof Mqtt5PublishResult.Mqtt5Qos1Result one) {
                int code = one.getPubAck().getReasonCode().getCode();
                if (code >= 128)
                  return Result.error(
                      new MqttError.Rejected(MqttError.Packet.PUBACK, code, Optional.empty()));
                return Result.ok(new PublishReceipt(request.qos(), List.of(code)));
              }
              if (request.qos() != Qos.AT_MOST_ONCE)
                throw new IllegalStateException("Missing PUBACK");
              return Result.ok(new PublishReceipt(request.qos(), List.of()));
            });
  }

  static Result<PublishReceipt, MqttError> failure(Throwable error) {
    if (error instanceof CompletionException && error.getCause() != null)
      return failure(error.getCause());
    if (error instanceof Error fatal) throw fatal;
    if (error instanceof CancellationException cancelled) throw cancelled;
    if (error instanceof Mqtt5PubAckException ack) {
      return Result.error(
          new MqttError.Rejected(
              MqttError.Packet.PUBACK,
              ack.getMqttMessage().getReasonCode().getCode(),
              Optional.of(ack)));
    }
    if (error instanceof ConnectionClosedException
        || error instanceof MqttSessionExpiredException
        || error instanceof Mqtt5DisconnectException)
      return Result.error(new MqttError.Disconnected(Optional.of(error)));
    if (error instanceof MqttClientStateException)
      return Result.error(new MqttError.NotConnected());
    return Result.error(new MqttError.Transport(error));
  }
}
