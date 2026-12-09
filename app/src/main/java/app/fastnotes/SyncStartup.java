package app.fastnotes;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Принимает сигнал о запуске сопряжённого компьютера, пока процесс Android доступен. */
final class SyncStartup implements AutoCloseable {
  private static final int PORT = 47617, ID_BYTES = 32, PAYLOAD_BYTES = 10;
  private static final int PACKET_BYTES = ID_BYTES + 12 + PAYLOAD_BYTES + 16;
  private static final long WINDOW_MS = 120_000;

  private final DatagramSocket socket;
  private final String own;
  private volatile Map<String, byte[]> keys = Map.of();

  SyncStartup(String own) throws IOException {
    this.own = own;
    socket = new DatagramSocket(null);
    try {
      // Основная и отдельная сборки могут принимать один и тот же широковещательный пакет.
      socket.setReuseAddress(true);
      socket.bind(new InetSocketAddress(PORT));
    } catch (IOException | RuntimeException e) {
      socket.close();
      throw e;
    }
  }

  void updatePeers(List<SyncStore.Peer> peers) {
    Map<String, byte[]> updated = new HashMap<>();
    for (SyncStore.Peer peer : peers) updated.put(peer.device, SyncCrypto.deriveKey(peer.secret));
    keys = updated;
  }

  void listen(BiConsumer<String, String> startSync) {
    Map<String, Long> accepted = new HashMap<>();
    byte[] buf = new byte[PACKET_BYTES + 1];
    DatagramPacket packet = new DatagramPacket(buf, buf.length);
    try {
      while (!socket.isClosed()) {
        packet.setLength(buf.length);
        socket.receive(packet);
        if (!(packet.getAddress() instanceof Inet4Address) || packet.getLength() != PACKET_BYTES)
          continue;
        long now = System.currentTimeMillis();
        Request request = decode(buf, packet.getLength(), own, keys, now);
        if (request == null) continue;
        accepted.values().removeIf(ts -> ts < now - WINDOW_MS);
        if (request.timestamp <= accepted.getOrDefault(request.device, 0L)) continue;
        accepted.put(request.device, request.timestamp);
        startSync.accept(request.device, packet.getAddress().getHostAddress() + ":" + request.port);
      }
    } catch (IOException e) {
      // Обычный обмен по расписанию остаётся доступен при закрытии сокета или сбое сети.
    } finally {
      close();
    }
  }

  static Request decode(byte[] data, int length, String own, Map<String, byte[]> keys, long now) {
    if (length != PACKET_BYTES || data.length < length) return null;
    String device = new String(data, 0, ID_BYTES, StandardCharsets.US_ASCII);
    byte[] key = keys.get(device);
    if (key == null) return null;
    byte[] aad = ("startup|" + device + "|" + own).getBytes(StandardCharsets.US_ASCII);
    byte[] plain = SyncCrypto.open(key, aad, Arrays.copyOfRange(data, ID_BYTES, length));
    if (plain == null) return null;
    ByteBuffer fields = ByteBuffer.wrap(plain);
    long ts = fields.getLong();
    int port = Short.toUnsignedInt(fields.getShort());
    if (port == 0 || ts < now - WINDOW_MS || ts > now + WINDOW_MS) return null;
    return new Request(device, ts, port);
  }

  static final class Request {
    final String device;
    final long timestamp;
    final int port;

    Request(String device, long timestamp, int port) {
      this.device = device;
      this.timestamp = timestamp;
      this.port = port;
    }
  }

  boolean isClosed() {
    return socket.isClosed();
  }

  @Override
  public void close() {
    socket.close();
  }
}
