package io.github.pertyjons.result.mqtt.spi;

import io.github.pertyjons.result.mqtt.PublishProperties;
import io.github.pertyjons.result.mqtt.Qos;
import java.util.Arrays;
import java.util.Objects;

/**
 * Snapshot for a single call to a transport.
 *
 * @param topic resolved MQTT topic name
 * @param payload binary message
 * @param qos requested quality of service
 * @param retain whether to set RETAIN
 * @param properties optional MQTT 5 properties
 */
public record PublishRequest(
    String topic, byte[] payload, Qos qos, boolean retain, PublishProperties properties) {
  /** Copy mutable input. */
  public PublishRequest {
    Objects.requireNonNull(topic);
    Objects.requireNonNull(qos);
    Objects.requireNonNull(properties);
    payload = payload.clone();
  }

  /**
   * Return a defensive copy.
   *
   * @return message bytes
   */
  @Override
  public byte[] payload() {
    return payload.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PublishRequest that
        && qos == that.qos
        && retain == that.retain
        && topic.equals(that.topic)
        && properties.equals(that.properties)
        && Arrays.equals(payload, that.payload);
  }

  @Override
  public int hashCode() {
    return Objects.hash(topic, Arrays.hashCode(payload), qos, retain, properties);
  }

  @Override
  public String toString() {
    return "PublishRequest[payloadBytes="
        + payload.length
        + ", qos="
        + qos
        + ", retain="
        + retain
        + ", properties="
        + properties
        + "]";
  }
}
