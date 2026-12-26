package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.codec.CodecError;
import java.util.Objects;
import java.util.Optional;

/** Expected MQTT failures. Cancellation remains cancellation of the returned future. */
public sealed interface MqttError {
  /** No active connection when submitting. */
  record NotConnected() implements MqttError {}

  /**
   * Protocol, broker or adapter cannot support this request. Nothing was sent.
   *
   * @param feature unsupported capability
   */
  record UnsupportedFeature(String feature) implements MqttError {
    /** Validate the failure details. */
    public UnsupportedFeature {
      Objects.requireNonNull(feature);
    }
  }

  /** Local capacity exhausted before the publish was accepted. */
  record Busy() implements MqttError {}

  /**
   * Deadline elapsed. Delivery is uncertain once native submission begins.
   *
   * @param submitted whether native handoff had begun
   */
  record Timeout(boolean submitted) implements MqttError {}

  /** The blocking caller was interrupted. Delivery may still occur. */
  record Interrupted() implements MqttError {}

  /**
   * Native transport failure. Preserve its cause and assume delivery is uncertain.
   *
   * @param cause original failure if available
   */
  record Transport(Throwable cause) implements MqttError {
    /** Validate the failure details. */
    public Transport {
      Objects.requireNonNull(cause);
    }
  }

  /**
   * The connection ended with this operation pending.
   *
   * @param cause original failure if available
   */
  record Disconnected(Optional<Throwable> cause) implements MqttError {
    /** Validate the failure details. */
    public Disconnected {
      Objects.requireNonNull(cause);
    }
  }

  /** Acknowledgement that rejected an operation. */
  enum Packet {
    /** QoS 1 publish. */
    PUBACK,
    /** QoS 2 publish. */
    PUBREC,
    /** Subscription. */
    SUBACK,
    /** Unsubscription. */
    UNSUBACK
  }

  /**
   * Negative broker acknowledgement.
   *
   * @param packet negative acknowledgement packet type
   * @param reasonCode raw broker reason code
   * @param cause original failure if available
   */
  record Rejected(Packet packet, int reasonCode, Optional<Throwable> cause) implements MqttError {
    /** Validate the failure details. */
    public Rejected {
      Objects.requireNonNull(packet);
      Objects.requireNonNull(cause);
      if (reasonCode < 128 || reasonCode > 255)
        throw new IllegalArgumentException("Invalid rejection code");
    }
  }

  /**
   * PUBREC accepted the message but PUBCOMP could not confirm the exchange.
   *
   * @param pubRec accepted PUBREC reason code
   * @param pubComp final PUBCOMP reason code
   */
  record Uncertain(int pubRec, int pubComp) implements MqttError {
    /** Validate the failure details. */
    public Uncertain {
      if (pubRec < 0 || pubRec >= 128 || pubComp < 128 || pubComp > 255)
        throw new IllegalArgumentException("Invalid QoS 2 outcome");
    }
  }

  /**
   * A conflicting filter already owns part of this topic space.
   *
   * @param filter existing filter
   */
  record Overlap(String filter) implements MqttError {
    /** Validate the failure details. */
    public Overlap {
      Objects.requireNonNull(filter);
    }
  }

  /**
   * Delivery could not keep up. Messages may have been lost.
   *
   * @param filter overflowing subscription
   */
  record Overflow(String filter) implements MqttError {
    /** Validate the failure details. */
    public Overflow {
      Objects.requireNonNull(filter);
    }
  }

  /**
   * Payload encoding failed before submission.
   *
   * @param topic publish topic
   * @param error codec failure
   */
  record Encode(String topic, CodecError error) implements MqttError {
    /** Validate the failure details. */
    public Encode {
      Objects.requireNonNull(topic);
      Objects.requireNonNull(error);
    }
  }

  /**
   * An incoming payload failed to decode.
   *
   * @param topic incoming topic
   * @param qos delivered quality of service
   * @param retained broker RETAIN flag
   * @param properties incoming metadata including response topic and correlation data
   * @param error codec failure
   */
  record Decode(
      String topic, Qos qos, boolean retained, PublishProperties properties, CodecError error)
      implements MqttError {
    /** Validate the failure details. */
    public Decode {
      Objects.requireNonNull(topic);
      Objects.requireNonNull(qos);
      Objects.requireNonNull(properties);
      Objects.requireNonNull(error);
    }
  }
}
