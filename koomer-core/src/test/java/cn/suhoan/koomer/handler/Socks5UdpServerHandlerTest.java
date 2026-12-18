package cn.suhoan.koomer.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class Socks5UdpServerHandlerTest {
    private static final InetSocketAddress CLIENT = new InetSocketAddress("127.0.0.1", 10001);
    private static final InetSocketAddress RELAY = new InetSocketAddress("127.0.0.1", 10002);
    private static final InetSocketAddress TARGET = new InetSocketAddress("127.0.0.1", 10003);

    private final EmbeddedChannel tcp = new EmbeddedChannel() {
        @Override
        protected SocketAddress remoteAddress0() {
            return new InetSocketAddress(CLIENT.getAddress(), 10000);
        }
    };
    private final ArrayDeque<Promise<InetSocketAddress>> lookups = new ArrayDeque<>();
    private final AddressResolverGroup<InetSocketAddress> resolvers = new AddressResolverGroup<>() {
        // EmbeddedEventLoop 不支持解析器组默认缓存依赖的 terminationFuture。
        @Override
        public AddressResolver<InetSocketAddress> getResolver(EventExecutor executor) {
            return newResolver(executor);
        }

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                @Override
                protected boolean doIsResolved(InetSocketAddress address) {
                    return !address.isUnresolved();
                }

                @Override
                protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> result) {
                    lookups.add(result);
                }

                @Override
                protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> result) {
                    throw new UnsupportedOperationException();
                }
            };
        }
    };
    private final EmbeddedChannel udp = new EmbeddedChannel(new Socks5UdpServerHandler(tcp, resolvers));

    @AfterEach
    void closeChannels() {
        udp.finishAndReleaseAll();
        tcp.finishAndReleaseAll();
        resolvers.close();
    }

    private static ByteBuf request(int port) {
        return Unpooled.buffer().writeInt(1).writeBytes(TARGET.getAddress().getAddress())
                .writeShort(port).writeByte(42);
    }

    private void receive(InetSocketAddress sender, ByteBuf data) {
        udp.writeInbound(new DatagramPacket(data, RELAY, sender));
    }

    private void assertForwarded(InetSocketAddress recipient) {
        DatagramPacket sent = udp.readOutbound();
        assertNotNull(sent);
        try {
            assertEquals(recipient, sent.recipient());
            assertEquals(1, sent.content().readableBytes());
            assertEquals(42, sent.content().readUnsignedByte());
        } finally {
            sent.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"00", "000000", "000000017f00000100", "00000004abcd", "00000003",
            "000000030461620035", "00000003000035", "000000ff", "000000017f00000100002a",
            "000100017f00000100352a", "000001017f00000100352a", "000081017f00000100352a"})
    void invalidFirstPacketDoesNotClaimClientOrCloseRelay(String hex) {
        ByteBuf malformed = Unpooled.wrappedBuffer(HexFormat.of().parseHex(hex));
        receive(new InetSocketAddress(CLIENT.getAddress(), 10005), malformed);
        assertEquals(0, malformed.refCnt());
        assertTrue(udp.isActive());
        assertNull(udp.readOutbound());
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
    }

    @Test
    void unknownSourcesAreIgnoredBeforeAndAfterLearningClient() {
        receive(new InetSocketAddress("127.0.0.2", 10009), request(TARGET.getPort()));
        assertNull(udp.readOutbound());
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        receive(new InetSocketAddress(CLIENT.getAddress(), 10005), request(TARGET.getPort()));
        assertNull(udp.readOutbound());
        receive(TARGET, Unpooled.buffer().writeByte(42));
        DatagramPacket response = udp.readOutbound();
        assertNotNull(response);
        ByteBuf expected = request(TARGET.getPort());
        try {
            assertEquals(CLIENT, response.recipient());
            assertEquals(expected, response.content());
        } finally {
            expected.release();
            response.release();
        }
    }

    @Test
    void closedControlConnectionStopsBothDirections() {
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        tcp.close();
        receive(CLIENT, request(TARGET.getPort()));
        receive(TARGET, Unpooled.buffer().writeByte(42));
        assertNull(udp.readOutbound());
    }

    private void requestDomain() {
        byte[] name = "echo.test".getBytes(StandardCharsets.US_ASCII);
        ByteBuf request = Unpooled.buffer().writeInt(3).writeByte(name.length).writeBytes(name)
                .writeShort(TARGET.getPort()).writeByte(42);
        receive(CLIENT, request);
        assertEquals(0, request.refCnt());
    }

    @Test
    void pendingOrFailedDnsDoesNotBlockOtherDatagrams() {
        requestDomain();
        requestDomain();
        assertNull(udp.readOutbound());
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        lookups.remove().setFailure(new UnknownHostException());
        assertNull(udp.readOutbound());
        lookups.remove().setSuccess(TARGET);
        assertForwarded(TARGET);
    }

    @Test
    void dnsResultsAfterTimeoutOrCloseAreIgnored() {
        udp.freezeTime();
        requestDomain();
        udp.advanceTimeBy(6, TimeUnit.SECONDS);
        udp.runScheduledPendingTasks();
        lookups.remove().setSuccess(TARGET);
        assertNull(udp.readOutbound());
        requestDomain();
        udp.close();
        lookups.remove().setSuccess(TARGET);
        assertNull(udp.readOutbound());
    }

    @Test
    void concurrentDnsRequestsAreBoundedAndSlotsCanBeReused() {
        for (int i = 0; i <= Socks5UdpServerHandler.MAX_PENDING_LOOKUPS; i++) {
            requestDomain();
        }
        assertEquals(Socks5UdpServerHandler.MAX_PENDING_LOOKUPS, lookups.size());
        lookups.remove().setFailure(new UnknownHostException());
        requestDomain();
        assertEquals(Socks5UdpServerHandler.MAX_PENDING_LOOKUPS, lookups.size());
    }

    @Test
    void failedWriteDoesNotAddANewTargetOrRemoveAnExistingOne() {
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        var failWrites = new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ReferenceCountUtil.release(msg);
                promise.setFailure(new IllegalStateException("模拟发送失败"));
            }
        };
        udp.pipeline().addFirst(failWrites);
        receive(CLIENT, request(TARGET.getPort()));
        receive(CLIENT, request(TARGET.getPort() + 1));
        udp.pipeline().remove(failWrites);
        receive(targetAt(1), Unpooled.buffer().writeByte(1));
        assertNull(udp.readOutbound());
        receive(TARGET, Unpooled.buffer().writeByte(2));
        assertTrue(udp.releaseOutbound());
    }

    private static InetSocketAddress targetAt(int offset) {
        return new InetSocketAddress(TARGET.getAddress(), TARGET.getPort() + offset);
    }

    @Test
    void newTargetEvictsLeastRecentlyUsedEndpoint() {
        for (int i = 0; i < Socks5UdpServerHandler.MAX_TARGETS; i++) {
            receive(CLIENT, request(targetAt(i).getPort()));
            assertForwarded(targetAt(i));
        }
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        InetSocketAddress extra = targetAt(Socks5UdpServerHandler.MAX_TARGETS);
        receive(CLIENT, request(extra.getPort()));
        assertForwarded(extra);
        receive(targetAt(1), Unpooled.buffer().writeByte(1));
        assertNull(udp.readOutbound());
        receive(TARGET, Unpooled.buffer().writeByte(2));
        assertTrue(udp.releaseOutbound());
    }

    @Test
    void oversizedResponseIsDroppedWithoutClosingRelay() {
        receive(CLIENT, request(TARGET.getPort()));
        assertForwarded(TARGET);
        receive(TARGET, Unpooled.buffer().writeZero(65507 - 10 + 1));
        assertNull(udp.readOutbound());
        assertTrue(udp.isActive());
    }
}
