package cn.suhoan.koomer;

import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(15)
class Socks5ProxyServerTest {

    private static final int TIMEOUT_MS = 3000;
    private static final int CONNECT = 1, BIND = 2, UDP_ASSOCIATE = 3;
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
    void pendingDnsDoesNotBlockAnotherConnectionOnSameWorker() throws Exception {
        try (var dns = udp(); var waiting = new Socket(Proxy.NO_PROXY);
             var localResolver = new DnsAddressResolverGroup(new DnsNameResolverBuilder()
                     .datagramChannelType(NioDatagramChannel.class)
                     .nameServerProvider(new SingletonDnsServerAddressStreamProvider(local(dns)))
                     .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                     .hostsFileEntriesResolver((host, type) -> null)
                     .optResourceEnabled(false).maxQueriesPerResolve(1))) {
            server = new Socks5ProxyServer(loopback.getHostAddress(), 0).bind(boss, worker, localResolver).sync().channel();
            negotiate(waiting);
            var target = InetSocketAddress.createUnresolved("unresolved.test.", 443);
            waiting.getOutputStream().write(frame(5, CONNECT, target, new byte[0]));
            byte[] query = new byte[512];
            var packet = new DatagramPacket(query, query.length);
            dns.receive(packet);
            // 先让同一工作线程完成另一条 TCP 连接的双向转发，再回复 NXDOMAIN。
            verifyConnect("127.0.0.1");
            query[2] = (byte) 0x81;
            query[3] = (byte) 0x83;
            dns.send(packet);
            assertReceived(waiting, new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
            assertEquals(-1, waiting.getInputStream().read());
        }
    }

    @Test
    void wildcardBindIsForbidden() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY)) {
            negotiate(tcp);
            tcp.getOutputStream().write(frame(5, BIND, new InetSocketAddress("0.0.0.0", 0), new byte[0]));
            assertReceived(tcp, new byte[]{5, 2, 0, 1, 0, 0, 0, 0, 0, 0});
            assertEquals(-1, tcp.getInputStream().read());
        }
    }

    @Test
    void passwordAuthenticatedUdp() throws Exception {
        passwordAuth = true;
        roundTrip();
    }

    @Test
    void noMatchingMethodClosesControlConnection() throws Exception {
        passwordAuth = true;
        try (var tcp = new Socket(Proxy.NO_PROXY)) {
            connectProxy(tcp);
            tcp.getOutputStream().write(new byte[]{5, 1, 0});
            assertReceived(tcp, new byte[]{5, (byte) 0xff});
            assertEquals(-1, tcp.getInputStream().read());
        }
    }

    @Test
    void wrongPasswordClosesControlConnectionWithoutForwardingPipelinedConnect() throws Exception {
        passwordAuth = true;
        try (var target = new ServerSocket(0, 1, loopback); var tcp = new Socket(Proxy.NO_PROXY)) {
            negotiate(tcp);
            var address = (InetSocketAddress) target.getLocalSocketAddress();
            tcp.getOutputStream().write(concat(credentials("wrong"), frame(5, CONNECT, address, new byte[]{1})));
            assertNotEquals(0, authStatus(tcp));
            assertEquals(-1, tcp.getInputStream().read());
            target.setSoTimeout(400);
            assertThrows(SocketTimeoutException.class, () -> target.accept().close());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authenticatedConnectPreservesEarlyPayload(boolean split) throws Exception {
        passwordAuth = true;
        try (var target = new ServerSocket(0, 1, loopback); var tcp = new Socket(Proxy.NO_PROXY)) {
            target.setSoTimeout(TIMEOUT_MS);
            connectProxy(tcp);
            byte[] greeting = {5, 1, 2}, auth = credentials("pass"), early = {9, 8, 7, 6};
            byte[] request = frame(5, CONNECT, (InetSocketAddress) target.getLocalSocketAddress(), early);
            var out = tcp.getOutputStream();
            if (split) {
                // 用前一阶段的响应隔开下一帧的两段，避免依赖 TCP 分包时机。
                tcp.setTcpNoDelay(true);
                out.write(greeting[0]);
                out.write(concat(Arrays.copyOfRange(greeting, 1, greeting.length), Arrays.copyOf(auth, 3)));
                assertReceived(tcp, new byte[]{5, 2});
                out.write(concat(Arrays.copyOfRange(auth, 3, auth.length), Arrays.copyOf(request, 5)));
                assertEquals(0, authStatus(tcp));
                out.write(request, 5, request.length - 5);
            } else {
                out.write(concat(greeting, auth, request));
                assertReceived(tcp, new byte[]{5, 2});
                assertEquals(0, authStatus(tcp));
            }
            var bound = successReply(tcp);
            try (var peer = target.accept()) {
                assertEquals(peer.getRemoteSocketAddress(), bound);
                peer.setSoTimeout(TIMEOUT_MS);
                assertReceived(peer, early);
                assertRelay(tcp, peer);
            }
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
            awaitRebind(() -> new DatagramSocket(session.relay));
            target.setSoTimeout(400);
            send(client, session.relay, frame(0, 0, local(target), new byte[]{3}));
            assertThrows(SocketTimeoutException.class, () -> receive(target, new byte[]{3}));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "echo.test", "::1"})
    void connectRelaysTcpInBothDirections(String host) throws Exception {
        verifyConnect(host);
    }

    private void verifyConnect(String host) throws Exception {
        selectLoopback(host);
        try (var target = new ServerSocket(0, 1, loopback); var tcp = new Socket(Proxy.NO_PROXY)) {
            target.setSoTimeout(TIMEOUT_MS);
            negotiate(tcp);
            var bound = command(tcp, CONNECT, destination(host, target.getLocalPort()));
            try (var peer = target.accept()) {
                assertEquals(peer.getRemoteSocketAddress(), bound);
                peer.setSoTimeout(TIMEOUT_MS);
                assertRelay(tcp, peer);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 0, 1, 5", "99, 0, 1, 7", "1, 0, 99, 8", "1, 1, 1, 1"})
    void refusedConnectAndInvalidCommandsReturnExpectedReply(int cmd, int rsv, int atyp, int rep) throws Exception {
        // 占用动态 TCP 端口但不监听，避免先释放端口再 CONNECT 的竞争。
        try (var reserved = new Socket(Proxy.NO_PROXY); var tcp = new Socket(Proxy.NO_PROXY)) {
            reserved.bind(new InetSocketAddress(loopback, 0));
            negotiate(tcp);
            byte[] request = frame(5, cmd, (InetSocketAddress) reserved.getLocalSocketAddress(), new byte[0]);
            request[2] = (byte) rsv;
            request[3] = (byte) atyp;
            tcp.getOutputStream().write(request);
            assertReceived(tcp, new byte[]{5, (byte) rep, 0, 1});
            assertEquals(6, tcp.getInputStream().readNBytes(6).length);
            assertEquals(-1, tcp.getInputStream().read());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void connectAllowsFullReplyAfterHalfClose(boolean clientFirst) throws Exception {
        try (var target = new ServerSocket(0, 1, loopback); var tcp = new Socket(Proxy.NO_PROXY)) {
            target.setSoTimeout(TIMEOUT_MS);
            negotiate(tcp);
            command(tcp, CONNECT, (InetSocketAddress) target.getLocalSocketAddress());
            try (var peer = target.accept()) {
                peer.setSoTimeout(TIMEOUT_MS);
                Socket first = clientFirst ? tcp : peer, second = clientFirst ? peer : tcp;
                sendAndHalfClose(first, second, new byte[]{1, 2, 3});
                byte[] reply = new byte[32768];
                new Random(42).nextBytes(reply);
                sendAndHalfClose(second, first, reply);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "echo.test", "::1"})
    void bindAcceptsOnePeerFromAnySourcePort(String host) throws Exception {
        selectLoopback(host);
        try (var tcp = new Socket(Proxy.NO_PROXY); var peer = new Socket(Proxy.NO_PROXY);
             var extra = new Socket(Proxy.NO_PROXY)) {
            negotiate(tcp);
            var listener = command(tcp, BIND, destination(host, 0));
            connectBoundPeer(tcp, peer, listener);
            assertThrows(ConnectException.class, () -> extra.connect(listener, TIMEOUT_MS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bindRejectsWrongPeerAndKeepsListening(boolean wrongIp) throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var peer = new Socket(Proxy.NO_PROXY);
             var wrong = new Socket(Proxy.NO_PROXY)) {
            peer.bind(new InetSocketAddress(loopback, 0));
            if (wrongIp) {
                try {
                    wrong.bind(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.2"), 0));
                } catch (BindException e) {
                    assumeTrue(false, "第二个回环地址不可用 " + e);
                }
            }
            negotiate(tcp);
            // 端口为零时仅校验 IP，非零时用相同 IP 的其他端口验证端口限制。
            var expected = new InetSocketAddress(loopback, wrongIp ? 0 : peer.getLocalPort());
            var listener = command(tcp, BIND, expected);
            wrong.connect(listener, TIMEOUT_MS);
            wrong.setSoTimeout(TIMEOUT_MS);
            try {
                assertEquals(-1, wrong.getInputStream().read());
            } catch (SocketException reset) {
                // 对端直接复位连接也表示拒绝。
            }
            connectBoundPeer(tcp, peer, listener);
        }
    }

    private void connectBoundPeer(Socket tcp, Socket peer, InetSocketAddress listener) throws IOException {
        peer.connect(listener, TIMEOUT_MS);
        peer.setSoTimeout(TIMEOUT_MS);
        assertEquals(peer.getLocalSocketAddress(), successReply(tcp));
        assertRelay(tcp, peer);
    }

    @Test
    void closingControlReleasesPendingBindListener() throws Exception {
        InetSocketAddress listener;
        try (var tcp = new Socket(Proxy.NO_PROXY)) {
            negotiate(tcp);
            listener = command(tcp, BIND, new InetSocketAddress(loopback, 0));
        }
        awaitRebind(() -> new ServerSocket(listener.getPort(), 1, listener.getAddress()));
    }

    private void selectLoopback(String host) {
        if ("::1".equals(host)) {
            loopback = InetAddress.ofLiteral(host);
            checkIpv6Support();
        }
    }

    private InetSocketAddress destination(String host, int port) {
        return "echo.test".equals(host) ? InetSocketAddress.createUnresolved(host, port)
                : new InetSocketAddress(loopback, port);
    }

    private static void sendAndHalfClose(Socket from, Socket to, byte[] bytes) throws IOException {
        from.getOutputStream().write(bytes);
        from.shutdownOutput();
        assertReceived(to, bytes);
        assertEquals(-1, to.getInputStream().read());
    }

    private static void assertRelay(Socket tcp, Socket peer) throws IOException {
        byte[] request = {1, 2, 3}, response = {4, 5};
        tcp.getOutputStream().write(request);
        assertReceived(peer, request);
        peer.getOutputStream().write(response);
        assertReceived(tcp, response);
    }

    private static void assertReceived(Socket socket, byte[] bytes) throws IOException {
        assertArrayEquals(bytes, socket.getInputStream().readNBytes(bytes.length));
    }

    private void roundTrip() throws Exception {
        try (var tcp = new Socket(Proxy.NO_PROXY); var client = udp(); var target = udp()) {
            var session = associate(tcp, client);
            var sender = session.request(target, new byte[]{1, 2});
            session.reply(target, sender, new byte[]{3, 4});
        }
    }

    private void connectProxy(Socket tcp) throws Exception {
        if (server == null) {
            server = new Socks5ProxyServer(loopback.getHostAddress(), 0, passwordAuth, "user", "pass")
                    .bind(boss, worker, resolver).sync().channel();
        }
        tcp.connect(server.localAddress(), TIMEOUT_MS);
        tcp.setSoTimeout(TIMEOUT_MS);
    }

    private void negotiate(Socket tcp) throws Exception {
        connectProxy(tcp);
        byte method = (byte) (passwordAuth ? 2 : 0);
        tcp.getOutputStream().write(new byte[]{5, 1, method});
        assertReceived(tcp, new byte[]{5, method});
    }

    private static byte[] concat(byte[]... parts) {
        var bytes = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            bytes.writeBytes(part);
        }
        return bytes.toByteArray();
    }

    private static byte[] credentials(String password) {
        return concat(new byte[]{1}, prefixed("user"), prefixed(password));
    }

    private static int authStatus(Socket tcp) throws IOException {
        var in = new DataInputStream(tcp.getInputStream());
        assertEquals(1, in.readUnsignedByte());
        return in.readUnsignedByte();
    }

    private Association associate(Socket tcp, DatagramSocket client) throws Exception {
        negotiate(tcp);
        if (passwordAuth) {
            tcp.getOutputStream().write(credentials("pass"));
            assertEquals(0, authStatus(tcp));
        }
        return new Association(client, command(tcp, UDP_ASSOCIATE, local(client)));
    }

    private InetSocketAddress command(Socket tcp, int cmd, InetSocketAddress address) throws IOException {
        tcp.getOutputStream().write(frame(5, cmd, address, new byte[0]));
        return successReply(tcp);
    }

    private InetSocketAddress successReply(Socket tcp) throws IOException {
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

    private static void awaitRebind(Callable<? extends AutoCloseable> bind) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (true) {
            try (var ignored = bind.call()) {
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
