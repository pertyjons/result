package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.spi.Subscriber;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/** A single filter on one connection. Handlers run serially off the network thread. */
public final class Subscription {
  final TopicFilter filter;
  final Registration registration = new Registration(this);
  private final Subscriptions registry;
  private final Qos requested;
  private final long nanos;
  private final int count;
  private final long bytes;
  private final Executor executor;
  private final Consumer<MqttMessage<byte[]>> handler;
  private final Consumer<Throwable> errors;
  private final Deque<MqttMessage<byte[]>> queue = new ArrayDeque<>();
  private final CompletableFuture<Result<UnsubscribeReceipt, MqttError>> ended =
      new CompletableFuture<>();
  private CompletableFuture<Result<UnsubscribeReceipt, MqttError>> cleanup =
      new CompletableFuture<>();
  private final CompletableFuture<Boolean> grant = new CompletableFuture<>();
  private @Nullable Subscriber sender;
  private @Nullable MqttError overflow;
  private @Nullable MqttError disconnect;
  private final Runnable onRemoval;
  private final java.util.concurrent.atomic.AtomicBoolean released =
      new java.util.concurrent.atomic.AtomicBoolean();
  private final CompletableFuture<Void> timer = new CompletableFuture<>();
  private volatile Qos granted = Qos.AT_MOST_ONCE;
  private boolean stopped, active, running, cleaning, retry, lost;
  private long queued;

  Subscription(
      Subscriptions registry,
      TopicFilter filter,
      Qos qos,
      Duration timeout,
      int count,
      long bytes,
      Executor executor,
      Consumer<MqttMessage<byte[]>> handler,
      Consumer<Throwable> errors,
      Runnable onRemoval) {
    this.onRemoval = onRemoval;
    this.registry = registry;
    this.filter = filter;
    this.requested = qos;
    this.nanos = timeout.toNanos();
    this.count = count;
    this.bytes = bytes;
    this.executor = executor;
    this.handler = handler;
    this.errors = errors;
  }

  /**
   * Read the granted QoS.
   *
   * @return actual broker grant
   */
  public Qos grantedQos() {
    return granted;
  }

  /**
   * Observe the end of local delivery.
   *
   * @return first termination, including overflow or disconnect
   */
  public CompletableFuture<Result<UnsubscribeReceipt, MqttError>> termination() {
    return view(ended);
  }

  // Never run application callbacks on the thread releasing a broker reservation.
  private static <U> CompletableFuture<U> view(CompletableFuture<U> source) {
    return source.handleAsync(
        (value, error) -> {
          if (error != null) throw new CompletionException(unwrap(error));
          return value;
        },
        Thread::startVirtualThread);
  }

  private void remove() {
    if (released.compareAndSet(false, true)) {
      registry.remove(this, onRemoval);
    }
  }

  synchronized void activate() {
    timer.complete(null);
    active = true;
    schedule();
  }

  void reject(MqttError error) {
    synchronized (this) {
      stop();
    }
    remove();
    grant.complete(false);
    cleanup.complete(Result.ok(UnsubscribeReceipt.LOCAL));
    registration.root.complete(Result.error(error));
    ended.complete(Result.error(error));
  }

  void start(Subscriber commands) {
    sender = commands;
    var root = registration.root;
    timer
        .orTimeout(nanos, TimeUnit.NANOSECONDS)
        .whenCompleteAsync(
            (_, failure) -> {
              if (failure != null) root.complete(Result.error(new MqttError.Timeout(true)));
            },
            Thread::startVirtualThread);

    Thread.startVirtualThread(
        () -> {
          if (root.decided()) {
            grant.complete(false);
            remove();
            return;
          }
          try {
            commands
                .submit(filter.value(), requested, this::offer)
                .whenCompleteAsync(
                    (code, failure) -> {
                      if (failure != null) {
                        uncertain(failure);
                        return;
                      }
                      if (code == null || code > 255) {
                        uncertain(new IllegalStateException("Missing or invalid SUBACK"));
                        return;
                      }
                      if (code >= 128) {
                        reject(
                            new MqttError.Rejected(
                                MqttError.Packet.SUBACK, code, Optional.empty()));
                        return;
                      }
                      if (code < 0 || code > requested.ordinal()) {
                        uncertain(new IllegalStateException("Invalid SUBACK " + code));
                        return;
                      }
                      granted = Qos.values()[code];
                      grant.complete(true);
                      synchronized (this) {
                        if (overflow != null || lost) return;
                      }
                      if (!root.complete(Result.ok(this))) {
                        unsubscribeAsync();
                        return;
                      }
                    },
                    Thread::startVirtualThread);
          } catch (RuntimeException | Error ex) {
            uncertain(ex);
          }
        });
  }

  private static Throwable unwrap(Throwable failure) {
    while (failure instanceof CompletionException && failure.getCause() != null)
      failure = failure.getCause();
    return failure;
  }

  private static MqttError error(Throwable cause) {
    if (cause instanceof Subscriber.Closed) return new MqttError.Disconnected(Optional.empty());
    return cause instanceof Subscriber.ConnectionLost lost
        ? new MqttError.Disconnected(Optional.ofNullable(lost.getCause()))
        : new MqttError.Transport(cause);
  }

  private void uncertain(Throwable failure) {
    failure = unwrap(failure);
    if (failure instanceof Subscriber.Closed) {
      reject(new MqttError.Disconnected(Optional.empty()));
      return;
    }
    grant.completeExceptionally(failure);
    if (failure instanceof Error) registration.root.completeExceptionally(failure);
    else registration.root.complete(Result.error(error(failure)));
  }

  synchronized void offer(MqttMessage<byte[]> message) {
    if (stopped || !filter.matches(message.topic())) return;
    int size = message.payload().length;
    if (queue.size() >= count || size > bytes - queued) {
      stop();
      var error = new MqttError.Overflow(filter.value());
      overflow = error;
      Thread.startVirtualThread(() -> fail(error));
      return;
    }
    // Native clients and custom adapters may reuse their buffers as soon as offer returns.
    queue.add(message.decoded(message.payload().clone()));
    queued += size;
    schedule();
  }

  private void schedule() {
    if (!active || running || stopped || queue.isEmpty()) return;
    running = true;
    Thread.startVirtualThread(
        () -> {
          try {
            executor.execute(this::drain);
          } catch (RuntimeException ex) {
            fail(new MqttError.Transport(ex));
          } catch (Error fatal) {
            fatal(fatal);
            throw fatal;
          }
        });
  }

  private void drain() {
    while (true) {
      MqttMessage<byte[]> item;
      synchronized (this) {
        if (stopped || queue.isEmpty()) {
          running = false;
          return;
        }
        item = queue.remove();
        queued -= item.payload().length;
      }
      try {
        handler.accept(item);
      } catch (RuntimeException ex) {
        try {
          errors.accept(ex);
        } catch (RuntimeException hook) {
          fail(new MqttError.Transport(hook));
          return;
        } catch (Error fatal) {
          fatal(fatal);
          throw fatal;
        }
      } catch (Error fatal) {
        fatal(fatal);
        throw fatal;
      }
    }
  }

  private void stop() {
    timer.complete(null);
    stopped = true;
    queue.clear();
    queued = 0;
  }

  private void fail(MqttError error) {
    ended.complete(Result.error(error));
    registration.root.complete(Result.error(error));
    unsubscribeAsync();
  }

  private void fatal(Error failure) {
    ended.completeExceptionally(failure);
    unsubscribeAsync();
  }

  CompletableFuture<Result<UnsubscribeReceipt, MqttError>> detach() {
    var failure = new MqttError.Disconnected(Optional.empty());
    registration.root.completeOffThread(Result.error(failure));
    return unsubscribeAsync();
  }

  void lost(MqttError error) {
    CompletableFuture<Result<UnsubscribeReceipt, MqttError>> pending;
    synchronized (this) {
      lost = true;
      disconnect = error;
      stop();
      pending = cleanup;
    }
    pending.complete(Result.error(error));
    grant.completeExceptionally(new CancellationException());
    ended.complete(Result.error(error));
    registration.root.completeOffThread(Result.error(error));
  }

  /**
   * Stop local delivery immediately. Retry only after explicit rejection.
   *
   * @return cleanup receipt or reconciliation failure
   */
  public synchronized CompletableFuture<Result<UnsubscribeReceipt, MqttError>> unsubscribeAsync() {
    stop();
    if (retry && disconnect != null)
      return CompletableFuture.completedFuture(Result.error(disconnect));
    if (retry && !lost) {
      cleanup = new CompletableFuture<>();
      cleaning = false;
      retry = false;
    }
    if (!cleaning && !cleanup.isDone()) {
      cleaning = true;
      var current = cleanup;
      var commands = Objects.requireNonNull(sender);
      // A late SUBACK still needs compensation after the public cleanup deadline.
      var ack =
          grant.thenComposeAsync(
              ok -> {
                synchronized (this) {
                  if (!ok || lost) return CompletableFuture.completedFuture(0);
                }
                return commands.submit(filter.value(), null, _ -> {});
              },
              Thread::startVirtualThread);
      ack.whenCompleteAsync(
          (code, ex) -> {
            Result<UnsubscribeReceipt, MqttError> outcome;
            synchronized (this) {
              if (lost) return;
            }
            if (ex != null && unwrap(ex) instanceof Error fatal) {
              current.completeExceptionally(fatal);
              ended.completeExceptionally(fatal);
              return;
            }
            if (ex != null) outcome = Result.error(error(unwrap(ex)));
            else if (code == null || code > 255)
              outcome =
                  Result.error(
                      new MqttError.Transport(
                          new IllegalStateException("Missing or invalid UNSUBACK")));
            else if (code >= 128) {
              synchronized (this) {
                retry = true;
              }
              outcome =
                  Result.error(
                      new MqttError.Rejected(MqttError.Packet.UNSUBACK, code, Optional.empty()));
            } else if (code == 0 || code == 17) {
              remove();
              outcome =
                  Result.ok(
                      grant.join()
                          ? new UnsubscribeReceipt(
                              true, registry.mqtt5() ? OptionalInt.of(code) : OptionalInt.empty())
                          : UnsubscribeReceipt.LOCAL);
            } else
              outcome =
                  Result.error(
                      new MqttError.Transport(new IllegalStateException("Invalid UNSUBACK")));
            if (current.complete(outcome)) ended.complete(outcome);
          },
          Thread::startVirtualThread);
      var timer = new CompletableFuture<Void>();
      timer
          .orTimeout(nanos, TimeUnit.NANOSECONDS)
          .whenCompleteAsync(
              (_, failure) -> {
                if (failure != null) {
                  Result<UnsubscribeReceipt, MqttError> timeout =
                      Result.error(new MqttError.Timeout(true));
                  if (current.complete(timeout)) ended.complete(timeout);
                }
              },
              Thread::startVirtualThread);
      current.whenComplete((_, _) -> timer.complete(null));
    }
    return view(cleanup);
  }
}
