package cn.suhoan.koomer.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DuplexChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class RelayHandlerTest {
    private final TestChannel client = new TestChannel();
    private final TestChannel server = new TestChannel();

    @BeforeEach
    void installRelay() {
        client.config().setAutoRead(false);
        server.config().setAutoRead(false);
        client.pipeline().addLast(new RelayHandler(server));
        server.pipeline().addLast(new RelayHandler(client));
        assertFalse(client.config().isAutoRead());
        assertFalse(server.config().isAutoRead());
        client.config().setAutoRead(true);
        server.config().setAutoRead(true);
    }

    @AfterEach
    void closeChannels() {
        client.finishAndReleaseAll();
        server.finishAndReleaseAll();
    }

    @Test
    void slowDestinationPausesOnlyItsSourceUntilWritesDrain() {
        server.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
        server.holdWrites = true;
        ByteBuf request = Unpooled.buffer().writeInt(42);
        client.writeInbound(request);
        assertFalse(server.isWritable());
        assertFalse(client.config().isAutoRead());
        assertTrue(server.config().isAutoRead());

        client.config().setAutoRead(true);
        assertFalse(client.config().isAutoRead());
        server.holdWrites = false;
        server.flush();
        assertTrue(client.config().isAutoRead());
        assertSame(request, server.outboundMessages().peek());
    }

    @Test
    void failedWriteClosesBothAndReleasesQueuedBuffers() {
        server.holdWrites = true;
        ByteBuf first = Unpooled.buffer().writeByte(1);
        ByteBuf second = Unpooled.buffer().writeByte(2);
        client.writeInbound(first, second);
        server.unsafe().outboundBuffer().remove(new IOException("write failed"));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());
        assertEquals(0, first.refCnt());
        assertEquals(0, second.refCnt());
    }

    @Test
    void halfCloseDrainsBothDirectionsBeforeClosing() {
        server.holdWrites = true;
        ByteBuf request = Unpooled.buffer().writeInt(42);
        client.writeInbound(request);
        client.shutdownInput();
        assertNull(server.outputShutdown);
        assertFalse(client.config().isAutoRead());

        ByteBuf response = Unpooled.buffer().writeInt(43);
        server.writeInbound(response);
        assertSame(response, client.outboundMessages().peek());
        server.shutdownInput();
        client.outputShutdown.setSuccess();
        assertTrue(client.isActive());
        assertTrue(server.isActive());

        server.holdWrites = false;
        server.flush();
        assertSame(request, server.outboundMessages().peek());
        assertTrue(client.isActive());
        assertTrue(server.isActive());
        server.outputShutdown.setSuccess();
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());
    }

    @Test
    void completedHalfCloseKeepsReverseTrafficAndDoesNotRestartClosedInput() {
        client.shutdownInput();
        ChannelPromise fin = server.outputShutdown;
        fin.setSuccess();
        client.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        assertSame(fin, server.outputShutdown);
        server.pipeline().fireChannelWritabilityChanged();
        assertFalse(client.config().isAutoRead());
        assertTrue(server.config().isAutoRead());
        ByteBuf response = Unpooled.buffer().writeByte(7);
        server.writeInbound(response);
        assertSame(response, client.outboundMessages().peek());
    }

    @Test
    void failedShutdownClosesBoth() {
        client.shutdownInput();
        server.outputShutdown.setFailure(new IOException("shutdown failed"));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());
    }

    @Test
    void exceptionDuringDrainClosesBothAndReleasesPendingData() {
        server.holdWrites = true;
        ByteBuf data = Unpooled.buffer().writeByte(1);
        client.writeInbound(data);
        client.shutdownInput();
        client.pipeline().fireExceptionCaught(new IOException("connection reset"));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());
        assertEquals(0, data.refCnt());
        assertNull(server.outputShutdown);
    }

    @Test
    void inactiveDestinationReleasesUnforwardedMessage() {
        server.pipeline().remove(RelayHandler.class);
        server.close();
        ByteBuf data = Unpooled.buffer().writeByte(1);
        client.writeInbound(data);
        assertEquals(0, data.refCnt());
        assertFalse(client.isOpen());
    }

    // 保留 EmbeddedChannel 的真实写队列，分别控制写入和 shutdownOutput 的完成时机。
    private static final class TestChannel extends EmbeddedChannel implements DuplexChannel {
        private boolean holdWrites;
        private boolean inputShutdown;
        private ChannelPromise outputShutdown;

        @Override
        protected void doWrite(ChannelOutboundBuffer in) throws Exception {
            if (!holdWrites) {
                super.doWrite(in);
            }
        }

        @Override
        public boolean isInputShutdown() {
            return inputShutdown;
        }

        @Override
        public ChannelFuture shutdownInput() {
            return shutdownInput(newPromise());
        }

        @Override
        public ChannelFuture shutdownInput(ChannelPromise promise) {
            inputShutdown = true;
            pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
            return promise.setSuccess();
        }

        @Override
        public boolean isOutputShutdown() {
            return outputShutdown != null && outputShutdown.isSuccess();
        }

        @Override
        public ChannelFuture shutdownOutput() {
            return shutdownOutput(newPromise());
        }

        @Override
        public ChannelFuture shutdownOutput(ChannelPromise promise) {
            outputShutdown = promise;
            return promise;
        }

        @Override
        public boolean isShutdown() {
            return isInputShutdown() && isOutputShutdown();
        }

        @Override
        public ChannelFuture shutdown() {
            return shutdown(newPromise());
        }

        @Override
        public ChannelFuture shutdown(ChannelPromise promise) {
            shutdownInput();
            return shutdownOutput(promise);
        }
    }
}
