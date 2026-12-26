package io.github.pertyjons.result.mqtt;

import io.github.pertyjons.result.Result;
import io.github.pertyjons.result.codec.*;
import io.github.pertyjons.result.mqtt.spi.PublishRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Immutable messaging defaults over an application-owned MQTT connection. */
public final class ResultMqttClient {
  private static final Pattern SLOT = Pattern.compile("\\{[^/{}]+}");
  private final MqttTransport transport;
  private final String base;
  private final Optional<JsonCodec> codec;
  private final Qos qos;
  private final Duration timeout;
  private final Consumer<MqttObservation> observer;

  private ResultMqttClient(
      MqttTransport transport,
      String base,
      Qos qos,
      Duration timeout,
      Consumer<MqttObservation> observer,
      Optional<JsonCodec> codec) {
    this.codec = codec;
    this.transport = Objects.requireNonNull(transport);
    this.base = base;
    this.qos = Objects.requireNonNull(qos);
    this.timeout = positive(timeout);
    this.observer = Objects.requireNonNull(observer);
  }

  /**
   * Create a publisher with QoS 0 and a 30 second timeout.
   *
   * @param transport bound connection bridge
   * @return publisher sharing this connection
   */
  public static ResultMqttClient create(MqttTransport transport) {
    return new ResultMqttClient(
        transport,
        "",
        Qos.AT_MOST_ONCE,
        Duration.ofSeconds(30),
        _ -> {},
        ServiceLoader.load(JsonCodec.class).findFirst());
  }

  /**
   * Replace the prefix. A literal slash separates it from each topic.
   *
   * @param prefix topic prefix
   * @return a new immutable configuration
   */
  public ResultMqttClient baseTopic(String prefix) {
    return new ResultMqttClient(transport, topic(prefix) + "/", qos, timeout, observer, codec);
  }

  /**
   * Set the default quality of service.
   *
   * @param value quality of service
   * @return a new immutable configuration
   */
  public ResultMqttClient qos(Qos value) {
    return new ResultMqttClient(transport, base, value, timeout, observer, codec);
  }

  /**
   * Set a positive end-to-end deadline relative to submission.
   *
   * @param value positive maximum duration
   * @return a new immutable configuration
   */
  public ResultMqttClient timeout(Duration value) {
    return new ResultMqttClient(transport, base, qos, value, observer, codec);
  }

  /**
   * Observe each send or request once, including failures before submission. A request covers
   * registration through reply. Observers run asynchronously and must return promptly.
   *
   * @param value nonblocking observation handler
   * @return a new immutable configuration
   */
  public ResultMqttClient observe(Consumer<MqttObservation> value) {
    return new ResultMqttClient(transport, base, qos, timeout, value, codec);
  }

  /**
   * Remove the prefix while retaining the other configuration.
   *
   * @return a client for absolute topics
   */
  public ResultMqttClient withoutBaseTopic() {
    return new ResultMqttClient(transport, "", qos, timeout, observer, codec);
  }

  /**
   * Publish to a literal topic. Empty levels and leading slashes are significant.
   *
   * @param name topic name relative to the configured prefix
   * @return payload selection step
   */
  public Payload publishLiteral(String name) {
    return new Payload(topic(base + Objects.requireNonNull(name)));
  }

  /**
   * Expand brace placeholders in order. Use publishLiteral for literal braces. Each argument must
   * be a single nonempty level.
   *
   * @param template topic with brace placeholders
   * @param args one value per placeholder
   * @return payload selection step
   */
  public Payload publish(String template, Object... args) {
    var matcher = SLOT.matcher(template);
    var out = new StringBuilder();
    int index = 0;
    int start = 0;
    while (matcher.find()) {
      if (index >= args.length) throw new IllegalArgumentException("Missing topic argument");
      var part = Objects.requireNonNull(args[index++]).toString();
      if (part.isEmpty() || part.contains("/")) throw new IllegalArgumentException("Invalid level");
      out.append(template, start, matcher.start()).append(part);
      start = matcher.end();
    }
    if (index != args.length) throw new IllegalArgumentException("Extra topic argument");
    return publishLiteral(out.append(template, start, template.length()).toString());
  }

  private static Duration positive(Duration duration) {
    if (!duration.isPositive()) throw new IllegalArgumentException("Nonpositive timeout");
    duration.toNanos();
    return duration;
  }

  private static byte[] utf8(String value) {
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
      throw new IllegalArgumentException("Malformed UTF-16");
    }
    return value.getBytes(StandardCharsets.UTF_8);
  }

  static String field(String value) {
    if (value.indexOf(0) >= 0 || utf8(value).length > 65535) {
      throw new IllegalArgumentException("Invalid MQTT string");
    }
    return value;
  }

  static String topic(String value) {
    if (value.isEmpty() || value.contains("#") || value.contains("+")) {
      throw new IllegalArgumentException("Invalid publish topic");
    }
    return field(value);
  }

  /**
   * Configure a shared JSON provider.
   *
   * @param value explicit codec
   * @return new client configuration
   */
  public ResultMqttClient codec(JsonCodec value) {
    return new ResultMqttClient(transport, base, qos, timeout, observer, Optional.of(value));
  }

  private static Result<String, CodecError> decodeText(byte[] input) {
    return JsonCodec.attempt(
        () -> StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString());
  }

  /**
   * Select a filter relative to the base topic.
   *
   * @param filter MQTT topic filter
   * @return payload selection
   */
  public Listen subscribe(String filter) {
    return new Listen(new TopicFilter(field(base + Objects.requireNonNull(filter))));
  }

  /** Incoming payload selection. */
  public final class Listen {
    private final TopicFilter filter;

    private Listen(TopicFilter filter) {
      this.filter = filter;
    }

    private <T> Listener<T> decode(Function<byte[], Result<T, CodecError>> decoder) {
      return decode(decoder, false);
    }

    private <T> Listener<T> decode(Function<byte[], Result<T, CodecError>> decoder, boolean json) {
      return new Listener<>(
          filter,
          decoder,
          json,
          256,
          4 * 1024 * 1024,
          Thread::startVirtualThread,
          ex ->
              Thread.currentThread()
                  .getUncaughtExceptionHandler()
                  .uncaughtException(Thread.currentThread(), ex));
    }

    /**
     * Deliver original bytes.
     *
     * @return binary listener
     */
    public Listener<byte[]> bytes() {
      return decode(Result::ok);
    }

    /**
     * Decode text using strict UTF-8.
     *
     * @return strict UTF-8 listener
     */
    public Listener<String> text() {
      return decode(ResultMqttClient::decodeText);
    }

    /**
     * Decode JSON using the client codec.
     *
     * @param <T> payload type
     * @param type target type
     * @return JSON listener for a class
     */
    public <T> Listener<T> json(Class<T> type) {
      Objects.requireNonNull(type);
      return decode(b -> decodeText(b).flatMap(s -> codec.orElseThrow().decode(s, type)), true);
    }

    /**
     * Decode JSON using the client codec.
     *
     * @param <T> payload type
     * @param type target type
     * @return JSON listener for a generic type
     */
    public <T> Listener<T> json(TypeRef<T> type) {
      Objects.requireNonNull(type);
      return decode(b -> decodeText(b).flatMap(s -> codec.orElseThrow().decode(s, type)), true);
    }
  }

  /**
   * Immutable per-subscription delivery configuration.
   *
   * @param <T> payload type
   */
  public final class Listener<T> {
    private final TopicFilter filter;
    private final Function<byte[], Result<T, CodecError>> decoder;
    private final boolean json;
    private final int messages;
    private final long bytes;
    private final Executor executor;
    private final Consumer<Throwable> errors;

    private Listener(
        TopicFilter filter,
        Function<byte[], Result<T, CodecError>> decoder,
        boolean json,
        int messages,
        long bytes,
        Executor executor,
        Consumer<Throwable> errors) {
      this.filter = filter;
      this.decoder = decoder;
      this.json = json;
      this.messages = messages;
      this.bytes = bytes;
      this.executor = executor;
      this.errors = errors;
    }

    /**
     * Bound the waiting queue.
     *
     * @param count maximum queued messages
     * @param size maximum queued payload bytes
     * @return listener with positive queue limits on messages and total payload bytes
     */
    public Listener<T> buffer(int count, long size) {
      if (count < 1 || size < 1) throw new IllegalArgumentException("Invalid queue capacity");
      return new Listener<>(filter, decoder, json, count, size, executor, errors);
    }

    /**
     * Configure ordered dispatch.
     *
     * @param target application executor
     * @param hook handler exception callback
     * @return listener using the given executor and handler error hook
     */
    public Listener<T> dispatch(Executor target, Consumer<Throwable> hook) {
      return new Listener<>(
          filter,
          decoder,
          json,
          messages,
          bytes,
          Objects.requireNonNull(target),
          Objects.requireNonNull(hook));
    }

    /**
     * Register a handler for individual results.
     *
     * @param handler ordered delivery after SUBACK
     * @return pending registration
     */
    public Registration listenAsync(Consumer<Result<MqttMessage<T>, MqttError>> handler) {
      return listen(handler, qos, timeout, () -> {});
    }

    private Registration listen(
        Consumer<Result<MqttMessage<T>, MqttError>> handler,
        Qos requested,
        Duration deadline,
        Runnable onRemoval) {
      Objects.requireNonNull(handler);
      var routes = transport.subscriptions();
      var sub =
          new Subscription(
              routes,
              filter,
              requested,
              deadline,
              messages,
              bytes,
              executor,
              msg ->
                  handler.accept(
                      decoder
                          .apply(msg.payload())
                          .map(msg::decoded)
                          .mapError(
                              e ->
                                  new MqttError.Decode(
                                      msg.topic(),
                                      msg.qos(),
                                      msg.retained(),
                                      msg.properties(),
                                      e))),
              errors,
              onRemoval);
      if (json && codec.isEmpty())
        sub.reject(new MqttError.UnsupportedFeature("No JsonCodec configured"));
      else routes.start(sub);
      return sub.registration;
    }
  }

  /** Payload selection. No network activity occurs before send. */
  public final class Payload {
    private final String name;

    private Payload(String name) {
      this.name = name;
    }

    /**
     * Snapshot binary data. An empty retained payload clears the retained value.
     *
     * @param value binary payload
     * @return publish description
     */
    public Publish bytes(byte[] value) {
      return new Publish(
          name, Result.ok(value.clone()), qos, false, timeout, "publish", PublishProperties.EMPTY);
    }

    /**
     * Encode strict UTF-8 without setting MQTT 5 properties implicitly.
     *
     * @param value well-formed Unicode text
     * @return publish description
     */
    public Publish text(String value) {
      return new Publish(
          name, Result.ok(utf8(value)), qos, false, timeout, "publish", PublishProperties.EMPTY);
    }

    /**
     * Encode a snapshot with the configured or discovered provider.
     *
     * @param value object to encode
     * @return publish description carrying any encoding failure
     */
    public Publish json(Object value) {
      Objects.requireNonNull(value);
      Result<byte[], MqttError> encoded =
          codec.isEmpty()
              ? Result.error(new MqttError.UnsupportedFeature("No JsonCodec configured"))
              : codec
                  .orElseThrow()
                  .encode(value)
                  .flatMap(str -> JsonCodec.attempt(() -> utf8(str)))
                  .mapError(e -> new MqttError.Encode(name, e));
      return new Publish(name, encoded, qos, false, timeout, "publish", PublishProperties.EMPTY);
    }
  }

  /** A reusable, immutable publish description. Each terminal call submits a separate message. */
  public final class Publish {
    private final String name;
    private final Result<byte[], MqttError> data;
    private final Qos level;
    private final boolean retained;
    private final Duration limit;
    private final String label;
    private final PublishProperties props;

    private Publish(
        String name,
        Result<byte[], MqttError> data,
        Qos level,
        boolean retained,
        Duration limit,
        String label,
        PublishProperties props) {
      this.name = name;
      this.data = data;
      this.level = Objects.requireNonNull(level);
      this.retained = retained;
      this.limit = limit;
      if (label.isBlank()) throw new IllegalArgumentException("Blank operation");
      this.label = label;
      this.props = props;
    }

    /**
     * Override the quality of service.
     *
     * @param value quality of service
     * @return a new immutable configuration
     */
    public Publish qos(Qos value) {
      return new Publish(name, data, value, retained, limit, label, props);
    }

    /**
     * Set RETAIN.
     *
     * @param value whether the broker should retain this message
     * @return a new immutable configuration
     */
    public Publish retain(boolean value) {
      return new Publish(name, data, level, value, limit, label, props);
    }

    /**
     * Override the deadline.
     *
     * @param value positive maximum duration
     * @return a new immutable configuration
     */
    public Publish timeout(Duration value) {
      return new Publish(name, data, level, retained, positive(value), label, props);
    }

    /**
     * Set a low-cardinality metric label.
     *
     * @param value logical operation name
     * @return a new immutable configuration
     */
    public Publish operation(String value) {
      return new Publish(name, data, level, retained, limit, value, props);
    }

    private Publish properties(PublishProperties value) {
      return new Publish(name, data, level, retained, limit, label, value);
    }

    /**
     * Append an MQTT 5 user property.
     *
     * @param key user property name
     * @param value user property value
     * @return a new immutable configuration
     */
    public Publish userProperty(String key, String value) {
      return properties(props.add(key, value));
    }

    /**
     * Set the MQTT 5 Content Type.
     *
     * @param value content type label
     * @return a new immutable configuration
     */
    public Publish contentType(String value) {
      Objects.requireNonNull(value);
      return properties(
          new PublishProperties(
              value, props.response, props.correlation, props.expiry, props.entries));
    }

    /**
     * Set an absolute MQTT 5 Response Topic.
     *
     * @param value reply topic without wildcards
     * @return a new immutable configuration
     */
    public Publish responseTopic(String value) {
      Objects.requireNonNull(value);
      return properties(
          new PublishProperties(props.type, value, props.correlation, props.expiry, props.entries));
    }

    /**
     * Set MQTT 5 Correlation Data.
     *
     * @param value binary correlation value
     * @return a new immutable configuration
     */
    public Publish correlationData(byte[] value) {
      Objects.requireNonNull(value);
      return properties(
          new PublishProperties(props.type, props.response, value, props.expiry, props.entries));
    }

    /**
     * Set an unsigned MQTT 5 expiry interval in whole seconds.
     *
     * @param value lifetime in whole seconds
     * @return a new immutable configuration
     */
    public Publish messageExpiry(Duration value) {
      if (value.isNegative() || value.getNano() != 0 || value.getSeconds() > 0xffffffffL) {
        throw new IllegalArgumentException("Invalid expiry interval");
      }
      return properties(
          new PublishProperties(
              props.type, props.response, props.correlation, value.getSeconds(), props.entries));
    }

    /**
     * Subscribe to a unique child of the absolute reply prefix, then publish an MQTT 5 request. The
     * reply subscription requests the selected publish QoS. Each call supplies fresh response and
     * correlation properties. The deadline covers both registration and the reply. Cancellation
     * cannot recall a submitted publish. A matching reply wins even if the publish acknowledgement
     * is pending. The reply queue holds at most 256 messages and 4 MiB of payloads.
     *
     * @param replyPrefix absolute topic prefix without wildcards
     * @return the first matching non-retained reply
     */
    public CompletableFuture<Result<MqttMessage<byte[]>, MqttError>> requestAsync(
        String replyPrefix) {
      if (retained || props.response != null || props.correlation != null)
        throw new IllegalArgumentException(
            "Requests require non-retained messages and generated reply properties");
      String reply = topic(topic(replyPrefix) + "/" + UUID.randomUUID());
      var replyFilter = new TopicFilter(reply);
      byte[] key = utf8(UUID.randomUUID().toString());
      var observation = new MqttObservation.Pending(label, level, observer);
      if (data.isError()) return observation.reject(data.toOptionalError().orElseThrow());
      var routes = transport.subscriptions();
      var denied = transport.checkPublish(level).or(routes::acquire);
      if (denied.isPresent()) return observation.reject(denied.orElseThrow());

      var response = new CompletableFuture<MqttMessage<byte[]>>();
      long start = System.nanoTime();
      var registration =
          new Listen(replyFilter)
              .bytes()
              .listen(
                  event -> {
                    var message = event.orElseThrow();
                    if (!message.retained()
                        && reply.equals(message.topic())
                        && Arrays.equals(key, message.properties().correlation))
                      response.complete(message);
                  },
                  level,
                  limit,
                  routes::release);
      var timer = new CompletableFuture<Void>();
      class Request extends TerminalFuture<Result<MqttMessage<byte[]>, MqttError>> {
        private boolean submitted, expired;

        synchronized boolean handoff() {
          if (expired || decided() || System.nanoTime() - start >= limit.toNanos()) return false;
          submitted = true;
          return true;
        }

        void timeout() {
          boolean sent;
          synchronized (this) {
            expired = true;
            sent = submitted;
          }
          complete(Result.error(new MqttError.Timeout(sent)));
        }

        private void stop() {
          timer.complete(null);
          registration.unsubscribeAsync();
        }

        @Override
        protected void succeeded(Result<MqttMessage<byte[]>, MqttError> value) {
          stop();
          observation.finish(value, null);
        }

        @Override
        protected void failed(Throwable failure) {
          stop();
          observation.finish(null, failure);
        }
      }
      var outcome = new Request();
      // A correlated reply is sufficient evidence even if PUBACK or PUBCOMP arrives later.
      response.thenAccept(message -> outcome.complete(Result.ok(message)));
      timer
          .orTimeout(
              Math.max(0, limit.toNanos() - (System.nanoTime() - start)), TimeUnit.NANOSECONDS)
          .whenCompleteAsync(
              (_, failure) -> {
                if (failure != null) outcome.timeout();
              },
              Thread::startVirtualThread);
      registration
          .result()
          .whenCompleteAsync(
              (grant, failure) -> {
                if (outcome.decided()) return;
                if (failure != null) {
                  outcome.completeExceptionally(failure);
                  return;
                }
                if (grant.isError()) {
                  var reason = grant.toOptionalError().orElseThrow();
                  outcome.complete(
                      Result.error(
                          reason instanceof MqttError.Timeout
                              ? new MqttError.Timeout(false)
                              : reason));
                  return;
                }
                grant
                    .orElseThrow()
                    .termination()
                    .whenComplete(
                        (end, error) -> {
                          if (error != null) outcome.completeExceptionally(error);
                          else
                            outcome.complete(
                                Result.error(
                                    end.toOptionalError()
                                        .orElseGet(
                                            () -> new MqttError.Disconnected(Optional.empty()))));
                        });
                long left = limit.toNanos() - (System.nanoTime() - start);
                if (left <= 0) {
                  outcome.complete(Result.error(new MqttError.Timeout(false)));
                  return;
                }

                if (outcome.decided()) return;
                var sent =
                    responseTopic(reply)
                        .correlationData(key)
                        .timeout(Duration.ofNanos(left))
                        .submit(outcome::handoff, null);
                outcome.whenComplete((_, _) -> sent.cancel(false));
                sent.whenComplete(
                    (receipt, error) -> {
                      if (error != null) outcome.completeExceptionally(error);
                      else if (receipt.isError())
                        outcome.complete(Result.error(receipt.toOptionalError().orElseThrow()));
                    });
              },
              Thread::startVirtualThread);
      return outcome;
    }

    /**
     * Submit once. Cancelling the returned future cannot recall an accepted message.
     *
     * @return cancellable publish outcome
     */
    public CompletableFuture<Result<PublishReceipt, MqttError>> sendAsync() {
      var observation = new MqttObservation.Pending(label, level, observer);
      if (data.isError()) return observation.reject(data.toOptionalError().orElseThrow());
      return submit(() -> true, observation);
    }

    private CompletableFuture<Result<PublishReceipt, MqttError>> submit(
        java.util.function.BooleanSupplier handoff, MqttObservation.@Nullable Pending observation) {
      return new PublishExchange(
              new PublishRequest(name, data.orElseThrow(), level, retained, props),
              limit,
              observation,
              handoff)
          .start(transport);
    }

    /**
     * Block only on application threads. Never call from native callbacks.
     *
     * @return receipt or expected publish failure
     */
    public Result<PublishReceipt, MqttError> send() {
      MqttTransport.checkBlockingAllowed();
      if (Thread.currentThread().isInterrupted()) {
        Result<PublishReceipt, MqttError> result = Result.error(new MqttError.Interrupted());
        new MqttObservation.Pending(label, level, observer).finish(result, null);
        return result;
      }
      var future = sendAsync();
      try {
        return future.get();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        Result<PublishReceipt, MqttError> interrupted = Result.error(new MqttError.Interrupted());
        if (future.complete(interrupted)) return interrupted;
        return future.join();
      } catch (ExecutionException ex) {
        Throwable cause = ex.getCause();
        while (cause instanceof CompletionException && cause.getCause() != null)
          cause = cause.getCause();
        if (cause instanceof Error fatal) throw fatal;
        if (cause instanceof RuntimeException runtime) throw runtime;
        throw new CompletionException(cause);
      }
    }
  }
}
