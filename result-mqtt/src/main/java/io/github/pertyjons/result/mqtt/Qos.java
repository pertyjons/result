package io.github.pertyjons.result.mqtt;

/** MQTT quality of service in wire order. */
public enum Qos {
  /** Local send completion. */
  AT_MOST_ONCE,
  /** PUBACK. */
  AT_LEAST_ONCE,
  /** Successful QoS 2 exchange. */
  EXACTLY_ONCE
}
