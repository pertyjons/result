package io.github.pertyjons.result.mqtt;

import java.util.List;
import java.util.Objects;

/**
 * Confirmation up to the broker, never a promise of application processing.
 *
 * @param qos determines the final step (local send, PUBACK or PUBCOMP)
 * @param reasonCodes MQTT 5 codes in packet order, empty when unavailable
 */
public record PublishReceipt(Qos qos, List<Integer> reasonCodes) {
  /** Snapshot the acknowledgement evidence. */
  public PublishReceipt {
    Objects.requireNonNull(qos);
    reasonCodes = List.copyOf(reasonCodes);
  }
}
