# MQTT feasibility probe

This Java 25 Gradle build consumes the three MQTT adapters via a composite build. It publishes nothing.
[AdapterChecks](src/main/java/AdapterChecks.java) exercises publishing, retained subscriptions, unsubscribe and JSON with generic types on all four combinations. Both MQTT 5 runs also perform a correlated request and response. The HiveMQ 5 probe forces two broker disconnects with the same client ID and verifies subscription termination on each fresh client and bridge. The scripted Paho 5 peer checks a reduced grant, denied SUBACK and UNSUBACK, unsubscribe retry and PUBCOMP errors.

Run `bash .github/scripts/check_mqtt.sh` from the repository root on Linux with Docker, or set
`CONTAINER_RUNTIME=podman`. The script starts the pinned broker, runs `./gradlew check -PmqttBroker`
and stops the broker. Both CI workflows run this gate before building or publishing. For manual
runs with a separately managed broker, follow the steps below.

Run against a disposable loopback broker only. The probe uses fixed client IDs, overwrites retained
values under `probe/` and attempts unauthorized writes to `denied`. Stop any existing listener on
127.0.0.1:18883 or choose a free port in both the configuration and the probe.

From the repository root, start the broker in a separate terminal. The pinned Linux image is
`docker.io/library/eclipse-mosquitto:2.0.22`. The listener binds to loopback only.

```sh
cd experiments/mqtt
config=$(mktemp -d)
cp mosquitto.conf probe.acl "$config/"
chmod 755 "$config"
podman run --rm --network host --user 1883:1883 -w /probe \
  -v "$config:/probe:ro,Z" \
  --entrypoint mosquitto docker.io/library/eclipse-mosquitto:2.0.22 -c mosquitto.conf -v
```

Alternatively run `mosquitto -c mosquitto.conf -v` in this directory. Wait for successful startup,
then run `./gradlew -p experiments/mqtt run` from the repository root. Stop the broker after the run.
The ACL contains only test permissions. Mosquitto may warn about its file permissions.

## Results and adapter decisions

All four combinations passed against Mosquitto 2.0.22 and 2.1.4 with Java 25. Each run used a clean
session, published retained binary bytes at QoS 0, 1 and 2, subscribed at QoS 1, checked the retained
payload and flag, unsubscribed and disconnected. Broker logs confirmed protocol levels 4 and 5.
The retained replay verifies that callbacks are installed in time for this broker. It does not force
delivery before SUBACK. Each wait in the probe is bounded. Production adapters must use continuations.

| Client | Connection and lifecycle | Completion and subscription |
| --- | --- | --- |
| HiveMQ 1.4.2, 3.1.1 | Mqtt3Client, Session Present from CONNACK, disconnect listener installed on builder | Publish future returns the original publish. SUBACK exposes return codes. UNSUBACK completes with Void. |
| HiveMQ 1.4.2, 5.0 | Mqtt5Client, Session Present and effective CONNACK restrictions. Observed Receive Maximum 8 and Maximum Packet Size 16384 | QoS 1 PUBACK 0x10 succeeded. QoS 2 returned PUBREC success. SUBACK and UNSUBACK exposed reason codes. |
| Paho 1.2.5, 3.1.1 | Pin protocol level 4 before connect. Read Session Present from the connect token. Register one MqttCallback before connecting. | Use IMqttActionListener for operation completion, copy payloads in messageArrived and inspect getGrantedQos() on SUBACK. No per-filter unsubscribe code. |
| Paho 1.2.5, 5.0 | Clean Start, expiry 0, Session Present false. The connect token exposed Receive Maximum 8 and Maximum Packet Size 16384. | SUBACK [1], UNSUBACK [0]. Retained delivery preserved Content Type, binary Correlation Data and two values of the same User Property in order. |

For QoS 0 record local completion only. For QoS 1 and 2 both 3.1.1 clients expose operation completion
without MQTT 5 reason codes. Paho v3's connectComplete callback has no Session Present parameter.
The v3 1.2.5 source in ConnectActionListener retries level 3 when using default negotiation. Create
private pinned options on each connect. The probe uses a fresh client with buffering off by default.
An arbitrary Paho client cannot prove those settings through public getters. Require an application
bridge or control client construction. Reject unverified bindings. Automatic reconnect remains outside scope.

### Paho MQTT 5

The [Paho 5 probe](src/main/java/Paho5Probe.java) checks the token response type and reason codes.
Both Mosquitto versions produced the following outcomes with the supplied ACL.

| Operation | Paho 1.2.5 observation | Adapter decision |
| --- | --- | --- |
| QoS 0 | Token completed without a response packet | Report local completion |
| QoS 1 without subscribers | Normal completion, PUBACK [0x10] | Accept and retain the reason |
| Denied QoS 1 | Normal completion, PUBACK [0x87] | Reject even though the completion succeeded |
| QoS 2 | PUBCOMP token [0, 0] | Keep both PUBREC and PUBCOMP codes in order |
| Denied QoS 2 | PUBREC 0x87 in broker log, token exception 0x87 without a response packet, disconnect callback with the same exception code | Require QoS 2 exclusivity. Map the exclusive token failure to Rejected with the PUBREC code and preserve its cause. Invalidate the binding on disconnect. |

The expected denial logs a SEVERE message in Paho. Run it last on the broker connection.
The [loopback peer](src/main/java/PubCompProbe.java) separately returns PUBREC success followed by
PUBCOMP 0x92. The adapter translates the two codes [0, 146] into Uncertain and rejects a concurrent publish with Busy. Avoid
automatic retries. Before allowing concurrent QoS 2 publishes, test attribution when a negative
PUBREC disconnects the client with multiple operations pending.

### HiveMQ MQTT 5

HiveMQ 5 denied publishes completed exceptionally with Mqtt5PubAckException and Mqtt5PubRecException
respectively, both 0x87. Preserve the packet and reason. Check the returned error field as well.
A successful QoS 2 future lacks the PUBCOMP code. In the 1.4.2 sources, MqttOutgoingQosHandler
uses an intermediate result and MqttAckSingle waits for acknowledgement. The outgoing interceptor
observed PUBCOMP success independently. This single-flight experiment does not establish a safe
correlation mechanism for concurrent publishes. **Gate HiveMQ 5 QoS 2 publishing** until the adapter
can associate PUBCOMP with its operation and distinguish 0x92 from success. Otherwise return
UnsupportedFeature before sending. Test 0x92, concurrent completion and disconnect with a scripted
peer before enabling it. Keep the pair for QoS 0 and 1.

Java 25 warned about Netty 4.1.140.Final using sun.misc.Unsafe.allocateMemory. No JVM flags were
required. Recheck with future Netty and JDK upgrades. This probe does not cover persistent sessions,
queue overflow, server-initiated disconnects, protocol fallback on a legacy broker or TLS.
