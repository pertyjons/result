package io.github.pertyjons.result.mqtt.spi;

import io.github.pertyjons.result.mqtt.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Native single-filter operations. */
@FunctionalInterface
public interface Subscriber {
  /**
   * Read optional MQTT 5 properties on a native callback. Discard invalid metadata as a unit so an
   * untrusted reply topic or correlation key cannot be used independently of the other fields.
   *
   * @param snapshot conversion of native properties
   * @return validated properties or empty properties on validation failure
   */
  static PublishProperties incomingProperties(Supplier<PublishProperties> snapshot) {
    try {
      return snapshot.get();
    } catch (IllegalArgumentException invalid) {
      return PublishProperties.EMPTY;
    }
  }

  /** Generation ended before submission. */
  final class Closed extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Signal a generation closed before handoff. */
    public Closed() {}
  }

  /** Native subscription command failed on connection loss. */
  final class ConnectionLost extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Preserve native failure.
     *
     * @param cause native failure
     */
    public ConnectionLost(Throwable cause) {
      super(cause);
    }
  }

  /**
   * Submit a single operation without waiting for the broker.
   *
   * @param filter absolute MQTT filter
   * @param qos requested QoS, or null for unsubscribe
   * @param receive deliver messages, including early messages. Payloads are copied before return
   * @return the single SUBACK or UNSUBACK code (zero for a v3 UNSUBACK)
   */
  CompletionStage<Integer> submit(
      String filter, @Nullable Qos qos, Consumer<MqttMessage<byte[]>> receive);
}
