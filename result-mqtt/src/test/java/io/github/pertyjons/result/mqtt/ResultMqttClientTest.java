package io.github.pertyjons.result.mqtt;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.mqtt.spi.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;

@Timeout(10)
class ResultMqttClientTest {
  private final MqttTransport bridge = new MqttTransport();
  private final ResultMqttClient client = ResultMqttClient.create(bridge);
  private final CompletableFuture<PublishRequest> sent = new CompletableFuture<>();
  private final CompletableFuture<Result<PublishReceipt, MqttError>> reply =
      new CompletableFuture<>();
  private final Object identity = new Object();
  private final Result<PublishReceipt, MqttError> success =
      Result.ok(new PublishReceipt(Qos.AT_MOST_ONCE, List.of()));

  private void bind() {
    bridge.bind(
        identity,
        Qos.EXACTLY_ONCE,
        true,
        (request, handoff) -> {
          handoff.run();
          sent.complete(request);
          return reply;
        });
  }

  @AfterEach
  void close() {
    bridge.detachAsync().join();
  }

  @Test
  void snapshotsAndInheritsWithoutMutatingDefaults() throws Exception {
    bind();
    byte[] data = {7};
    var request =
        client
            .baseTopic("/a")
            .qos(Qos.AT_LEAST_ONCE)
            .publish("{device}//b", "$unit")
            .bytes(data)
            .retain(true)
            .correlationData(data)
            .responseTopic("reply")
            .messageExpiry(Duration.ofSeconds(1))
            .userProperty("key", "a")
            .userProperty("key", "b");
    data[0] = 9;
    assertFalse(sent.isDone());
    var result = request.sendAsync();
    var message = sent.get(3, SECONDS);
    assertEquals("/a/$unit//b", message.topic());
    assertEquals(Qos.AT_LEAST_ONCE, message.qos());
    assertTrue(message.retain());
    message.payload()[0] = 0;
    assertEquals(7, message.payload()[0]);
    assertEquals(7, message.properties().correlationData().orElseThrow()[0]);
    assertEquals("b", message.properties().userProperties().get(1).value());
    assertEquals(1, message.properties().expirySeconds().orElseThrow());
    reply.complete(Result.ok(new PublishReceipt(message.qos(), List.of(16))));
    assertEquals(List.of(16), result.get().orElseThrow().reasonCodes());
  }

  @Test
  void validatesBeforeSending() {
    for (String invalid : List.of("", "x+", "x/#", "\0", "\ud800", "å".repeat(32768))) {
      assertThrows(IllegalArgumentException.class, () -> client.publish(invalid));
    }
    for (String invalid : List.of("", "a/b", "#", "+")) {
      assertThrows(IllegalArgumentException.class, () -> client.publish("a/{x}", invalid));
    }
    var payload = client.publish("a".repeat(65535));
    assertThrows(IllegalArgumentException.class, () -> payload.text("\udc00"));
    assertThrows(IllegalArgumentException.class, () -> payload.text("").responseTopic("a/+"));
    assertThrows(
        IllegalArgumentException.class, () -> payload.text("").correlationData(new byte[65536]));
    assertThrows(
        IllegalArgumentException.class, () -> payload.text("").messageExpiry(Duration.ofMillis(1)));
    assertThrows(IllegalArgumentException.class, () -> client.timeout(Duration.ZERO));
  }

  @Test
  void rejectsUnsupportedOptionsWithoutHandoff() {
    bridge.bind(identity, Qos.AT_MOST_ONCE, false, (_, _) -> fail());
    var msg = client.publish("a").text("");
    assertInstanceOf(
        MqttError.UnsupportedFeature.class,
        msg.retain(true).send().toOptionalError().orElseThrow());
    assertInstanceOf(
        MqttError.UnsupportedFeature.class,
        msg.qos(Qos.AT_LEAST_ONCE).send().toOptionalError().orElseThrow());
  }

  @Test
  void controlsOneConnectionGeneration() throws Exception {
    var msg = client.publish("a").text("");
    assertEquals(Result.error(new MqttError.NotConnected()), msg.send());
    bind();
    var replacement = new MqttTransport();
    assertThrows(
        IllegalStateException.class,
        () ->
            replacement.bind(
                identity,
                Qos.AT_MOST_ONCE,
                true,
                (_, handoff) -> {
                  handoff.run();
                  return reply;
                }));
    var result = msg.sendAsync();
    sent.get(3, SECONDS);
    var cause = new IllegalStateException();
    bridge.disconnected(cause);
    bridge.detachAsync().join();
    assertInstanceOf(MqttError.Disconnected.class, result.get().toOptionalError().orElseThrow());
    assertThrows(IllegalStateException.class, this::bind);
    replacement.bind(
        identity,
        Qos.AT_MOST_ONCE,
        true,
        (_, handoff) -> {
          handoff.run();
          return reply;
        });
    bridge.disconnected(null);
    reply.complete(success);
    try {
      assertEquals(success, ResultMqttClient.create(replacement).publish("x").text("").send());
      assertTrue(result.get().isError());
    } finally {
      replacement.detachAsync();
    }
  }

  @Test
  void cancellationDoesNotRecallThePublishOrDoubleObserve() throws Exception {
    bind();
    var observations = new LinkedBlockingQueue<MqttObservation>();
    var operation =
        client.observe(observations::add).publish("private/topic").text("secret").sendAsync();
    sent.get(3, SECONDS);
    assertTrue(operation.cancel(false));
    reply.complete(success);
    var event = observations.take();
    assertEquals("publish", event.operation());
    assertEquals(MqttObservation.Outcome.CANCELLED, event.outcome());
    assertFalse(reply.isCancelled());
    assertTrue(observations.isEmpty());
  }

  @Test
  void deadlineBeforeHandoff() {
    bridge.bind(
        identity,
        Qos.AT_MOST_ONCE,
        true,
        (_, handoff) -> {
          handoff.run();
          return fail();
        });
    var result = client.timeout(Duration.ofNanos(1)).publish("x").text("").send();
    assertEquals(Result.error(new MqttError.Timeout(false)), result);
  }

  @Test
  void deadlineAfterHandoff() throws Exception {
    bind();
    var operation = client.publish("x").text("").timeout(Duration.ofSeconds(1)).sendAsync();
    sent.get(3, SECONDS);
    assertEquals(Result.error(new MqttError.Timeout(true)), operation.get(3, SECONDS));
    reply.complete(success);
    assertTrue(operation.join().isError());
  }

  @Test
  void interruptionPreservesFlag() throws Exception {
    bind();
    var interrupted = new AtomicBoolean();
    var outcome = new AtomicReference<Result<PublishReceipt, MqttError>>();
    var worker =
        Thread.startVirtualThread(
            () -> {
              outcome.set(client.publish("a").text("").send());
              interrupted.set(Thread.currentThread().isInterrupted());
            });
    sent.get(3, SECONDS);
    worker.interrupt();
    worker.join();
    assertTrue(interrupted.get());
    assertEquals(Result.error(new MqttError.Interrupted()), outcome.get());
  }

  @Test
  void exceptionalTransportAndObserver() {
    var bug = new AssertionError();
    bridge.bind(
        identity,
        Qos.AT_MOST_ONCE,
        true,
        (_, _) -> {
          throw bug;
        });
    var operation =
        client
            .observe(
                _ -> {
                  throw new RuntimeException();
                })
            .publish("a")
            .text("")
            .sendAsync();
    assertSame(bug, assertThrows(CompletionException.class, operation::join).getCause());
  }

  @Test
  void detachReservesIdentityUntilNativeSubmissionReturns() throws Exception {
    var release = new CountDownLatch(1);
    bridge.bind(
        identity,
        Qos.AT_MOST_ONCE,
        true,
        (request, handoff) -> {
          handoff.run();
          sent.complete(request);
          try {
            if (!release.await(5, SECONDS)) throw new AssertionError("Missing release");
          } catch (InterruptedException error) {
            throw new AssertionError(error);
          }
          return reply;
        });
    var operation = client.publish("status").text("old").sendAsync();
    sent.get(3, SECONDS);
    var detached = bridge.detachAsync();
    var replacement = new MqttTransport();
    try {
      assertTrue(operation.get(3, SECONDS).isError());
      assertFalse(detached.isDone());
      assertThrows(
          IllegalStateException.class,
          () ->
              replacement.bind(
                  identity,
                  Qos.EXACTLY_ONCE,
                  true,
                  (_, handoff) -> {
                    handoff.run();
                    return reply;
                  }));
    } finally {
      release.countDown();
    }
    detached.get(3, SECONDS);
    replacement.bind(
        identity,
        Qos.EXACTLY_ONCE,
        true,
        (_, handoff) -> {
          handoff.run();
          return reply;
        });
    replacement.detachAsync().join();
  }

  @Test
  void disconnectDoesNotRunObserversOnTheNativeThread() throws Exception {
    bind();
    var thread = new CompletableFuture<Thread>();
    var operation =
        client
            .observe(_ -> thread.complete(Thread.currentThread()))
            .publish("a")
            .text("")
            .sendAsync();
    sent.get(3, SECONDS);
    // Keep the simulated native thread separate from the application waiting on get().
    // A waiting thread may help CompletableFuture run its dependents.
    var nativeThread = Thread.ofPlatform().start(() -> bridge.disconnected(null));
    nativeThread.join();
    assertTrue(operation.get(3, SECONDS).isError());
    assertNotSame(nativeThread, thread.get(3, SECONDS));
  }

  @Test
  void deadlineDuringPreflightPreventsNativeSend() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    bridge.bind(
        identity,
        Qos.AT_MOST_ONCE,
        true,
        (request, handoff) -> {
          entered.countDown();
          try {
            if (!release.await(5, SECONDS)) throw new AssertionError("Missing release");
          } catch (InterruptedException ex) {
            throw new AssertionError(ex);
          }
          handoff.run();
          sent.complete(request);
          return reply;
        });
    var operation = client.timeout(Duration.ofSeconds(1)).publish("x").text("").sendAsync();
    try {
      assertTrue(entered.await(3, SECONDS));
      assertEquals(Result.error(new MqttError.Timeout(false)), operation.get(3, SECONDS));
    } finally {
      release.countDown();
    }
    bridge.detachAsync().get(3, SECONDS);
    assertFalse(sent.isDone());
  }

  @Test
  void interruptedBeforeSendDoesNotSubmit() {
    bind();
    Thread.currentThread().interrupt();
    try {
      var value = client.publish("x").text("").send();
      assertTrue(Thread.currentThread().isInterrupted());
      assertEquals(Result.error(new MqttError.Interrupted()), value);
    } finally {
      Thread.interrupted();
    }
    assertFalse(sent.isDone());
  }

  @Test
  void fatalBlockingPublishPropagates() {
    var fatal = new AssertionError();
    bridge.bind(
        identity,
        Qos.EXACTLY_ONCE,
        true,
        (_, _) -> {
          throw fatal;
        });
    assertSame(
        fatal, assertThrows(AssertionError.class, () -> client.publish("x").text("").send()));
  }

  @Test
  void observationDoesNotWaitForUserContinuations() throws Exception {
    bind();
    var observed = new CompletableFuture<MqttObservation>();
    var op = client.observe(observed::complete).publish("x").text("").sendAsync();
    var wait = op.thenApply(_ -> observed.join());
    sent.get();
    reply.complete(success);
    assertEquals(MqttObservation.Outcome.OK, wait.get(2, SECONDS).outcome());
  }

  @Test
  void nativeCompletionBeforeReturnWinsOverDisconnect() throws Exception {
    bridge.bindCallbacks(
        identity,
        Qos.EXACTLY_ONCE,
        true,
        (_, handoff, result) -> {
          handoff.run();
          result.complete(success);
          bridge.disconnected(null);
        });
    assertEquals(success, client.publish("x").text("").send());
  }

  @Test
  void cancelledRequestCannotHandoffEvenAfterSubAck() throws Exception {
    var entered = new CompletableFuture<Boolean>();
    var resume = new CompletableFuture<Boolean>();
    var finished = new CompletableFuture<Boolean>();
    bridge
        .bind(
            identity,
            Qos.EXACTLY_ONCE,
            true,
            (req, handoff) -> {
              entered.complete(true);
              resume.join();
              try {
                handoff.run();
                sent.complete(req);
                return reply;
              } finally {
                finished.complete(true);
              }
            })
        .subscriptions((_, _, _) -> CompletableFuture.completedFuture(0), true, true);
    var outcome = client.publish("x").text("").requestAsync("reply");
    entered.get();
    outcome.cancel(false);
    resume.complete(true);
    finished.get();
    assertFalse(sent.isDone());
  }

  @Test
  void publishCallbackCanAwaitDetachDuringDisconnect() throws Exception {
    bind();
    var op = client.publish("test").text("").sendAsync();
    sent.get(2, SECONDS);
    bridge.disconnected(null);
    CompletableFuture.runAsync(
            () -> op.thenRun(() -> bridge.detachAsync().join()).join(), Thread::startVirtualThread)
        .get(2, SECONDS);
    assertInstanceOf(MqttError.Disconnected.class, op.join().toOptionalError().orElseThrow());
  }

  @Test
  void requestMayAwaitDetachWhilePublishAcknowledgementIsOutstanding() throws Exception {
    bind();
    bridge.subscriptions((_, _, _) -> CompletableFuture.completedFuture(0), true, true);
    var request = client.publish("test").text("").requestAsync("reply");
    sent.get(2, SECONDS);
    assertFalse(reply.isDone());
    var detached = request.thenRun(() -> bridge.detachAsync().join());
    bridge.disconnected(null);
    detached.get(2, SECONDS);
    assertInstanceOf(MqttError.Disconnected.class, request.get().toOptionalError().orElseThrow());
  }

  @Test
  void literalBracesAndAbsoluteTopicsPreserveConfiguration() throws Exception {
    bind();
    var scoped = client.baseTopic("devices").qos(Qos.AT_LEAST_ONCE);
    assertThrows(IllegalArgumentException.class, () -> scoped.publish("{id}/status"));
    var pending = scoped.withoutBaseTopic().publishLiteral("{id}/status").text("ok").sendAsync();
    assertEquals("{id}/status", sent.get().topic());
    assertEquals(Qos.AT_LEAST_ONCE, sent.get().qos());
    reply.complete(Result.ok(new PublishReceipt(Qos.AT_LEAST_ONCE, List.of())));
    pending.get().orElseThrow();
  }

  @Test
  void blockingGuardAppliesOnlyInsideCallbackScope() {
    var message = client.publish("status").text("ok");
    MqttTransport.runCallback(() -> assertThrows(IllegalStateException.class, message::send));
    assertEquals(Result.error(new MqttError.NotConnected()), message.send());
  }

  @Test
  void validatesMetadataAndMetricLabels() {
    assertThrows(
        IllegalArgumentException.class, () -> client.publish("x").text("").operation("  "));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new MqttObservation(
                "x", Qos.EXACTLY_ONCE, Duration.ofSeconds(-1), MqttObservation.Outcome.ERROR));
    assertThrows(NullPointerException.class, () -> new MqttError.Transport(null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PublishProperties(null, "x/+", null, -1, List.of(), false));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PublishProperties(null, null, null, 0x100000000L, List.of(), false));
    assertThrows(IllegalArgumentException.class, () -> new PublishProperties.Property("bad\0", ""));
  }

  @Test
  void propertiesCompareByContentAndRedactPrivateValues() {
    var entries = List.of(new PublishProperties.Property("secret", "private"));
    var a = new PublishProperties("text", "reply", new byte[] {1, 2}, 10, entries, true);
    var b = new PublishProperties("text", "reply", new byte[] {1, 2}, 10, entries, true);
    assertEquals(
        new MqttMessage<>("t", "ok", Qos.AT_LEAST_ONCE, false, a),
        new MqttMessage<>("t", "ok", Qos.AT_LEAST_ONCE, false, b));
    assertEquals(a.hashCode(), b.hashCode());
    assertNotEquals(
        a, new PublishProperties("text", "reply", new byte[] {2, 1}, 10, entries, true));
    assertNotEquals(
        a, new PublishProperties("text", "reply", new byte[] {1, 2}, 10, entries, false));
    assertFalse(a.toString().contains("private"));
    assertEquals(
        PublishProperties.EMPTY, new PublishProperties(null, null, null, -1, List.of(), false));
  }

  @Test
  void matchingReplyWinsBeforeLateNegativePubComp() throws Exception {
    bind();
    bridge.subscriptions(
        (_, qos, _) -> CompletableFuture.completedFuture(qos == null ? 0 : qos.ordinal()),
        true,
        true);
    var events = new LinkedBlockingQueue<MqttObservation>();
    var request =
        client
            .observe(events::add)
            .publish("query")
            .text("?")
            .qos(Qos.EXACTLY_ONCE)
            .requestAsync("r");
    var props = sent.get(2, SECONDS).properties();
    var topic = props.responseTopic().orElseThrow();
    assertTrue(
        bridge.receive(new MqttMessage<>(topic, new byte[] {42}, Qos.AT_LEAST_ONCE, false, props)));
    var result = request.get(2, SECONDS);
    assertArrayEquals(new byte[] {42}, result.orElseThrow().payload());
    assertFalse(reply.isDone());
    assertTrue(reply.complete(Result.error(new MqttError.Uncertain(0, 146))));
    assertSame(result, request.join());
    assertEquals(MqttObservation.Outcome.OK, events.take().outcome());
    bridge.detachAsync().get(2, SECONDS);
    assertTrue(bridge.unresolvedFilters().isEmpty());
    assertTrue(events.isEmpty());
  }

  @Test
  void publishFailureBeforeReplyStillTerminatesRequest() throws Exception {
    bind();
    bridge.subscriptions((_, _, _) -> CompletableFuture.completedFuture(0), true, true);
    var request = client.publish("query").text("?").qos(Qos.EXACTLY_ONCE).requestAsync("r");
    sent.get(2, SECONDS);
    var error = new MqttError.Uncertain(0, 146);
    reply.complete(Result.error(error));
    assertEquals(error, request.get(2, SECONDS).toOptionalError().orElseThrow());
  }

  @Test
  void publishRequestCopiesAndComparesBinaryDataWithoutLoggingIt() {
    var bytes = new byte[] {1, 2};
    var request =
        new PublishRequest(
            "private/topic", bytes, Qos.AT_LEAST_ONCE, true, PublishProperties.EMPTY);
    var copy =
        new PublishRequest(
            request.topic(),
            request.payload(),
            request.qos(),
            request.retain(),
            request.properties());
    bytes[0] = 9;
    request.payload()[1] = 9;
    assertEquals(copy, request);
    assertEquals(copy.hashCode(), request.hashCode());
    assertNotEquals(
        request,
        new PublishRequest(
            request.topic(), bytes, request.qos(), request.retain(), request.properties()));
    assertFalse(request.toString().contains("private"));
    assertFalse(request.toString().contains("[1, 2]"));
  }
}
