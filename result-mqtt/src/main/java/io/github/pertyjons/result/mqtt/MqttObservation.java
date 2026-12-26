package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * One send or end-to-end request outcome without topic or payload.
 *
 * @param operation application-supplied metric label
 * @param qos requested QoS
 * @param elapsed total time through completion
 * @param outcome terminal outcome
 */
public record MqttObservation(String operation, Qos qos, Duration elapsed, Outcome outcome) {
  /** Validate the observation. */
  public MqttObservation {
    if (operation.isBlank()) throw new IllegalArgumentException("Blank operation");
    Objects.requireNonNull(qos);
    if (elapsed.isNegative()) throw new IllegalArgumentException("Negative elapsed time");
    Objects.requireNonNull(outcome);
  }

  static final class Pending {
    private final long start = System.nanoTime();
    private final String label;
    private final Qos qos;
    private final Consumer<MqttObservation> observer;

    Pending(String label, Qos qos, Consumer<MqttObservation> observer) {
      this.label = label;
      this.qos = qos;
      this.observer = observer;
    }

    void finish(@Nullable Result<?, ?> value, @Nullable Throwable failure) {
      var outcome =
          failure instanceof CancellationException
              ? Outcome.CANCELLED
              : failure != null
                  ? Outcome.EXCEPTION
                  : Objects.requireNonNull(value).isOk() ? Outcome.OK : Outcome.ERROR;
      var event =
          new MqttObservation(label, qos, Duration.ofNanos(System.nanoTime() - start), outcome);
      CompletableFuture.runAsync(() -> observer.accept(event), Thread::startVirtualThread);
    }

    <T> CompletableFuture<Result<T, MqttError>> reject(MqttError error) {
      Result<T, MqttError> value = Result.error(error);
      finish(value, null);
      return CompletableFuture.completedFuture(value);
    }
  }

  /** Distinguish expected failures from exceptions and cancellation. */
  public enum Outcome {
    /** Successful receipt or matching reply. */
    OK,
    /** Expected error. */
    ERROR,
    /** Cancellation. */
    CANCELLED,
    /** Unexpected failure. */
    EXCEPTION
  }
}
