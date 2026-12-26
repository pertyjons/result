package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.spi.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.jspecify.annotations.Nullable;

/** One future arbitrates completion. Native work and user continuations stay off the timer. */
final class PublishExchange {
  private static final ScheduledThreadPoolExecutor TIMER =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("mqtt-deadlines").factory());

  static {
    TIMER.setRemoveOnCancelPolicy(true);
  }

  private final PublishRequest request;
  private final long started = System.nanoTime();
  private final long budget;
  private final MqttObservation.@Nullable Pending observation;
  private final java.util.function.BooleanSupplier parent;
  private final CompletableFuture<Void> signalled = new CompletableFuture<>();
  private final TerminalFuture<Result<PublishReceipt, MqttError>> result =
      new TerminalFuture<>() {
        @Override
        protected void succeeded(Result<PublishReceipt, MqttError> value) {
          observe(value, null);
        }

        @Override
        protected void failed(Throwable cause) {
          observe(null, cause);
        }
      };
  private boolean submitted;
  private boolean expired;

  PublishExchange(
      PublishRequest request,
      Duration limit,
      MqttObservation.@Nullable Pending observation,
      java.util.function.BooleanSupplier parent) {
    this.parent = parent;
    this.request = request;
    this.budget = limit.toNanos();
    this.observation = observation;
  }

  CompletableFuture<Result<PublishReceipt, MqttError>> start(MqttTransport transport) {
    var timer =
        TIMER.schedule(
            () -> Thread.startVirtualThread(this::timeout), budget, TimeUnit.NANOSECONDS);
    signalled.whenComplete(
        (value, error) -> {
          timer.cancel(false);
          transport.remove(this);
        });
    Thread.startVirtualThread(() -> submit(transport));
    return result;
  }

  boolean decided() {
    return result.decided();
  }

  CompletableFuture<Void> disconnect(MqttError failure) {
    result.completeOffThread(Result.error(failure));
    return signalled;
  }

  private void timeout() {
    boolean handedOff;
    synchronized (this) {
      expired = true;
      handedOff = submitted;
    }
    result.complete(Result.error(new MqttError.Timeout(handedOff)));
  }

  private static final class Stopped extends CancellationException {
    private static final long serialVersionUID = 1L;
  }

  private synchronized void handoff(MqttTransport transport) {
    if (submitted) throw new IllegalStateException("Duplicate handoff");
    if (expired
        || result.decided()
        || !transport.isOpen()
        || System.nanoTime() - started >= budget
        || !parent.getAsBoolean()) {
      throw new Stopped();
    }
    submitted = true;
  }

  private void submit(MqttTransport transport) {
    try {
      var reservation = transport.begin(request, this);
      if (reservation.isError()) {
        result.complete(Result.error(reservation.toOptionalError().orElseThrow()));
        return;
      }
      try {
        var completion = new CompletableFuture<Result<PublishReceipt, MqttError>>();
        completion.whenComplete(
            (value, error) -> {
              // Claim native completion before the client's following disconnect notification.
              if (transport.remove(this)) {
                Thread.startVirtualThread(() -> finish(value, error));
              }
            });
        MqttTransport.runCallback(
            () -> reservation.orElseThrow().publish(request, () -> handoff(transport), completion));
      } finally {
        transport.endHandoff();
      }
    } catch (Stopped ignored) {
      // If the generation closed, disconnect owns this pending result.
      if (transport.remove(this)) timeout();
    } catch (RuntimeException | Error failure) {
      result.completeExceptionally(failure);
    }
  }

  private void finish(
      @Nullable Result<PublishReceipt, MqttError> value, @Nullable Throwable error) {
    if (error != null) result.completeExceptionally(error);
    else if (value == null)
      result.completeExceptionally(new NullPointerException("Missing result"));
    else result.complete(value);
  }

  private void observe(
      @Nullable Result<PublishReceipt, MqttError> value, @Nullable Throwable error) {
    signalled.complete(null);
    if (observation != null) observation.finish(value, error);
  }
}
