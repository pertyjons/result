package io.github.pertyjons.result.mqtt;

import java.util.Objects;

/**
 * An incoming message with its absolute topic and a payload owned by the recipient.
 *
 * @param <T> decoded type
 * @param topic full topic
 * @param payload message body
 * @param qos received quality of service
 * @param retained broker RETAIN flag
 * @param properties MQTT 5 metadata or empty properties on 3.1.1
 */
public record MqttMessage<T>(
    String topic, T payload, Qos qos, boolean retained, PublishProperties properties) {
  /** Validate the message components. */
  public MqttMessage {
    Objects.requireNonNull(topic);
    Objects.requireNonNull(payload);
    Objects.requireNonNull(qos);
    Objects.requireNonNull(properties);
  }

  <U> MqttMessage<U> decoded(U value) {
    return new MqttMessage<>(topic, value, qos, retained, properties);
  }
}
