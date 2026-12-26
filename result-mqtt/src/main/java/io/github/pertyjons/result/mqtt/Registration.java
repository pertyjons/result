package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import java.util.concurrent.CompletableFuture;

/** Pending subscription. Cancel the root future to stop registration. */
public final class Registration {
  private final Subscription owner;
  final TerminalFuture<Result<Subscription, MqttError>> root =
      new TerminalFuture<>() {
        @Override
        protected void succeeded(Result<Subscription, MqttError> value) {
          if (value.toOptional().orElse(null) == owner) owner.activate();
          else owner.unsubscribeAsync();
        }

        @Override
        protected void failed(Throwable cause) {
          owner.unsubscribeAsync();
        }
      };

  Registration(Subscription owner) {
    this.owner = owner;
  }

  /**
   * Access the pending operation.
   *
   * @return cancellable root registration outcome
   */
  public CompletableFuture<Result<Subscription, MqttError>> result() {
    return root;
  }

  /**
   * Cancel pending registration.
   *
   * @return true if cancellation won before registration completed
   */
  public boolean cancel() {
    return root.cancel(false);
  }

  /**
   * Stop delivery and reconcile a late grant. Retry after a negative UNSUBACK.
   *
   * @return cleanup receipt or reconciliation failure
   */
  public CompletableFuture<Result<UnsubscribeReceipt, MqttError>> unsubscribeAsync() {
    cancel();
    return owner.unsubscribeAsync();
  }
}
