import io.github.pertyjons.result.mqtt.*;
import io.github.pertyjons.result.mqtt.paho.v5.Paho5Transport;
import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;

/** A loopback peer for the PUBCOMP outcome that normal Mosquitto runs do not produce. */
final class PubCompProbe {
  static void run() throws Exception {
    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(5000);
      var client =
          new MqttAsyncClient(
              "tcp://127.0.0.1:" + listener.getLocalPort(), "probe-comp", new MemoryPersistence());
      try (AutoCloseable _ = () -> client.close(true)) {
        var options = new MqttConnectionOptions();
        options.setCleanStart(true);
        var connected = Paho5Probe.connect(client, options);
        try (var peer = listener.accept()) {
          peer.setSoTimeout(5000);
          var in = new DataInputStream(peer.getInputStream());
          var out = peer.getOutputStream();
          readPacket(in, 0x10); // CONNECT
          out.write(new byte[] {0x20, 3, 0, 0, 0}); // CONNACK
          var connection = connected.get(5, java.util.concurrent.TimeUnit.SECONDS);

          var bridge = Paho5Transport.bind(new MqttTransport(), client, options, connection);
          var mqtt = ResultMqttClient.create(bridge);
          var denied = mqtt.subscribe("probe/denied").bytes().listenAsync(_ -> {});
          var deniedPacket = readPacket(in, 0x82);
          out.write(new byte[] {(byte) 0x90, 4, deniedPacket[0], deniedPacket[1], 0, (byte) 0x87});
          var denial =
              denied
                  .result()
                  .get(5, java.util.concurrent.TimeUnit.SECONDS)
                  .toOptionalError()
                  .orElseThrow();
          if (!(denial instanceof MqttError.Rejected r && r.reasonCode() == 135))
            throw new AssertionError(denial);
          var pending =
              mqtt.qos(Qos.EXACTLY_ONCE).subscribe("probe/sub").bytes().listenAsync(_ -> {});
          var sub = readPacket(in, 0x82);
          out.write(new byte[] {(byte) 0x90, 4, sub[0], sub[1], 0, 1});
          var subscription =
              pending.result().get(5, java.util.concurrent.TimeUnit.SECONDS).orElseThrow();
          if (subscription.grantedQos() != Qos.AT_LEAST_ONCE) throw new AssertionError();
          var cleanup = subscription.unsubscribeAsync();
          var unsub = readPacket(in, 0xa2);
          out.write(new byte[] {(byte) 0xb0, 4, unsub[0], unsub[1], 0, (byte) 0x87});
          var rejection =
              cleanup.get(5, java.util.concurrent.TimeUnit.SECONDS).toOptionalError().orElseThrow();
          if (!(rejection instanceof MqttError.Rejected u && u.reasonCode() == 135))
            throw new AssertionError(rejection);
          var retry = subscription.unsubscribeAsync();
          var again = readPacket(in, 0xa2);
          out.write(new byte[] {(byte) 0xb0, 4, again[0], again[1], 0, 17});
          if (retry
                  .get(5, java.util.concurrent.TimeUnit.SECONDS)
                  .orElseThrow()
                  .reasonCode()
                  .orElseThrow()
              != 17) throw new AssertionError();
          var token =
              mqtt.publish("probe/comp").bytes(new byte[] {1}).qos(Qos.EXACTLY_ONCE).sendAsync();
          var publish = readPacket(in, 0x34); // QoS 2 PUBLISH
          int id = 2 + ((publish[0] & 255) << 8) + (publish[1] & 255);
          byte high = publish[id];
          byte low = publish[id + 1];
          if (!(mqtt.publish("probe/busy").text("busy").send().toOptionalError().orElseThrow()
              instanceof MqttError.Busy)) throw new AssertionError("Expected exclusive QoS 2");
          out.write(new byte[] {0x50, 2, high, low}); // PUBREC success
          var release = readPacket(in, 0x62);
          if (!Arrays.equals(release, new byte[] {high, low})) throw new AssertionError("PUBREL");
          out.write(new byte[] {0x70, 4, high, low, (byte) 0x92, 0}); // Packet Identifier not found
          var error =
              token.get(5, java.util.concurrent.TimeUnit.SECONDS).toOptionalError().orElseThrow();
          if (!new MqttError.Uncertain(0, 0x92).equals(error)) throw new AssertionError(error);
          System.out.println("Paho 5 adapter " + error);
          bridge.detachAsync().join();
          client.disconnect().waitForCompletion(5000);
        }
      }
    }
  }

  // This fixture sends only short packets with a one-byte Remaining Length.
  private static byte[] readPacket(DataInputStream in, int header) throws Exception {
    if (in.readUnsignedByte() != header) throw new AssertionError("Expected header " + header);
    int size = in.readUnsignedByte();
    if (size >= 128) throw new AssertionError("Unexpected packet size");
    byte[] body = new byte[size];
    in.readFully(body);
    return body;
  }
}
