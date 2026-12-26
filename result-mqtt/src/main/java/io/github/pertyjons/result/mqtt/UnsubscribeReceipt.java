package io.github.pertyjons.result.mqtt;

import java.util.OptionalInt;

/**
 * Evidence that a filter is no longer active.
 *
 * @param acknowledged true when the broker acknowledged UNSUBSCRIBE, false when no grant needed
 *     cleanup
 * @param reasonCode MQTT 5 UNSUBACK reason, empty on MQTT 3.1.1 or local cleanup
 */
public record UnsubscribeReceipt(boolean acknowledged, OptionalInt reasonCode) {
  /** Validate acknowledgement evidence. */
  public UnsubscribeReceipt {
    reasonCode.ifPresent(
        code -> {
          if (!acknowledged || (code != 0 && code != 17))
            throw new IllegalArgumentException("Invalid UNSUBACK receipt");
        });
  }

  static final UnsubscribeReceipt LOCAL = new UnsubscribeReceipt(false, OptionalInt.empty());
}
