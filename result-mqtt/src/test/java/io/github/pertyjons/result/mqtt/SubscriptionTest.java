package io.github.pertyjons.result.mqtt;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.codec.*;
import io.github.pertyjons.result.mqtt.spi.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;

@Timeout(10)
class SubscriptionTest {
  record Command(
      String filter,
      Qos qos,
      Consumer<MqttMessage<byte[]>> receiver,
      CompletableFuture<Integer> ack) {
    void send(byte... bytes) {
      receiver.accept(
          new MqttMessage<>("a/b", bytes, Qos.AT_MOST_ONCE, false, PublishProperties.EMPTY));
    }
  }

  final BlockingQueue<Command> commands = new LinkedBlockingQueue<>();
  final BlockingQueue<PublishRequest> publications = new LinkedBlockingQueue<>();
  final MqttTransport bridge =
      new MqttTransport()
          .bind(
              new Object(),
              Qos.EXACTLY_ONCE,
              true,
              (req, handoff) -> {
                handoff.run();
                publications.add(req);
                return CompletableFuture.completedFuture(
                    Result.ok(new PublishReceipt(req.qos(), List.of())));
              })
          .subscriptions(
              (filter, qos, receiver) -> {
                var cmd = new Command(filter, qos, receiver, new CompletableFuture<>());
                commands.add(cmd);
                return cmd.ack;
              },
              true,
              true);
  final ResultMqttClient client =
      ResultMqttClient.create(bridge).qos(Qos.EXACTLY_ONCE).timeout(Duration.ofSeconds(2));
  final ResultMqttClient.Listener<byte[]> listener = client.subscribe("a/+").bytes();

  @AfterEach
  void close() {
    bridge.disconnected(null);
    bridge.detachAsync().join();
  }

  Command next() throws Exception {
    return Objects.requireNonNull(commands.poll(3, SECONDS));
  }

  void cleanup(int code) throws Exception {
    var cmd = next();
    assertNull(cmd.qos);
    cmd.ack.complete(code);
  }

  @Test
  void filters() {
    for (String invalid :
        List.of("", "a/b#", "a/#/c", "a/+x", "$share/g/a", "a\0", "\ud800", "x".repeat(65536)))
      assertThrows(IllegalArgumentException.class, () -> client.subscribe(invalid));
    assertTrue(new TopicFilter("a/#").intersects(new TopicFilter("a")));
    assertTrue(new TopicFilter("a/+").intersects(new TopicFilter("a/")));
    assertFalse(new TopicFilter("+").intersects(new TopicFilter("/a")));
    assertFalse(new TopicFilter("#").intersects(new TopicFilter("$SYS/#")));
    assertFalse(new TopicFilter("+/x").intersects(new TopicFilter("$SYS/x")));
    listener.listenAsync(_ -> {});
    for (var filter : List.of("+/b", "a/#", "a/+", "a/b"))
      assertInstanceOf(
          MqttError.Overlap.class,
          client
              .subscribe(filter)
              .bytes()
              .listenAsync(_ -> {})
              .result()
              .join()
              .toOptionalError()
              .orElseThrow());
  }

  @Test
  void earlyOrderedAndMalformed() throws Exception {
    var events = new LinkedBlockingQueue<Result<MqttMessage<String>, MqttError>>();
    var errors = new LinkedBlockingQueue<Throwable>();
    try (var pool = Executors.newFixedThreadPool(3)) {
      var reg =
          client
              .subscribe("a/+")
              .text()
              .dispatch(pool, errors::add)
              .listenAsync(
                  e -> {
                    events.add(e);
                    if (e.isError()) throw new IllegalStateException();
                  });
      var cmd = next();
      cmd.send((byte) 0xff);
      cmd.send((byte) 65);
      assertTrue(events.isEmpty());
      cmd.ack.complete(1);
      var sub = reg.result().get().orElseThrow();
      assertEquals(Qos.AT_LEAST_ONCE, sub.grantedQos());
      assertEquals(
          "a/b",
          assertInstanceOf(MqttError.Decode.class, events.take().toOptionalError().orElseThrow())
              .topic());
      assertInstanceOf(IllegalStateException.class, errors.take());
      assertEquals("A", events.take().orElseThrow().payload());
      var end = sub.unsubscribeAsync();
      cleanup(135);
      assertEquals(
          new MqttError.Rejected(MqttError.Packet.UNSUBACK, 135, Optional.empty()),
          end.get().toOptionalError().orElseThrow());
      assertTrue(listener.listenAsync(_ -> {}).result().get().isError());
      var retry = sub.unsubscribeAsync();
      cleanup(17);
      assertEquals(17, retry.get().orElseThrow().reasonCode().orElseThrow());
      var replacement = listener.listenAsync(_ -> {});
      next().ack.complete(0);
      replacement.result().get().orElseThrow();
      cmd.send();
      assertTrue(events.isEmpty());
    }
  }

  @Test
  void cancellationCompensatesLateGrant() throws Exception {
    for (int path = 0; path < 3; path++) {
      var reg = listener.listenAsync(_ -> fail());
      var cmd = next();
      assertTrue(reg.result().thenApply(x -> x).cancel(false));
      assertFalse(reg.result().isDone());
      switch (path) {
        case 0 -> assertTrue(reg.cancel());
        case 1 -> assertTrue(reg.result().cancel(false));
        default -> assertTrue(reg.result().complete(Result.error(new MqttError.Busy())));
      }
      cmd.send();
      cmd.ack.complete(0);
      var done = reg.unsubscribeAsync();
      cleanup(0);
      done.get().orElseThrow();
    }
  }

  @Test
  void pendingTimeout() throws Exception {
    var reg =
        client.timeout(Duration.ofMillis(200)).subscribe("a/+").bytes().listenAsync(_ -> fail());
    var cmd = next();
    assertInstanceOf(MqttError.Timeout.class, reg.result().get().toOptionalError().orElseThrow());
    cmd.ack.complete(1);
    cleanup(0);
    reg.unsubscribeAsync().get().orElseThrow();
  }

  @Test
  void rejectionDiscardsEarlyMessage() throws Exception {
    var reg = listener.listenAsync(_ -> fail());
    var cmd = next();
    cmd.send();
    cmd.ack.complete(128);
    assertEquals(
        new MqttError.Rejected(MqttError.Packet.SUBACK, 128, Optional.empty()),
        reg.result().get().toOptionalError().orElseThrow());
    assertTrue(bridge.unresolvedFilters().isEmpty());
  }

  @Test
  void overflow() throws Exception {
    for (boolean early : List.of(false, true))
      for (boolean size : List.of(false, true)) {
        var reg = listener.buffer(1, 1).dispatch(_ -> {}, _ -> fail()).listenAsync(_ -> fail());
        var cmd = next();
        if (!early) {
          cmd.ack.complete(1);
          reg.result().get().orElseThrow();
        }
        if (size) cmd.send((byte) 1, (byte) 2);
        else {
          cmd.send();
          cmd.send();
        }
        if (early) {
          assertInstanceOf(
              MqttError.Overflow.class, reg.result().get().toOptionalError().orElseThrow());
          cmd.ack.complete(0);
        } else
          assertInstanceOf(
              MqttError.Overflow.class,
              reg.result().get().orElseThrow().termination().get().toOptionalError().orElseThrow());
        cleanup(0);
        reg.unsubscribeAsync().get().orElseThrow();
      }
  }

  @Test
  void executorRejected() throws Exception {
    var reg =
        listener
            .dispatch(
                _ -> {
                  throw new RejectedExecutionException();
                },
                _ -> fail())
            .listenAsync(_ -> fail());
    var cmd = next();
    cmd.ack.complete(0);
    cmd.send();
    assertInstanceOf(
        MqttError.Transport.class,
        reg.result().get().orElseThrow().termination().get().toOptionalError().orElseThrow());
    cleanup(0);
  }

  @Test
  void detachStopsActiveSubscription() throws Exception {
    var reg = listener.listenAsync(_ -> fail());
    var cmd = next();
    cmd.ack.complete(0);
    var sub = reg.result().get().orElseThrow();
    var detached = bridge.detachAsync();
    assertFalse(detached.isDone());
    cmd.send();
    cleanup(0);
    detached.get();
    sub.termination().get().orElseThrow();
  }

  @Test
  void disconnectDuringCleanup() throws Exception {
    var reg = listener.listenAsync(_ -> fail());
    next().ack.complete(0);
    var sub = reg.result().get().orElseThrow();
    var pending = sub.unsubscribeAsync();
    var cmd = next();
    bridge.disconnected(null);
    assertInstanceOf(MqttError.Disconnected.class, pending.get().toOptionalError().orElseThrow());
    cmd.ack.complete(0);
  }

  @Test
  void codec() throws Exception {
    assertInstanceOf(
        MqttError.UnsupportedFeature.class,
        client.publish("test").json(1).send().toOptionalError().orElseThrow());
    assertTrue(publications.isEmpty());
    var explicit =
        client.codec(
            new JsonCodec() {
              public Result<Object, CodecError> decode(String value, java.lang.reflect.Type type) {
                return JsonCodec.attempt(() -> Integer.valueOf(value));
              }

              public Result<String, CodecError> encode(Object value) {
                return Result.ok(value.toString());
              }
            });
    explicit.publish("a/b").json(5).send().orElseThrow();
    var events = new LinkedBlockingQueue<Result<MqttMessage<Integer>, MqttError>>();
    explicit.subscribe("a/+").json(Integer.class).listenAsync(events::add);
    var cmd = next();
    cmd.ack.complete(1);
    var props = new PublishProperties(null, "reply", new byte[] {42}, -1, List.of(), false);
    cmd.receiver.accept(new MqttMessage<>("a/b", new byte[] {65}, Qos.AT_LEAST_ONCE, true, props));
    cmd.send(publications.take().payload());
    var error =
        assertInstanceOf(MqttError.Decode.class, events.take().toOptionalError().orElseThrow());
    assertEquals(props, error.properties());
    assertTrue(error.retained());
    assertEquals(Qos.AT_LEAST_ONCE, error.qos());
    assertEquals(5, events.take().orElseThrow().payload());
  }

  @Test
  void request() throws Exception {
    var request = client.publish("service").text("body");
    assertThrows(IllegalArgumentException.class, () -> request.requestAsync("#"));
    var result = request.requestAsync("reply");
    var cmd = next();
    assertTrue(publications.isEmpty());
    cmd.ack.complete(0);
    var publication = publications.take();
    assertEquals(cmd.filter, publication.properties().responseTopic().orElseThrow());
    var valid =
        new MqttMessage<>(
            cmd.filter, new byte[] {1}, Qos.AT_MOST_ONCE, false, publication.properties());
    cmd.receiver.accept(
        new MqttMessage<>("other", new byte[0], valid.qos(), false, valid.properties()));
    cmd.receiver.accept(
        new MqttMessage<>(cmd.filter, new byte[0], valid.qos(), true, valid.properties()));
    cmd.receiver.accept(
        new MqttMessage<>(cmd.filter, new byte[0], valid.qos(), false, PublishProperties.EMPTY));
    cmd.receiver.accept(valid);
    cmd.receiver.accept(valid);
    assertArrayEquals(valid.payload(), result.get().orElseThrow().payload());
    cleanup(0);
    var rejected = request.requestAsync("reply");
    next().ack.complete(135);
    assertInstanceOf(MqttError.Rejected.class, rejected.get().toOptionalError().orElseThrow());
    assertTrue(publications.isEmpty());
  }

  @Test
  void capacityAndDisconnect() throws Exception {
    var request = client.publish("service").text("body");
    var pending = new ArrayList<CompletableFuture<Result<MqttMessage<byte[]>, MqttError>>>();
    for (int i = 0; i < 64; i++) {
      pending.add(request.requestAsync("reply"));
      next().ack.complete(0);
      publications.take();
    }
    assertInstanceOf(
        MqttError.Busy.class, request.requestAsync("reply").get().toOptionalError().orElseThrow());
    bridge.disconnected(null);
    for (var result : pending)
      assertInstanceOf(MqttError.Disconnected.class, result.get().toOptionalError().orElseThrow());
  }

  @Test
  void reconnectDropsStaleCallbacks() throws Exception {
    var identity = new Object();
    var stale = new CompletableFuture<Consumer<MqttMessage<byte[]>>>();
    var old =
        new MqttTransport()
            .bind(
                identity,
                Qos.EXACTLY_ONCE,
                true,
                (_, _) -> {
                  throw new AssertionError();
                })
            .subscriptions(
                (_, _, receive) -> {
                  stale.complete(receive);
                  return CompletableFuture.completedFuture(0);
                },
                true,
                true);
    var events = new LinkedBlockingQueue<String>();
    var sub =
        ResultMqttClient.create(old)
            .subscribe("a/b")
            .text()
            .listenAsync(event -> events.add("old"))
            .result()
            .get()
            .orElseThrow();
    old.disconnected(null);
    old.detachAsync().get();
    assertInstanceOf(
        MqttError.Disconnected.class, sub.termination().get().toOptionalError().orElseThrow());
    var fresh = new CompletableFuture<Consumer<MqttMessage<byte[]>>>();
    var next =
        new MqttTransport()
            .bind(
                identity,
                Qos.EXACTLY_ONCE,
                true,
                (_, _) -> {
                  throw new AssertionError();
                })
            .subscriptions(
                (_, _, receive) -> {
                  fresh.complete(receive);
                  return CompletableFuture.completedFuture(0);
                },
                true,
                true);
    try {
      ResultMqttClient.create(next)
          .subscribe("a/b")
          .text()
          .listenAsync(event -> events.add("new"))
          .result()
          .get()
          .orElseThrow();
      var message =
          new MqttMessage<>("a/b", new byte[0], Qos.AT_MOST_ONCE, false, PublishProperties.EMPTY);
      stale.get().accept(message);
      fresh.get().accept(message);
      assertEquals("new", events.take());
    } finally {
      next.detachAsync().get();
    }
  }

  @Test
  void requestDetachAndTimeout() throws Exception {
    var timed =
        client
            .timeout(Duration.ofMillis(300))
            .publish("service")
            .text("body")
            .requestAsync("reply");
    next().ack.complete(1);
    publications.take();
    assertInstanceOf(MqttError.Timeout.class, timed.get().toOptionalError().orElseThrow());
    cleanup(0);
    var result = client.publish("service").text("body").requestAsync("reply");
    next().ack.complete(1);
    publications.take();
    var closed = bridge.detachAsync();
    cleanup(0);
    closed.get();
    assertInstanceOf(MqttError.Disconnected.class, result.get().toOptionalError().orElseThrow());
  }

  @Test
  void unknownCleanupKeepsReservation() throws Exception {
    var reg = client.timeout(Duration.ofMillis(250)).subscribe("a/+").bytes().listenAsync(_ -> {});
    next().ack.complete(0);
    var sub = reg.result().get().orElseThrow();
    var cleanup = sub.unsubscribeAsync();
    next();
    assertInstanceOf(MqttError.Timeout.class, cleanup.get().toOptionalError().orElseThrow());
    assertInstanceOf(
        MqttError.Overlap.class,
        listener.listenAsync(_ -> {}).result().get().toOptionalError().orElseThrow());
    bridge.detachAsync().get();
    assertEquals(Set.of("a/+"), bridge.unresolvedFilters());
  }

  @Test
  void unsupportedFeaturesBeforeIo() throws Exception {
    var v3 =
        new MqttTransport()
            .bind(
                new Object(),
                Qos.AT_MOST_ONCE,
                true,
                (_, _) -> {
                  throw new AssertionError();
                })
            .subscriptions(
                (_, _, _) -> {
                  throw new AssertionError();
                },
                false,
                false);
    try {
      var mqtt = ResultMqttClient.create(v3);
      assertInstanceOf(
          MqttError.UnsupportedFeature.class,
          mqtt.subscribe("#")
              .bytes()
              .listenAsync(_ -> {})
              .result()
              .get()
              .toOptionalError()
              .orElseThrow());
      assertInstanceOf(
          MqttError.UnsupportedFeature.class,
          mqtt.publish("service")
              .text("body")
              .requestAsync("reply")
              .get()
              .toOptionalError()
              .orElseThrow());
    } finally {
      v3.detachAsync().get();
    }
  }

  @Test
  void registrationCallbackCanAwaitEarlyDelivery() throws Exception {
    var delivery = new CompletableFuture<String>();
    var reg = listener.listenAsync(msg -> delivery.complete(msg.orElseThrow().topic()));
    var waiter = reg.result().thenApply(_ -> delivery.join());
    var cmd = next();
    cmd.send();
    cmd.ack.complete(0);
    assertEquals("a/b", waiter.get(2, SECONDS));
  }

  @Test
  void disconnectContinuationsMayAwaitDetach() throws Exception {
    var reg = listener.listenAsync(_ -> {});
    next().ack.complete(1);
    var sub = reg.result().get().orElseThrow();
    var pending = client.subscribe("b").text().listenAsync(_ -> {});
    next();
    var request = client.publish("q").text("").requestAsync("r");
    next().ack.complete(0);
    publications.take();
    Runnable waitForDetach = () -> bridge.detachAsync().join();
    var done =
        CompletableFuture.allOf(
            sub.termination().thenRun(waitForDetach),
            pending.result().thenRun(waitForDetach),
            request.thenRun(waitForDetach));
    bridge.disconnected(null);
    done.get(3, SECONDS);
    assertInstanceOf(
        MqttError.Disconnected.class, pending.result().join().toOptionalError().orElseThrow());
  }

  @Test
  void orderlyDetachOfPendingRegistrationIsNotCancellation() throws Exception {
    var pending = listener.listenAsync(_ -> {});
    var cmd = next();
    var closed = bridge.detachAsync();
    assertInstanceOf(
        MqttError.Disconnected.class, pending.result().get().toOptionalError().orElseThrow());
    cmd.ack.complete(0);
    cleanup(0);
    closed.get();
    assertTrue(bridge.unresolvedFilters().isEmpty());
  }

  @Test
  void terminationCanAwaitCleanup() throws Exception {
    var reg = listener.listenAsync(_ -> {});
    next().ack.complete(1);
    var sub = reg.result().get().orElseThrow();
    var waiter = sub.termination().thenApply(_ -> sub.unsubscribeAsync().join());
    sub.unsubscribeAsync();
    cleanup(0);
    assertTrue(waiter.get(1, SECONDS).isOk());
  }

  @Test
  void failedUnsubscribeCannotBeRetriedAfterLoss() throws Exception {
    var reg = listener.listenAsync(_ -> {});
    next().ack.complete(1);
    var sub = reg.result().get().orElseThrow();
    var first = sub.unsubscribeAsync();
    cleanup(135);
    assertInstanceOf(MqttError.Rejected.class, first.get().toOptionalError().orElseThrow());
    bridge.disconnected(null);
    bridge.detachAsync().get();
    assertInstanceOf(
        MqttError.Disconnected.class, sub.unsubscribeAsync().get().toOptionalError().orElseThrow());
  }

  @Test
  void requestUsesItsOwnDeadlineBeforePublish() throws Exception {
    var request =
        client
            .timeout(Duration.ofMillis(80))
            .publish("service")
            .text("body")
            .timeout(Duration.ofSeconds(2))
            .requestAsync("reply");
    var pending = next();
    assertThrows(TimeoutException.class, () -> request.get(200, TimeUnit.MILLISECONDS));
    pending.ack.complete(1);
    publications.take();
    request.cancel(false);
    cleanup(0);
    var shortRequest =
        client
            .publish("service")
            .text("body")
            .timeout(Duration.ofMillis(200))
            .requestAsync("reply");
    var slow = next();
    assertEquals(new MqttError.Timeout(false), shortRequest.get().toOptionalError().orElseThrow());
    slow.ack.complete(0);
    cleanup(0);
    assertTrue(publications.isEmpty());
  }

  @Test
  void lateUnsubAckRestoresAllSlots() throws Exception {
    var request = client.publish("service").text("body").timeout(Duration.ofMillis(750));
    var delayed = new ArrayList<Command>();
    for (int i = 0; i < 64; i++) {
      var outcome = request.requestAsync("reply");
      next().ack.complete(1);
      publications.take();
      outcome.cancel(false);
      var unsub = next();
      assertNull(unsub.qos);
      delayed.add(unsub);
    }
    assertInstanceOf(
        MqttError.Busy.class, request.requestAsync("reply").get().toOptionalError().orElseThrow());
    Thread.sleep(950);
    delayed.forEach(c -> c.ack.complete(0));
    long start = System.nanoTime();
    while (!bridge.unresolvedFilters().isEmpty() && System.nanoTime() - start < SECONDS.toNanos(2))
      Thread.sleep(5);
    assertTrue(bridge.unresolvedFilters().isEmpty());
    var slots = bridge.subscriptions();
    for (int i = 0; i < 64; i++) assertTrue(slots.acquire().isEmpty());
    assertInstanceOf(MqttError.Busy.class, slots.acquire().orElseThrow());
  }

  @Test
  void failuresInApplicationDispatchTerminateSubscription() throws Exception {
    var reg =
        listener
            .dispatch(
                _ -> {
                  throw new IllegalStateException();
                },
                _ -> {})
            .listenAsync(_ -> {});
    var cmd = next();
    cmd.ack.complete(1);
    cmd.send();
    assertInstanceOf(
        MqttError.Transport.class,
        reg.result().get().orElseThrow().termination().get().toOptionalError().orElseThrow());
    cleanup(0);
    reg.unsubscribeAsync().get();
    var fatal = new AssertionError("hook");
    var escaped = new CompletableFuture<Throwable>();
    var other =
        listener
            .dispatch(
                task ->
                    Thread.ofVirtual()
                        .uncaughtExceptionHandler((_, e) -> escaped.complete(e))
                        .start(task),
                _ -> {
                  throw fatal;
                })
            .listenAsync(
                _ -> {
                  throw new IllegalArgumentException();
                });
    var delivery = next();
    delivery.ack.complete(1);
    delivery.send();
    var end = other.result().get().orElseThrow().termination();
    assertSame(fatal, assertThrows(ExecutionException.class, end::get).getCause());
    assertSame(fatal, escaped.get());
    cleanup(0);
  }

  @Test
  void subscriberFailuresAreUnwrapped() throws Exception {
    var reg = listener.listenAsync(_ -> {});
    var error = new AssertionError();
    next().ack.completeExceptionally(new CompletionException(error));
    assertSame(error, assertThrows(ExecutionException.class, reg.result()::get).getCause());
    var another = client.subscribe("b").text().listenAsync(_ -> {});
    next().ack.completeExceptionally(new Subscriber.ConnectionLost(new IllegalStateException()));
    assertInstanceOf(
        MqttError.Disconnected.class, another.result().get().toOptionalError().orElseThrow());
  }

  @Test
  void invalidJsonConfigFailsBeforeIo() throws Exception {
    assertThrows(NullPointerException.class, () -> client.publish("x").json(null));
    assertThrows(NullPointerException.class, () -> client.subscribe("x").json((Class<?>) null));
    assertThrows(NullPointerException.class, () -> client.subscribe("x").json((TypeRef<?>) null));
    var reg = client.subscribe("x").json(String.class).listenAsync(_ -> {});
    assertInstanceOf(
        MqttError.UnsupportedFeature.class, reg.result().get().toOptionalError().orElseThrow());
    assertTrue(commands.isEmpty());
  }

  @Test
  void singleLevelCannotOverlapSlashHash() {
    assertFalse(new TopicFilter("/#").intersects(new TopicFilter("+")));
    assertFalse(new TopicFilter("+").intersects(new TopicFilter("/#")));
    assertTrue(new TopicFilter("/#").intersects(new TopicFilter("+/+")));
  }

  @Test
  void externalNullCompletionStartsCleanupWithoutWaitingForSubAck() throws Exception {
    var reg =
        client.timeout(Duration.ofMillis(300)).subscribe("a/+").bytes().listenAsync(_ -> fail());
    var cmd = next();
    assertTrue(reg.result().complete(null));
    assertInstanceOf(
        NullPointerException.class,
        assertThrows(ExecutionException.class, reg.result()::get).getCause());
    Thread.sleep(500);
    // The cleanup timer must have started at external completion, even without SUBACK.
    var cleanup = reg.unsubscribeAsync().get(150, TimeUnit.MILLISECONDS);
    assertInstanceOf(MqttError.Timeout.class, cleanup.toOptionalError().orElseThrow());
    cmd.ack.complete(0);
    cleanup(0);
  }

  @Test
  void observeOnlyTheFinalRequestOutcomeAndUseSelectedQos() throws Exception {
    var events = new LinkedBlockingQueue<MqttObservation>();
    var query =
        client
            .observe(events::add)
            .publish("query")
            .text("?")
            .qos(Qos.AT_LEAST_ONCE)
            .operation("lookup");
    var pending = query.requestAsync("reply");
    var cmd = next();
    assertEquals(Qos.AT_LEAST_ONCE, cmd.qos);
    cmd.ack.complete(1);
    var sent = publications.take();
    assertEquals(Qos.AT_LEAST_ONCE, sent.qos());
    assertInstanceOf(MqttError.Timeout.class, pending.get().toOptionalError().orElseThrow());
    var event = events.take();
    assertEquals(MqttObservation.Outcome.ERROR, event.outcome());
    assertEquals("lookup", event.operation());
    assertEquals(Qos.AT_LEAST_ONCE, event.qos());
    cleanup(0);

    var denied = query.requestAsync("reply");
    next().ack.complete(135);
    assertTrue(denied.get().isError());
    assertEquals(MqttObservation.Outcome.ERROR, events.take().outcome());
    var cancelled = query.requestAsync("reply");
    var late = next();
    assertTrue(cancelled.cancel(false));
    late.ack.complete(1);
    cleanup(0);
    assertEquals(MqttObservation.Outcome.CANCELLED, events.take().outcome());
    assertTrue(events.isEmpty());
  }

  @Test
  void observeLocalRejectionsAndEncodingFailures() throws Exception {
    var events = new LinkedBlockingQueue<MqttObservation>();
    var mqtt = client.observe(events::add);
    var missing = mqtt.publish("a").json(1).send().toOptionalError().orElseThrow();
    assertEquals(
        missing,
        mqtt.subscribe("a")
            .json(Integer.class)
            .listenAsync(_ -> fail())
            .result()
            .get()
            .toOptionalError()
            .orElseThrow());
    assertEquals(MqttObservation.Outcome.ERROR, events.take().outcome());
    var broken =
        mqtt.codec(
            new JsonCodec() {
              public Result<Object, CodecError> decode(String value, java.lang.reflect.Type type) {
                return fail();
              }

              public Result<String, CodecError> encode(Object value) {
                return Result.error(CodecError.of("invalid"));
              }
            });
    assertInstanceOf(
        MqttError.Encode.class,
        broken.publish("a").json(1).requestAsync("reply").get().toOptionalError().orElseThrow());
    assertEquals(MqttObservation.Outcome.ERROR, events.take().outcome());
    assertTrue(publications.isEmpty());
    assertTrue(commands.isEmpty());
  }

  @Test
  void snapshotsBothSpiDeliveryPathsBeforeSuback() throws Exception {
    var events = new LinkedBlockingQueue<byte[]>();
    var reg = listener.listenAsync(event -> events.add(event.orElseThrow().payload()));
    var cmd = next();
    var data = new byte[] {1};
    var msg = new MqttMessage<>("a/b", data, Qos.AT_MOST_ONCE, false, PublishProperties.EMPTY);
    assertTrue(bridge.receive(msg));
    data[0] = 2;
    cmd.receiver.accept(msg);
    data[0] = 3;
    cmd.ack.complete(0);
    reg.result().get().orElseThrow();
    assertArrayEquals(new byte[] {1}, events.take());
    assertArrayEquals(new byte[] {2}, events.take());
  }

  @Test
  void requestReplyQueueHasInclusiveFourMiBLimit() throws Exception {
    int limit = 4 * 1024 * 1024;
    for (int size : List.of(limit, limit + 1)) {
      var pending = client.publish("query").text("?").requestAsync("r");
      var cmd = next();
      cmd.ack.complete(1);
      var props = publications.take().properties();
      cmd.receiver.accept(
          new MqttMessage<>(cmd.filter, new byte[size], Qos.AT_LEAST_ONCE, false, props));
      var result = pending.get();
      if (size == limit) assertEquals(limit, result.orElseThrow().payload().length);
      else assertEquals(new MqttError.Overflow(cmd.filter), result.toOptionalError().orElseThrow());
      cleanup(0);
    }
  }

  @Test
  void disconnectDiscardsQueuedMessagesWhileCurrentHandlerFinishes() throws Exception {
    var started = new CompletableFuture<Void>();
    var resume = new CompletableFuture<Void>();
    var delivered = new LinkedBlockingQueue<Byte>();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var registration =
          listener
              .dispatch(pool, _ -> fail())
              .listenAsync(
                  event -> {
                    delivered.add(event.orElseThrow().payload()[0]);
                    started.complete(null);
                    resume.join();
                  });
      var cmd = next();
      cmd.ack.complete(1);
      var sub = registration.result().get().orElseThrow();
      cmd.send((byte) 1);
      try {
        started.get(2, SECONDS);
        cmd.send((byte) 2);
        bridge.disconnected(null);
        assertInstanceOf(
            MqttError.Disconnected.class, sub.termination().get().toOptionalError().orElseThrow());
      } finally {
        resume.complete(null);
      }
    }
    assertEquals(List.of((byte) 1), List.copyOf(delivered));
  }
}
