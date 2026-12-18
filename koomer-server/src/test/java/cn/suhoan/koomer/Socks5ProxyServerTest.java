package cn.suhoan.koomer;

import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(15)
class Socks5ProxyServerTest {

    private static final int TIMEOUT_MS = 3000;
    private static final int CONNECT = 1, UDP_ASSOCIATE = 3;
    private final EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private InetAddress loopback = InetAddress.ofLiteral("127.0.0.1");
    private final DnsAddressResolverGroup resolver = new DnsAddressResolverGroup(new DnsNameResolverBuilder()
            .datagramChannelType(NioDatagramChannel.class)
            .hostsFileEntriesResolver((host, type) -> "echo.test".equals(host) ? loopback : null));
    private boolean passwordAuth;
    private Channel server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
        resolver.close();
        var bossStopped = boss.shutdownGracefully(0, TIMEOUT_MS, TimeUnit.MILLISECONDS);
        var workerStopped = worker.shutdownGracefully(0, TIMEOUT_MS, TimeUnit.MILLISECONDS);
        assertTrue(bossStopped.awaitUninterruptibly(TIMEOUT_MS));
        assertTrue(workerStopped.awaitUninterruptibly(TIMEOUT_MS));
    }

    @Test
    void passwordAuthenticatedUdp() throws Exception {
        passwordAuth = true;
        roundTrip();
    }

    @Test
    void wrongPasswordClosesControlConnection() throws Exception {
        passwordAuth = true;
        try (var tcp = new Socket(Proxy.NO_PROXY)) {
            negotiate(tcp);
            assertNotEquals(0, authenticate(tcp, "wrong"));
            assertEquals(-1, tcp.getInputStream().read());
        }
    }

    @Test
    void ipv6UdpWhenAvailable() throws Exception {
        loopback = InetAddress.ofLiteral("::1");
        checkIpv6Support();
        roundTrip();
    }

    @Test
    void domainTargetUsesLocalResolverAndReturnsNumericAddress() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var target = udp()) {
            var session = associate(tcp, client);
            var domain = InetSocketAddress.createUnresolved("echo.test", target.getLocalPort());
            byte[] data = {1, 2, 3};
            send(client, session.relay, frame(0, 0, domain, data));
            session.reply(target, receive(target, data), new byte[]{4, 5});
        }
    }

    @Test
    void zeroAddressAssociationLearnsClientFromFirstValidPacket() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var other = udp(); var target = udp()) {
            negotiate(tcp);
            var relay = command(tcp, UDP_ASSOCIATE, new InetSocketAddress("0.0.0.0", 0));
            send(other, relay, new byte[]{0, 0});
            var session = new Association(client, relay);
            var sender = session.request(target, new byte[]{1});
            session.reply(target, sender, new byte[]{2});
            send(client, relay, new byte[]{0, 0, 0, 3, 10});
            sender = session.request(target, new byte[]{3});
            session.reply(target, sender, new byte[]{4});
        }
    }

    @Test
    void interleavedRepliesFromTwoTargets() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var first = udp(); var second = udp()) {
            var session = associate(tcp, client);
            var fromFirst = session.request(first, new byte[]{1});
            var fromSecond = session.request(second, new byte[]{2});
            // 两个请求均已到达后逆序回包，再让第二个目标追加一包。
            session.reply(second, fromSecond, new byte[]{3});
            session.reply(first, fromFirst, new byte[]{4});
            session.reply(second, fromSecond, new byte[]{5});
        }
    }

    @Test
    void sessionsSharingOneTargetAreIsolated() throws Exception {
        try (var tcp1 = new Socket(Proxy.NO_PROXY); var tcp2 = new Socket(Proxy.NO_PROXY);
             var client1 = udp(); var client2 = udp(); var target = udp()) {
            var first = associate(tcp1, client1);
            var second = associate(tcp2, client2);
            assertNotEquals(first.relay, second.relay);
            var fromFirst = first.request(target, new byte[]{1});
            var fromSecond = second.request(target, new byte[]{2});
            second.reply(target, fromSecond, new byte[]{22});
            first.reply(target, fromFirst, new byte[]{11});
        }
    }

    @Test
    void ipv4WithoutAuthPreservesDatagramBoundaries() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var target = udp()) {
            var session = associate(tcp, client);
            var random = new Random(42);
            // 请求长度包含 10 字节 IPv4 头，目标回复的 8 KiB 全部是裸数据。
            for (int size : new int[]{2047, 2048, 2049, 8192}) {
                byte[] request = new byte[size - 10];
                byte[] response = new byte[8192];
                random.nextBytes(request);
                random.nextBytes(response);
                var sender = session.request(target, request);
                session.reply(target, sender, response);
            }
        }
    }

    @Test
    void closingTcpStopsUdpAndReleasesPort() throws Exception {
        try (var client = udp(); var target = udp()) {
            Association session;
            try (var tcp = new Socket(Proxy.NO_PROXY)) {
                session = associate(tcp, client);
                var sender = session.request(target, new byte[]{1});
                session.reply(target, sender, new byte[]{2});
            }
            // 等待服务端处理 TCP 断开，确认端口已释放后再向旧地址发包。
            awaitRebind(session.relay);
            target.setSoTimeout(400);
            send(client, session.relay, frame(0, 0, local(target), new byte[]{3}));
            assertThrows(SocketTimeoutException.class, () -> receive(target, new byte[]{3}));
        }
    }

    @Test
    void connectRelaysTcpInBothDirections() throws Exception {
        try (var target = new ServerSocket(0, 1, loopback); var tcp = new Socket(Proxy.NO_PROXY)) {
            target.setSoTimeout(TIMEOUT_MS);
            negotiate(tcp);
            command(tcp, CONNECT, (InetSocketAddress) target.getLocalSocketAddress());
            try (var peer = target.accept()) {
                peer.setSoTimeout(TIMEOUT_MS);
                byte[] request = {1, 2, 3}, response = {4, 5};
                tcp.getOutputStream().write(request);
                assertArrayEquals(request, peer.getInputStream().readNBytes(request.length));
                peer.getOutputStream().write(response);
                assertArrayEquals(response, tcp.getInputStream().readNBytes(response.length));
            }
        }
    }

    private void roundTrip() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var target = udp()) {
            var session = associate(tcp, client);
            var sender = session.request(target, new byte[]{1, 2});
            session.reply(target, sender, new byte[]{3, 4});
        }
    }

    private void negotiate(Socket tcp) throws Exception {
        if (server == null) {
            server = new Socks5ProxyServer(loopback.getHostAddress(), 0, passwordAuth, "user", "pass")
                    .bind(boss, worker, resolver).sync().channel();
        }
        tcp.connect(server.localAddress(), TIMEOUT_MS);
        tcp.setSoTimeout(TIMEOUT_MS);
        byte method = (byte) (passwordAuth ? 2 : 0);
        tcp.getOutputStream().write(new byte[]{5, 1, method});
        assertArrayEquals(new byte[]{5, method}, tcp.getInputStream().readNBytes(2));
    }

    private static int authenticate(Socket tcp, String password) throws IOException {
        var out = tcp.getOutputStream();
        out.write(1);
        out.write(prefixed("user"));
        out.write(prefixed(password));
        var in = new DataInputStream(tcp.getInputStream());
        assertEquals(1, in.readUnsignedByte());
        return in.readUnsignedByte();
    }

    private Association associate(Socket tcp, DatagramSocket client) throws Exception {
        negotiate(tcp);
        if (passwordAuth) {
            assertEquals(0, authenticate(tcp, "pass"));
        }
        return new Association(client, command(tcp, UDP_ASSOCIATE, local(client)));
    }

    private InetSocketAddress command(Socket tcp, int cmd, InetSocketAddress address) throws IOException {
        tcp.getOutputStream().write(frame(5, cmd, address, new byte[0]));
        var in = new DataInputStream(tcp.getInputStream());
        assertArrayEquals(new byte[]{5, 0, 0}, in.readNBytes(3));
        assertEquals(loopback instanceof Inet6Address ? 4 : 1, in.readUnsignedByte());
        assertArrayEquals(loopback.getAddress(), in.readNBytes(loopback.getAddress().length));
        int port = in.readUnsignedShort();
        assertTrue(port > 0);
        return new InetSocketAddress(loopback, port);
    }

    // TCP 命令和未分片的 UDP 包从第 4 字节开始使用相同的地址格式。
    private static byte[] frame(int version, int cmd, InetSocketAddress address, byte[] data) {
        int type = address.isUnresolved() ? 3 : address.getAddress() instanceof Inet6Address ? 4 : 1;
        byte[] host = address.isUnresolved() ? prefixed(address.getHostString()) : address.getAddress().getAddress();
        return ByteBuffer.allocate(6 + host.length + data.length)
                .put((byte) version).put((byte) cmd).put((byte) 0).put((byte) type)
                .put(host).putShort((short) address.getPort()).put(data).array();
    }

    private static byte[] prefixed(String text) {
        byte[] bytes = text.getBytes(US_ASCII);
        return ByteBuffer.allocate(1 + bytes.length).put((byte) bytes.length).put(bytes).array();
    }

    private record Association(DatagramSocket client, InetSocketAddress relay) {
        SocketAddress request(DatagramSocket target, byte[] data) throws IOException {
            send(client, relay, frame(0, 0, local(target), data));
            return receive(target, data);
        }

        void reply(DatagramSocket target, SocketAddress sender, byte[] data) throws IOException {
            send(target, sender, data);
            assertEquals(relay, receive(client, frame(0, 0, local(target), data)));
        }
    }

    private DatagramSocket udp() throws SocketException {
        var socket = new DatagramSocket(0, loopback);
        socket.setSoTimeout(TIMEOUT_MS);
        return socket;
    }

    private static InetSocketAddress local(DatagramSocket socket) {
        return (InetSocketAddress) socket.getLocalSocketAddress();
    }

    private static void send(DatagramSocket socket, SocketAddress to, byte[] data) throws IOException {
        socket.send(new DatagramPacket(data, data.length, to));
    }

    private static SocketAddress receive(DatagramSocket socket, byte[] expected) throws IOException {
        // 多留一个字节，避免过长报文被接收缓冲区截断后误判为相等。
        var packet = new DatagramPacket(new byte[expected.length + 1], expected.length + 1);
        socket.receive(packet);
        assertEquals(expected.length, packet.getLength());
        assertArrayEquals(expected, Arrays.copyOf(packet.getData(), packet.getLength()));
        return packet.getSocketAddress();
    }

    private static void awaitRebind(InetSocketAddress address) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (true) {
            try (var ignored = new DatagramSocket(address)) {
                return;
            } catch (BindException e) {
                if (System.nanoTime() >= deadline) {
                    throw e;
                }
                Thread.sleep(10);
            }
        }
    }

    private void checkIpv6Support() {
        try (var tcp = new ServerSocket(0, 1, loopback); var udp = udp()) {
            // 只探测本机 IPv6 支持，代理自身的异常应使测试失败。
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "IPv6 回环不可用 " + e);
        }
    }
}
