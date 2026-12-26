# Implementation plan for result-mqtt

Java 25. Steps 1–6 are implemented for the clean-session profile. See the [usage examples](../README.md#mqtt-subscriptions-and-requests) and [broker matrix](../experiments/mqtt/README.md). The common API uses `result-codec`. Each adapter exposes one native client. JSON providers are optional.

The application reconnects explicitly with a fresh bridge. Persistent sessions and automatic reconnect remain gated by the separate durable session milestone below. HiveMQ 5 QoS 2 publishing remains disabled pending reliable PUBCOMP correlation. Paho 5 serializes QoS 2 against other publishes by returning Busy on contention.

## 1. Move the codecs out of HTTP

Make a clean, breaking move in a standalone change. Keep the existing string-based JsonCodec contract and behavior. Defer any new binary codec abstraction until a concrete format requires it.

| Types | Current package | New package | New artifact |
| --- | --- | --- | --- |
| `JsonCodec`, `CodecError`, `TypeRef` | `io.github.pertyjons.result.http` | `io.github.pertyjons.result.codec` | `result-codec` |
| `JacksonCodec` | `io.github.pertyjons.result.http.jackson` | `io.github.pertyjons.result.codec.jackson` | `result-codec-jackson` |

### Implementation order

1. Add `result-codec` to Gradle with an API dependency on `result`. Move the three shared types, package documentation and unit tests. Remove HTTP-specific links from shared Javadoc. Keep `result` free of codec dependencies.
2. Keep the `result-http` coordinates. Expose `result-codec` via Gradle `api` because shared types appear in public signatures. Update imports, snippets, tests and Javadoc. HTTP must still work without a JSON provider.
3. Rename `result-http-jackson` to `result-codec-jackson` in the project tree, settings and publication metadata. Expose `result-codec` and Jackson Databind as API dependencies. Keep HTTP integration tests with a test-only dependency on `result-http`. Verify the published provider works without HTTP.
4. Rename the service descriptor to `META-INF/services/io.github.pertyjons.result.codec.JsonCodec` and set its provider to `io.github.pertyjons.result.codec.jackson.JacksonCodec`. Check the generated Automatic-Module-Name values against the new package names.
5. Update README examples and add a breaking-change entry to CHANGELOG. Publish no aliases, compatibility classes, forwarding artifacts or legacy service descriptors. Leave existing releases intact.

### Consumer migration and acceptance

Replace `io.github.pertyjons:result-http-jackson` with `io.github.pertyjons:result-codec-jackson`. Applications using HTTP must declare `result-http` explicitly if they previously obtained it transitively. Align versions, update imports and JPMS requirements, then rebuild all affected consumers. Custom providers must recompile against the new interface and update their service registration. Old binaries using moved types or changed method descriptors are incompatible.

Before starting MQTT, run `RESULT_RELEASE_VERSION=0.3.0 ./gradlew clean build verifyReleaseVersions -Pversion=0.3.0` for a local release rehearsal. Inspect the generated JARs and publication metadata. Compile and run isolated consumer examples for HTTP without a provider, HTTP with Jackson discovery, an explicitly configured mapper, a custom ServiceLoader provider and standalone Jackson without HTTP. Verify generic TypeRef decoding and typed codec errors. Confirm the new artifacts contain no legacy codec classes or service entries.

## 2. Protocol scope

Target MQTT 3.1.1 (level 4) and MQTT 5.0 (level 5). Reject legacy MQTT 3.1 (level 3) and unknown versions when attaching. Revisit 3.1 only with a real deployment and a dedicated compatibility suite. MQTT-SN is out of scope.

| Contract | 3.1.1 | 5.0 |
| --- | --- | --- |
| Publish QoS 0 | Local send completion only | Same |
| Publish QoS 1 / 2 | PUBACK / PUBCOMP completes the exchange. No negative publish reason codes | Inspect PUBACK, PUBREC and PUBCOMP. A failed PUBREC ends QoS 2 early |
| One filter per subscribe | SUBACK grants QoS 0, 1 or 2, or fails with 0x80 | SUBACK grants QoS or gives a specific error |
| Unsubscribe | UNSUBACK without per-filter status | Preserve per-filter reason including successful 0x11 (no subscription existed) |
| Session configuration owned by caller | Clean Session | Clean Start and Session Expiry Interval are independent |
| Properties | Reject requested v5 options locally | Preserve ordered repeated User Properties, binary Correlation Data, Response Topic and Message Expiry when supported |
| Broker limits | No CONNACK capability properties | Respect Maximum QoS, Retain Available, wildcard and shared subscription availability and Maximum Packet Size |

Use an explicit adapter factory for each supported native client type. Start with HiveMQ async v3 and v5 and both Eclipse Paho Java async clients (v3 pinned to 3.1.1 and v5 for 5.0). Defer Vert.x. Require evidence of the protocol from the native type or the actual connection configuration. Paho v3's default can fall back to 3.1. Require an explicitly pinned configuration at connect and reconnect or refuse attachment. Never infer the protocol from the broker address.

### Connection ownership

Start with a clean connection per binding. Require Clean Session=true for 3.1.1 or Clean Start=true with Session Expiry Interval=0 for 5.0. Disable automatic reconnect, automatic resubscribe and offline buffering for this first profile. Surface unsupported configurations explicitly. Never change an existing session or silently reset it. If production requires durable sessions, complete the recovery milestone below before rollout.

Prepare a lifecycle bridge before connect. The application supplies the exact connect options, owns TLS, credentials and shutdown, and forwards callbacks through the bridge where the client has a single callback slot. The Paho v3 factory requires the pinned options and the connect token result. Treat caller-supplied settings as a documented precondition if introspection is impossible. No blind attachment to a running Paho client. Activate only after a successful CONNACK. Track connection generation and Session Present (true, false, unknown). Reject unexpected session resumption. On disconnect invalidate the binding, terminate subscriptions, fail pending work once and ignore stale callbacks. Reconnect explicitly with a fresh binding.

Allow one active binding per client. Provide idempotent detachAsync on the binding, shared by all derived configurations. Stop new work, terminate local delivery, cancel timers, clear queues, attempt bounded unsubscribe and remove bridge hooks without closing the native client. Report unresolved filters to the owner and require a clean reconnect before reuse if cleanup is uncertain.

**Durable session milestone.** Before enabling persistence or automatic reconnect, require reliable Session Present on every connection. Exclude unknown combinations. Keep registrations and unresolved cleanup across generations under broker identity and client ID. Install a bounded receiver before CONNECT for immediate queued messages. On Session Present=true restore known routes and reconcile abandoned filters before accepting replacements. On false clear obsolete cleanup and resubscribe desired filters. Report orphan messages and overflow as potential loss to the owner, never silently acknowledge and forget them. Require an application-provided registry across process restarts or refuse recovery. Test both Session Present values, immediate delivery, disconnect before SUBACK, failed cleanup, stale callbacks and native QoS retransmission after timeout.

Compute support from the protocol, adapter implementation and known broker limits. Distinguish an unavailable CONNACK from a captured packet with omitted properties. Apply standard defaults only in the latter case. Reject known unsupported options before I/O with UnsupportedFeature. Exact packet size is a native encoder check, outside common preflight. For unknown broker limits let the native client or broker decide and preserve the actual outcome. Never silently lower publish QoS or strip options. Apply Maximum QoS only to outgoing PUBLISH. Permit higher requested subscription QoS and report the grant. Require native enforcement of Receive Maximum and wire limits even if the adapter lacks CONNACK metadata. Delegate wire sizing and topic aliases to the native client. Defer shared subscriptions and advanced subscription options until contract tests exist.

## 3. Modules and boundaries

- `result-mqtt` depends on `result` and `result-codec`. Provide immutable ResultMqttClient configuration, publish and subscribe builders, topic validation, deadlines, observations, sealed MqttError and a public transport SPI under `io.github.pertyjons.result.mqtt.spi`.
- Publish the adapters separately. Each exposes `result-mqtt` and exactly one native client via Gradle `api` because its factory accepts native types. Inject client instances explicitly. Keep all vendor types out of the common API.
- Use the unpublished brokerTest source set in result-mqtt for the shared broker contract. Run controlled transport tests with the unit suite and all four adapter combinations with `check -PmqttBroker` against a disposable broker.

### Adapter dependencies

| Application dependency | Protocol | Transitive client dependency | Probe status |
| --- | --- | --- | --- |
| `result-mqtt` | Common API and SPI | None | No built-in transport |
| `result-mqtt-hivemq` | 3.1.1 and 5.0 | `com.hivemq:hivemq-mqtt-client:1.4.2` | Both tested, see QoS 2 limitation |
| `result-mqtt-paho-v3` | 3.1.1 | `org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5` | Tested |
| `result-mqtt-paho-v5` | 5.0 | `org.eclipse.paho:org.eclipse.paho.mqttv5.client:1.2.5` | Tested |

Clients remain separate JARs resolved by Gradle or Maven. Publish no bundled client classes. Verify the published POM and Gradle metadata with isolated consumers for each row and all adapters together. Assert that each Paho adapter resolves only its own client and that core, codec and HTTP artifacts resolve no MQTT libraries. Version catalog entries alone add no runtime dependencies.

Usage after successful attachment

```java
var mqtt = ResultMqttClient.create(transport);
var sent = mqtt.publish("devices/{id}/status", deviceId)
    .bytes(payload).qos(Qos.AT_LEAST_ONCE).sendAsync();
var registration = mqtt.subscribe("devices/+/status")
    .text().listenAsync(event -> event.match(this::process, this::report));
```

The public API returns asynchronous results with PublishReceipt, Subscription or UnsubscribeReceipt. The SPI handles native commands and connection lifecycle events. Subscribe accepts an incoming byte-message handler before sending SUBSCRIBE. Use immutable byte snapshots and preserve the resolved topic, delivered QoS and retain flag. Use local registration IDs only. Defer MQTT 5 wire Subscription Identifiers. Normalize native callbacks, futures and synchronous submission failures inside each adapter.

The public async terminals return CompletableFuture of Result for AsyncResult.from. Provide blocking wrappers only on application threads. Fail fast on known callback threads and document the restriction for undetectable I/O threads. Restore interruption and return Interrupted. Expected disconnects, transport failures, rejections, unsupported features and deadlines yield Err. Retain operation, packet type, raw reason code when available and native cause when present. Invalid arguments fail immediately. Unexpected exceptions complete exceptionally. Cancellation stays cancellation. Never catch JVM errors as expected failures.

### Adapter acceptance checks

- HiveMQ v5 must inspect both exceptional completion and the returned [Mqtt5PublishResult](https://github.com/hivemq/hivemq-mqtt-client/blob/master/src/main/java/com/hivemq/client/mqtt/mqtt5/message/publish/Mqtt5PublishResult.java), including getError() and the available acknowledgement subtype. Verify negative PUBREC and PUBCOMP separately. Never interpret a normally completed future alone as success.
- For [Paho MQTT 5](https://central.sonatype.com/artifact/org.eclipse.paho/org.eclipse.paho.mqttv5.client/1.2.5) inspect the packet and all token reason codes, including on normal completion. Apply the [observed outcomes](../experiments/mqtt/README.md#paho-mqtt-5) to adapter tests. A denied PUBREC may disconnect the client without returning a packet. Preserve the exception code and invalidate the binding. Only attribute rejection to an individual publish when there is sufficient evidence. Treat other submitted operations as uncertain. Test that the token failure and disconnect callback cannot complete an operation twice.
- For Paho v3 verify completion against [MqttCallback](https://eclipse.dev/paho/files/javadoc/org/eclipse/paho/client/mqttv3/MqttCallback.html). Inspect the granted QoS array even on callback success. Map 0x80 to subscription rejection. For v5 classify valid negative SUBACK and UNSUBACK codes by operation and keep their reason codes. Copy incoming data before returning from messageArrived. With automatic acknowledgements, returning after enqueue can acknowledge before application processing. Document possible loss on overflow or process exit. Never wait for broker operations or disconnect inside that callback.

## 4. Publish and completion rules

Validate MQTT UTF-8, length in encoded bytes, nonempty topic names and legal filter wildcards. Preserve empty levels and leading slashes. Reject wildcard characters in publish names and slash or wildcard injection through single-level placeholders. Preserve arbitrary bytes including zero-length retained publishes that clear retained state. Reject malformed encodings, unpaired surrogates and U+0000 in topic names and filters. Reject $share/ filters while shared subscriptions are deferred. Validate Response Topic as a publish topic name. Decode text strictly. For v5 expose incoming Payload Format Indicator and Content Type where supported. Keep outgoing properties opt-in even for text. Validate UTF-8 before allowing indicator 1.

Report the highest confirmed protocol step. A receipt never promises application processing. On v5 treat 0x10 (no matching subscribers) as accepted and preserve it even through successful QoS 2 completion if exposed. Map negative PUBACK and PUBREC to Rejected. PUBCOMP 0x92 means packet identifier not found after acceptance. Return an uncertain completion error retaining PUBREC and PUBCOMP evidence. Never suggest a safe retry. Test this separately from PUBREC 0x10 followed by successful PUBCOMP. Distinguish missing native metadata from explicit success codes. On 3.1.1 a broker may acknowledge an unauthorized publish or disconnect. Never manufacture an authorization diagnosis.

Race deadline, cancellation, disconnect and native completion through one terminal transition. Release timers and record one observation without payloads or raw topics as metric labels. Before native handoff, a winning timeout prevents submission. Report definitely unsent only on proof such as synchronous local capacity rejection. Once handoff starts, timeout, cancellation or disconnect implies uncertainty even if the native operation might still be queued. Test in-flight exhaustion and late native sends. No automatic application retries. Late completions cannot change the caller's result.

## 5. Subscription lifecycle

Return the granted QoS even when lower than requested. Separate registration failure from per-message Result events. A decoding error preserves topic context and leaves the subscription active. Route handler failures to a separate error hook. Dispatch in order per subscription on an application executor. Document native automatic acknowledgement timing. Handler success has no application-level delivery guarantee.

Return a registration handle from listenAsync with a root result future and explicit cancel operation. Only root cancellation or explicit cancellation initiates cleanup while pending. Cancelling a derived AsyncResult stage cannot guarantee upstream cancellation. After success use the Subscription to unsubscribe. Test both cancellation paths and cleanup when external completion wins.

Reserve one owner per filter per connection. For the first release reject overlapping filters on the same binding to avoid ambiguous routing. Use one registry per native client with exclusive subscription ownership. Test filter intersection level by level including empty levels, zero-level # matches and the leading $ restriction. Reject a/+ with +/b but allow # alongside $SYS/#. Handle retained or live publishes arriving before SUBACK with a bounded queue. Release them after successful registration and discard on rejection. Bound queues by count and bytes. On overflow or executor rejection fail the registration if pending, otherwise complete the termination signal with Err once. Report potential loss and initiate cleanup. Never block a network callback waiting for a handler.

Provide explicit async unsubscribe and a termination signal. On cancellation or timeout before SUBACK stop local delivery and compensate a late grant with UNSUBSCRIBE. Keep the filter reserved until cleanup is confirmed. On failed or uncertain cleanup surface the pending reconciliation to the owner. Allow explicit retry after confirmed cleanup rejection. Require a clean reconnect when the outcome remains unknown. Check generation and registration identity before cleanup to protect replacements. Test disconnect during cleanup and session resumption.

## 6. Delivery sequence and release gates

1. **Shared codec migration.** Complete section 1 and pass all consumer checks before adding MQTT modules.
2. **Feasibility spike.** Pin library versions in the Gradle catalog and a Mosquitto container image for both protocols. Run on Java 25 and record runtime warnings. Verify listener installation at client construction, Session Present, negotiated limits, Paho options snapshot and offline buffer assumptions. Record which callbacks expose protocol, packet reasons, local send completion and lifecycle events for each pair. Demonstrate a negative v5 acknowledgement, a Paho callback bridge and immediate retained delivery. Drop an unsupported pair from the release matrix if its guarantees cannot be met.
3. **Publish slice.** Add Gradle modules, fake transport, adapters and contract tests. Cover all three QoS levels, unsupported features without I/O, v5 broker limits, rejection, disconnect races, cancellation and topic edge cases. Verify interruption, blocking guards, JVM Error propagation, timer cleanup, metric privacy and exactly one observation with controlled futures. Check adapter classpath isolation and coexistence.
4. **Subscription slice.** Exercise reduced grants, denied filters, early messages, duplicate registrations, wildcard matching including system topics, unsubscribe outcomes, malformed text, slow consumers and stale callbacks. Exercise count and byte overflow before and after SUBACK, cancellation and timeout followed by grant or rejection, cleanup failure, detach and ordering on a multithreaded executor. Test clean reconnect and rejection of persistent settings until the durable session suite passes. Publish the exact client, broker and protocol matrix with limitations. Wire broker integration tests into check and require a successful check in a prior step of publish.yml before invoking publication. Use bounded waits and a scripted peer for packet sequences a real broker cannot reliably force.
5. **MQTT JSON support.** Add an API dependency on `result-codec` when exposing JsonCodec and TypeRef. Reuse the migrated interface with strict UTF-8 conversion at the MQTT boundary. Map encode and decode failures to typed errors. Verify explicit configuration and discovery with `result-codec-jackson`, a shared mapper across HTTP and MQTT, and bytes and text without any provider. Keep HTTP and Jackson out of MQTT runtime requirements.
6. **Optional MQTT 5 requests.** Require both response topic and correlation support. Establish the reply subscription before publishing, use a unique correlation key per request, bound pending entries and validate reply topic and correlation. Ignore retained, duplicate and late replies. Clean up on all terminal paths. Test pending capacity, invalid reply topics, disconnect and reply subscription failure with requests in flight. Require a separate explicit application convention for any future 3.1.1 equivalent.

## References

- [OASIS MQTT 3.1.1](https://docs.oasis-open.org/mqtt/mqtt/v3.1.1/os/mqtt-v3.1.1-os.html), sections 3.3–3.11, 4.3 and 4.7
- [OASIS MQTT 5.0](https://docs.oasis-open.org/mqtt/mqtt/v5.0/os/mqtt-v5.0-os.html), sections 3.2–3.11, 4.3, 4.7 and 4.10
- [Paho connection options and fallback](https://eclipse.dev/paho/files/javadoc/org/eclipse/paho/client/mqttv3/MqttConnectOptions.html)
- [HiveMQ Java client APIs](https://github.com/hivemq/hivemq-mqtt-client)
