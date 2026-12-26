package io.github.pertyjons.result.mqtt;

import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * An operation whose winner must perform internal bookkeeping before user continuations run. No
 * monitor is held across completion. This includes external completion and cancellation.
 *
 * @param <T> operation outcome
 */
abstract class TerminalFuture<T> extends CompletableFuture<T> {
  private final AtomicBoolean claimed = new AtomicBoolean();

  /** Create a pending operation. */
  protected TerminalFuture() {}

  /**
   * Check the decision even while the winner is publishing its result.
   *
   * @return whether the terminal transition has begun
   */
  public final boolean decided() {
    return claimed.get();
  }

  /**
   * Perform nonblocking internal bookkeeping.
   *
   * @param value successful completion
   */
  protected abstract void succeeded(T value);

  /**
   * Perform nonblocking internal bookkeeping.
   *
   * @param cause exceptional completion or cancellation
   */
  protected abstract void failed(Throwable cause);

  @Override
  public final boolean complete(T value) {
    if (value == null)
      return completeExceptionally(new NullPointerException("Missing MQTT outcome"));
    if (!claimed.compareAndSet(false, true)) return false;
    try {
      succeeded(value);
    } catch (Throwable error) {
      return super.completeExceptionally(error);
    }
    return super.complete(value);
  }

  /**
   * Claim immediately and deliver on an independent thread so that teardown never waits for user
   * continuations.
   *
   * @param value operation outcome
   */
  public final void completeOffThread(T value) {
    Objects.requireNonNull(value);
    if (!claimed.compareAndSet(false, true)) return;
    Thread.startVirtualThread(
        () -> {
          try {
            succeeded(value);
          } catch (Throwable error) {
            super.completeExceptionally(error);
            return;
          }
          super.complete(value);
        });
  }

  @Override
  public final boolean completeExceptionally(Throwable cause) {
    Objects.requireNonNull(cause);
    if (!claimed.compareAndSet(false, true)) return false;
    try {
      failed(cause);
    } catch (Throwable error) {
      return super.completeExceptionally(error);
    }
    return super.completeExceptionally(cause);
  }

  @Override
  public final boolean cancel(boolean interrupt) {
    return completeExceptionally(new CancellationException()) || isCancelled();
  }

  @Override
  public final CompletableFuture<T> completeAsync(
      Supplier<? extends T> supplier, Executor executor) {
    Objects.requireNonNull(supplier);
    executor.execute(
        () -> {
          if (decided()) return;
          try {
            complete(supplier.get());
          } catch (Throwable error) {
            completeExceptionally(error);
          }
        });
    return this;
  }

  @Override
  public final CompletableFuture<T> completeAsync(Supplier<? extends T> supplier) {
    return completeAsync(supplier, defaultExecutor());
  }

  @Override
  public final void obtrudeValue(T value) {
    throw new UnsupportedOperationException();
  }

  @Override
  public final void obtrudeException(Throwable cause) {
    throw new UnsupportedOperationException();
  }
}
