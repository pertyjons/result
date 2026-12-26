package io.github.pertyjons.result.mqtt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

/** Immutable MQTT 5 properties. Repeated user properties keep their insertion order. */
public final class PublishProperties {
  /**
   * An ordered MQTT 5 user property.
   *
   * @param key user property name
   * @param value user property value
   */
  public record Property(String key, String value) {
    /** Validate MQTT strings. */
    public Property {
      ResultMqttClient.field(key);
      ResultMqttClient.field(value);
    }
  }

  final @Nullable String type;
  final @Nullable String response;
  final byte @Nullable [] correlation;
  final long expiry;
  final List<Property> entries;

  PublishProperties(
      @Nullable String type,
      @Nullable String response,
      byte @Nullable [] correlation,
      long expiry,
      List<Property> entries) {
    this(type, response, correlation, expiry, entries, false);
  }

  private final boolean utf8;

  /**
   * Snapshot incoming native properties.
   *
   * @param type content type
   * @param response reply topic
   * @param correlation binary key
   * @param expiry remaining seconds or -1
   * @param entries ordered user properties
   * @param utf8 payload format flag
   */
  public PublishProperties(
      @Nullable String type,
      @Nullable String response,
      byte @Nullable [] correlation,
      long expiry,
      List<Property> entries,
      boolean utf8) {
    if (type != null) ResultMqttClient.field(type);
    if (response != null) ResultMqttClient.topic(response);
    if (correlation != null && correlation.length > 65535)
      throw new IllegalArgumentException("Correlation data too long");
    if (expiry < -1 || expiry > 0xffffffffL) throw new IllegalArgumentException("Invalid expiry");
    this.utf8 = utf8;
    this.type = type;
    this.response = response;
    this.correlation = correlation == null ? null : correlation.clone();
    this.expiry = expiry;
    this.entries = List.copyOf(entries);
  }

  /** No properties. */
  public static final PublishProperties EMPTY =
      new PublishProperties(null, null, null, -1, List.of());

  PublishProperties add(String key, String value) {
    var copy = new ArrayList<>(entries);
    copy.add(new Property(key, value));
    return new PublishProperties(type, response, correlation, expiry, copy, utf8);
  }

  /**
   * Whether a 3.1.1 client can send the request.
   *
   * @return whether a 3.1.1 client can send the request
   */
  public boolean isEmpty() {
    return type == null
        && response == null
        && correlation == null
        && expiry < 0
        && entries.isEmpty()
        && !utf8;
  }

  /**
   * Application-supplied content type.
   *
   * @return application-supplied content type
   */
  public Optional<String> contentType() {
    return Optional.ofNullable(type);
  }

  /**
   * Validated reply topic.
   *
   * @return validated reply topic
   */
  public Optional<String> responseTopic() {
    return Optional.ofNullable(response);
  }

  /**
   * Copy of the binary correlation value.
   *
   * @return copy of the binary correlation value
   */
  public Optional<byte[]> correlationData() {
    return correlation == null ? Optional.empty() : Optional.of(correlation.clone());
  }

  /**
   * Message lifetime in whole seconds.
   *
   * @return message lifetime in whole seconds
   */
  public OptionalLong expirySeconds() {
    return expiry < 0 ? OptionalLong.empty() : OptionalLong.of(expiry);
  }

  /**
   * Immutable user properties.
   *
   * @return immutable user properties
   */
  public List<Property> userProperties() {
    return entries;
  }

  /**
   * Read the MQTT 5 payload format flag.
   *
   * @return whether the sender indicated a UTF-8 payload
   */
  public boolean utf8Payload() {
    return utf8;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PublishProperties that
        && expiry == that.expiry
        && utf8 == that.utf8
        && Objects.equals(type, that.type)
        && Objects.equals(response, that.response)
        && Arrays.equals(correlation, that.correlation)
        && entries.equals(that.entries);
  }

  @Override
  public int hashCode() {
    return Objects.hash(type, response, Arrays.hashCode(correlation), expiry, entries, utf8);
  }

  @Override
  public String toString() {
    return "PublishProperties[contentTypePresent="
        + (type != null)
        + ", responseTopicPresent="
        + (response != null)
        + ", correlationBytes="
        + (correlation == null ? "absent" : correlation.length)
        + ", expiry="
        + expiry
        + ", userProperties="
        + entries.size()
        + ", utf8="
        + utf8
        + "]";
  }
}
