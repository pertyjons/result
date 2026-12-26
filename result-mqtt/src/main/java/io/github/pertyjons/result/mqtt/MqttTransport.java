package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.spi.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * One connection generation. Construct before connecting and forward disconnect events to {@link
 * #disconnected}. Bind once after CONNACK. Never reuse a generation after disconnect. All
 * configurations sharing it are detached together.
 */
public final class MqttTransport {
  /** Async sender. Translate expected native errors to Err. Return promptly without blocking. */
  @FunctionalInterface
  public interface Publisher {
    /**
     * Submit once.
     *
     * @param request validated message
     * @param handoff run once after local checks immediately before native submission. Propagate
     *     cancellation from this guard without sending.
     * @return native completion translated to a publish result
     */
    CompletionStage<Result<PublishReceipt, MqttError>> publish(
        PublishRequest request, Runnable handoff);
  }

  /** Callback-based clients may acknowledge before their native method returns. */
  @FunctionalInterface
  public interface CallbackPublisher {
    /**
     * Submit with the completion handler already installed.
     *
     * @param request validated publish
     * @param handoff run immediately before submission
     * @param completion complete once from the native callback
     */
    void publish(
        PublishRequest request,
        Runnable handoff,
        CompletableFuture<Result<PublishReceipt, MqttError>> completion);
  }

  private static final ScopedValue<Boolean> CALLBACK = ScopedValue.newInstance();

  /**
   * Mark a native callback scope so blocking sends fail immediately. Use this around application
   * code invoked directly by the native client. Client-owned threads cannot be detected portably.
   *
   * @param action callback body
   */
  public static void runCallback(Runnable action) {
    ScopedValue.where(CALLBACK, true).run(action);
  }

  static void checkBlockingAllowed() {
    if (CALLBACK.isBound()) throw new IllegalStateException("Use sendAsync in native callbacks");
  }

  private static final Set<Object> ACTIVE = Collections.newSetFromMap(new IdentityHashMap<>());
  private final Set<PublishExchange> pending = new HashSet<>();
  private @Nullable Object identity;
  private @Nullable CallbackPublisher publisher;
  private boolean closed;
  private boolean detaching;
  private final Subscriptions routes = new Subscriptions();

  /**
   * Inspect active filters and unresolved cleanup after detach.
   *
   * @return immutable snapshot of outstanding filters
   */
  public Set<String> unresolvedFilters() {
    return routes.filters();
  }

  /**
   * Adapter entry point for native clients with one shared receiver.
   *
   * @param message snapshot of the incoming message
   * @return whether a filter owns this topic
   */
  public boolean receive(MqttMessage<byte[]> message) {
    return receive(message.topic(), () -> message);
  }

  /**
   * Route a native callback before reading its payload or metadata. The receiver copies the payload
   * before returning.
   *
   * @param topic absolute incoming topic
   * @param snapshot called synchronously only for an owned topic
   * @return whether a filter owns this topic
   */
  public boolean receive(String topic, Supplier<MqttMessage<byte[]>> snapshot) {
    var target = routes.owner(topic);
    if (target == null) return false;
    var message = snapshot.get();
    if (!topic.equals(message.topic())) throw new IllegalArgumentException("Mismatched topic");
    target.offer(message);
    return true;
  }

  /**
   * Share the registry across derived configurations.
   *
   * @return routing table shared by all clients on this generation
   */
  Subscriptions subscriptions() {
    return routes;
  }

  /**
   * Install native subscriptions during adapter binding.
   *
   * @param commands native operations
   * @param wildcards whether the broker permits wildcards
   * @param mqtt5 MQTT 5 request support
   * @return this bridge
   */
  public synchronized MqttTransport subscriptions(
      Subscriber commands, boolean wildcards, boolean mqtt5) {
    if (closed || publisher == null) throw new IllegalStateException("Bind first");
    routes.install(
        (filter, qos, receiver) -> {
          synchronized (this) {
            if (closed || (detaching && qos != null))
              return CompletableFuture.failedFuture(new Subscriber.Closed());
            handoffs++;
          }
          try {
            return commands.submit(filter, qos, receiver);
          } finally {
            endHandoff();
          }
        },
        wildcards,
        mqtt5);
    return this;
  }

  private int handoffs;
  private final CompletableFuture<Void> drained = new CompletableFuture<>();
  private final CompletableFuture<Void> detached = new CompletableFuture<>();
  private Qos maximum = Qos.AT_MOST_ONCE;
  private boolean retention;

  /** Create an unbound lifecycle bridge. */
  public MqttTransport() {}

  /**
   * Reserve this native connection. The owner must forward disconnects or explicitly detach.
   *
   * @param client stable native client identity
   * @param maxQos highest supported publish QoS
   * @param retain whether retained publishes are supported
   * @param sender vendor-specific sender
   * @return this bridge
   */
  public synchronized MqttTransport bind(
      Object client, Qos maxQos, boolean retain, Publisher sender) {
    Objects.requireNonNull(sender);
    return bindCallbacks(
        client,
        maxQos,
        retain,
        (request, handoff, completion) ->
            sender
                .publish(request, handoff)
                .whenComplete(
                    (value, error) -> {
                      if (error != null) completion.completeExceptionally(error);
                      else completion.complete(value);
                    }));
  }

  /**
   * Reserve a connection using a callback-based native client.
   *
   * @param client native client identity
   * @param maxQos highest supported publish QoS
   * @param retain support for retained messages
   * @param sender native callback sender
   * @return this bridge
   */
  public synchronized MqttTransport bindCallbacks(
      Object client, Qos maxQos, boolean retain, CallbackPublisher sender) {
    Objects.requireNonNull(client);
    Objects.requireNonNull(sender);
    Objects.requireNonNull(maxQos);
    if (closed || identity != null) throw new IllegalStateException("Generation already used");
    synchronized (ACTIVE) {
      if (!ACTIVE.add(client)) throw new IllegalStateException("Client already bound");
    }
    identity = client;
    maximum = maxQos;
    retention = retain;
    publisher = sender;
    return this;
  }

  /**
   * Check known outbound limits before reserving a response filter.
   *
   * @param level outbound publish quality of service
   * @return rejection before any I/O, if known
   */
  synchronized Optional<MqttError> checkPublish(Qos level) {
    if (detaching || publisher == null) return Optional.of(new MqttError.NotConnected());
    if (level.compareTo(maximum) > 0)
      return Optional.of(new MqttError.UnsupportedFeature("QoS " + level));
    return Optional.empty();
  }

  synchronized Result<CallbackPublisher, MqttError> begin(
      PublishRequest request, PublishExchange exchange) {
    var sender = publisher;
    var denied = checkPublish(request.qos());
    if (denied.isPresent()) return Result.error(denied.orElseThrow());
    if (request.retain() && !retention) {
      return Result.error(new MqttError.UnsupportedFeature("RETAIN"));
    }
    if (exchange.decided()) return Result.error(new MqttError.NotConnected());
    handoffs++;
    pending.add(exchange);
    return Result.ok(Objects.requireNonNull(sender));
  }

  synchronized boolean isOpen() {
    return !closed;
  }

  synchronized boolean remove(PublishExchange exchange) {
    return pending.remove(exchange);
  }

  void endHandoff() {
    synchronized (this) {
      handoffs--;
      if (!closed || handoffs != 0) return;
    }
    drained.complete(null);
  }

  /**
   * Forward native disconnects here, including disconnects before bind.
   *
   * @param cause disconnect cause if available
   */
  public void disconnected(@Nullable Throwable cause) {
    List<PublishExchange> lost;
    synchronized (this) {
      if (closed) return;
      closed = true;
      publisher = null;
      if (handoffs == 0) drained.complete(null);
      lost = List.copyOf(pending);
      pending.clear();
    }
    // A native submit may still be returning. Keep the identity reserved until then.
    var failure = new MqttError.Disconnected(Optional.ofNullable(cause));
    // Public continuations may themselves await detach. Only wait for internal decisions.
    var signalled =
        CompletableFuture.allOf(
            lost.stream().map(op -> op.disconnect(failure)).toArray(CompletableFuture<?>[]::new));
    CompletableFuture.allOf(drained, signalled, routes.lost(failure))
        .thenRunAsync(
            () -> {
              synchronized (ACTIVE) {
                ACTIVE.remove(identity);
              }
              identity = null;
              detached.complete(null);
            },
            Thread::startVirtualThread);
  }

  /**
   * End this binding without closing the native connection. Await before reconnecting the client.
   *
   * @return completed after native handoffs return and pending operations are signalled
   */
  public CompletableFuture<Void> detachAsync() {
    synchronized (this) {
      if (closed || detaching) return detached.copy();
      detaching = true;
    }
    routes.detach().whenComplete((_, _) -> disconnected(null));
    return detached.copy();
  }
}
