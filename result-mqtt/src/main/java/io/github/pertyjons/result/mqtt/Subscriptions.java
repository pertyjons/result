package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.util.*;
import java.util.concurrent.*;
import org.jspecify.annotations.Nullable;

/** Per-generation routing table used by the transport SPI. */
final class Subscriptions {
  private final Set<Subscription> owners = new HashSet<>();
  private @Nullable Subscriber backend;
  private boolean closed;
  private Set<String> unresolved = Set.of();
  private boolean wildcards;
  private boolean mqtt5;
  private final Semaphore slots = new Semaphore(64);

  /**
   * Install native commands once during bind.
   *
   * @param nativeCommands native operations
   * @param wildcardSupport broker wildcard support
   * @param mqtt5 MQTT 5 request support
   */
  synchronized void install(Subscriber nativeCommands, boolean wildcardSupport, boolean mqtt5) {
    if (closed || backend != null) throw new IllegalStateException("Generation already used");
    backend = nativeCommands;
    wildcards = wildcardSupport;
    this.mqtt5 = mqtt5;
  }

  synchronized boolean mqtt5() {
    return mqtt5;
  }

  synchronized Optional<MqttError> acquire() {
    if (closed) return Optional.of(new MqttError.NotConnected());
    if (!mqtt5) return Optional.of(new MqttError.UnsupportedFeature("MQTT 5 request"));
    return slots.tryAcquire() ? Optional.empty() : Optional.of(new MqttError.Busy());
  }

  void release() {
    slots.release();
  }

  synchronized @Nullable Subscription owner(String topic) {
    if (closed) return null;
    return owners.stream().filter(s -> s.filter.matches(topic)).findFirst().orElse(null);
  }

  synchronized void start(Subscription sub) {
    var sender = backend;
    if (closed || sender == null) {
      sub.reject(new MqttError.NotConnected());
      return;
    }
    if (!wildcards && sub.filter.wildcard()) {
      sub.reject(new MqttError.UnsupportedFeature("Wildcard subscriptions"));
      return;
    }
    for (var owner : owners)
      if (owner.filter.intersects(sub.filter)) {
        sub.reject(new MqttError.Overlap(owner.filter.value()));
        return;
      }
    owners.add(sub);
    sub.start(sender);
  }

  synchronized void remove(Subscription sub, Runnable onRemoval) {
    owners.remove(sub);
    onRemoval.run();
  }

  /**
   * Inspect outstanding subscriptions, including unresolved cleanup after detach.
   *
   * @return filters with outstanding broker state
   */
  synchronized Set<String> filters() {
    var result = new HashSet<>(unresolved);
    owners.forEach(s -> result.add(s.filter.value()));
    return Set.copyOf(result);
  }

  /**
   * Stop new registrations and attempt bounded cleanup.
   *
   * @return completion of cleanup attempts
   */
  CompletableFuture<Void> detach() {
    List<Subscription> copy;
    synchronized (this) {
      closed = true;
      copy = List.copyOf(owners);
    }
    return CompletableFuture.allOf(
        copy.stream().map(Subscription::detach).toArray(CompletableFuture<?>[]::new));
  }

  /**
   * Stop all delivery when the connection is lost.
   *
   * @param error termination cause
   * @return completion of disconnect notifications
   */
  CompletableFuture<Void> lost(MqttError error) {
    List<Subscription> copy;
    synchronized (this) {
      closed = true;
      unresolved = filters();
      copy = List.copyOf(owners);
      owners.clear();
      backend = null;
    }
    return CompletableFuture.allOf(
        copy.stream()
            .map(s -> CompletableFuture.runAsync(() -> s.lost(error), Thread::startVirtualThread))
            .toArray(CompletableFuture<?>[]::new));
  }
}
