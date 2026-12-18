package cn.suhoan.koomer.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;
import io.netty.handler.codec.socksx.v5.Socks5InitialRequestDecoder;
import io.netty.handler.codec.socksx.v5.Socks5ServerEncoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static cn.suhoan.koomer.handler.Socks5CommandRequestHandler.statusFor;
import static org.junit.jupiter.api.Assertions.*;

class Socks5HandshakeTest {

    @Test
    void partialHandshakeDoesNotResetDeadline() {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.freezeTime();
            channel.pipeline().addLast(new Socks5InitialRequestDecoder(), new Socks5CommandRequestHandler());
            channel.advanceTimeBy(9, TimeUnit.SECONDS);
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{5, 1}));
            assertTrue(channel.isActive());
            channel.advanceTimeBy(2, TimeUnit.SECONDS);
            channel.runScheduledPendingTasks();
            assertFalse(channel.isOpen());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"040100", "0500", "050101"})
    void invalidOrUnsupportedGreetingIsRejected(String hex) {
        EmbeddedChannel channel = new EmbeddedChannel(Socks5ServerEncoder.DEFAULT, new Socks5InitialRequestDecoder(),
                new Socks5InitialRequestHandler(), new Socks5CommandRequestHandler());
        try {
            channel.writeInbound(Unpooled.wrappedBuffer(HexFormat.of().parseHex(hex)));
            ByteBuf reply = channel.readOutbound();
            assertNotNull(reply);
            try {
                assertEquals(0x05ff, reply.readUnsignedShort());
            } finally {
                reply.release();
            }
            assertFalse(channel.isOpen());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void mapsConnectionErrorsWithoutReportingTimeoutAsTtlExpired() {
        assertSame(Socks5CommandStatus.CONNECTION_REFUSED, statusFor(new ConnectException()));
        assertSame(Socks5CommandStatus.HOST_UNREACHABLE, statusFor(new ConnectTimeoutException()));
        assertSame(Socks5CommandStatus.HOST_UNREACHABLE, statusFor(new UnknownHostException()));
        assertSame(Socks5CommandStatus.NETWORK_UNREACHABLE, statusFor(new NoRouteToHostException()));
        assertSame(Socks5CommandStatus.FORBIDDEN, statusFor(new SecurityException()));
        assertSame(Socks5CommandStatus.FAILURE, statusFor(new IllegalStateException()));
    }
}
