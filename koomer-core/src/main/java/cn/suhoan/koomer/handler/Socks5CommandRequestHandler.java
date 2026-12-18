package cn.suhoan.koomer.handler;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.*;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class Socks5CommandRequestHandler extends ChannelInboundHandlerAdapter {

    private static final Logger log = LoggerFactory.getLogger(Socks5CommandRequestHandler.class);
    private static final int HANDSHAKE_SECONDS = 10;
    private static final int MAX_EARLY_DATA = 64 * 1024;
    private AddressResolverGroup<InetSocketAddress> resolvers;
    private ScheduledFuture<?> deadline;
    private ByteBuf earlyData;
    private boolean connecting;
    private boolean inputShutdown;

    public Socks5CommandRequestHandler() {
        this(null);
    }

    public Socks5CommandRequestHandler(AddressResolverGroup<InetSocketAddress> resolvers) {
        this.resolvers = resolvers;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        // 从连接建立开始计时，分段发送握手数据不会重置期限。
        deadline = ctx.executor().schedule(() -> { ctx.close(); }, HANDSHAKE_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        deadline.cancel(false);
        ReferenceCountUtil.release(earlyData);
    }

    static void enableCommands(ChannelHandlerContext ctx) {
        ctx.pipeline().addAfter(ctx.name(), "commandHeader", new CommandHeader());
        ctx.pipeline().addAfter("commandHeader", null, new Socks5CommandRequestDecoder());
    }

    // Netty 命令解码器跳过 RSV，解码失败后也不会保留原来的 ATYP。
    private static final class CommandHeader extends ByteToMessageDecoder {
        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (!in.isReadable(4)) {
                return;
            }
            int start = in.readerIndex();
            Socks5AddressType type = Socks5AddressType.valueOf(in.getByte(start + 3));
            if (in.getByte(start) != 5 || in.getByte(start + 2) != 0) {
                fail(ctx, Socks5CommandStatus.FAILURE);
            } else if (type != Socks5AddressType.IPv4 && type != Socks5AddressType.IPv6 && type != Socks5AddressType.DOMAIN) {
                fail(ctx, Socks5CommandStatus.ADDRESS_UNSUPPORTED);
            } else {
                // 移除时解码器会将尚未消费的字节交给 Netty 的命令解码器。
                ctx.pipeline().remove(this);
                return;
            }
            in.skipBytes(in.readableBytes());
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof Socks5CommandRequest request) {
            if (!request.decoderResult().isSuccess() || request.dstAddr().isBlank()) {
                fail(ctx, Socks5CommandStatus.FAILURE);
                return;
            }
            deadline.cancel(false);
            if (request.type() == Socks5CommandType.UDP_ASSOCIATE) {
                handleUdpAssociate(ctx);
            } else if (request.type() == Socks5CommandType.CONNECT || request.type() == Socks5CommandType.BIND) {
                handleTcp(ctx, request);
            } else {
                fail(ctx, Socks5CommandStatus.COMMAND_UNSUPPORTED);
            }
            return;
        }

        // CONNECT 完成前，命令和首段应用数据可能在同一次读取中到达。
        try {
            if (connecting && msg instanceof ByteBuf data) {
                int buffered = earlyData == null ? 0 : earlyData.readableBytes();
                if (data.readableBytes() > MAX_EARLY_DATA - buffered) {
                    ctx.close();
                    return;
                }
                if (earlyData == null) {
                    earlyData = ctx.alloc().buffer(data.readableBytes(), MAX_EARLY_DATA);
                }
                earlyData.writeBytes(data);
                ctx.channel().config().setAutoRead(false);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (connecting && event == ChannelInputShutdownEvent.INSTANCE) {
            inputShutdown = true;
        } else {
            super.userEventTriggered(ctx, event);
        }
    }

    private void handleTcp(ChannelHandlerContext ctx, Socks5CommandRequest request) {
        boolean bind = request.type() == Socks5CommandType.BIND;
        if (!bind && request.dstPort() == 0) {
            fail(ctx, Socks5CommandStatus.FAILURE);
            return;
        }
        if (!bind) {
            connecting = true;
            ctx.channel().config().setOption(ChannelOption.ALLOW_HALF_CLOSURE, true);
        }
        deadline = ctx.executor().schedule(() -> fail(ctx, Socks5CommandStatus.HOST_UNREACHABLE),
                10, TimeUnit.SECONDS);
        if (request.dstAddrType() != Socks5AddressType.DOMAIN) {
            InetAddress ip = InetAddress.ofLiteral(request.dstAddr());
            openTcp(ctx, bind, List.of(new InetSocketAddress(ip, request.dstPort())));
            return;
        }

        if (resolvers == null) {
            resolvers = new DnsAddressResolverGroup(NioDatagramChannel.class,
                    DnsServerAddressStreamProviders.platformDefault());
            ctx.channel().closeFuture().addListener(f -> resolvers.close());
        }
        InetSocketAddress target = InetSocketAddress.createUnresolved(request.dstAddr(), request.dstPort());
        var lookup = resolvers.getResolver(ctx.executor()).resolveAll(target);
        lookup.addListener(f -> {
            if (!ctx.channel().isActive() || deadline.isDone()) {
                return;
            }
            if (!f.isSuccess() || lookup.getNow().isEmpty()) {
                fail(ctx, Socks5CommandStatus.HOST_UNREACHABLE);
                return;
            }
            openTcp(ctx, bind, lookup.getNow());
        });
    }

    private void openTcp(ChannelHandlerContext ctx, boolean bind, List<InetSocketAddress> targets) {
        if (bind) {
            deadline.cancel(false);
            new Socks5BindHandler(ctx, targets).listen();
            return;
        }
        Channel tcp = ctx.channel();
        ChannelFuture connect = new Bootstrap().group(tcp.eventLoop())
                .channel(NioSocketChannel.class)
                .handler(new ChannelInboundHandlerAdapter())
                .option(ChannelOption.AUTO_READ, false)
                .option(ChannelOption.ALLOW_HALF_CLOSURE, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                .connect(targets.getFirst());
        Channel peer = connect.channel();
        tcp.closeFuture().addListener(f -> peer.close());
        connect.addListener(future -> {
            if (!tcp.isActive() || !deadline.cancel(false)) {
                peer.close();
            } else if (!future.isSuccess()) {
                fail(ctx, statusFor(future.cause()));
            } else {
                startRelay(ctx, peer, (InetSocketAddress) peer.localAddress());
            }
        });
    }

    static Socks5CommandStatus statusFor(Throwable cause) {
        if (cause instanceof ConnectTimeoutException || cause instanceof UnknownHostException) {
            return Socks5CommandStatus.HOST_UNREACHABLE;
        }
        if (cause instanceof NoRouteToHostException) {
            return Socks5CommandStatus.NETWORK_UNREACHABLE;
        }
        if (cause instanceof ConnectException) {
            return Socks5CommandStatus.CONNECTION_REFUSED;
        }
        if (cause instanceof SecurityException) {
            return Socks5CommandStatus.FORBIDDEN;
        }
        return Socks5CommandStatus.FAILURE;
    }

    void startRelay(ChannelHandlerContext ctx, Channel peer, InetSocketAddress bound) {
        Channel tcp = ctx.channel();
        tcp.config().setOption(ChannelOption.ALLOW_HALF_CLOSURE, true);
        tcp.config().setAutoRead(false);
        tcp.pipeline().addLast(new RelayHandler(peer));
        peer.pipeline().addLast(new RelayHandler(tcp));
        ByteBuf pending = earlyData;
        earlyData = null;
        ctx.writeAndFlush(success(bound)).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        removeSocksPipelineHandlers(ctx);
        if (pending != null) {
            tcp.pipeline().fireChannelRead(pending).fireChannelReadComplete();
        }
        if (inputShutdown) {
            tcp.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        }
        peer.config().setAutoRead(tcp.isWritable());
        tcp.config().setAutoRead(!inputShutdown && peer.isWritable());
    }

    private void handleUdpAssociate(ChannelHandlerContext ctx) {
        Channel tcp = ctx.channel();
        InetSocketAddress local = (InetSocketAddress) tcp.localAddress();
        ChannelFuture bind = new Bootstrap().group(tcp.eventLoop())
                .channel(NioDatagramChannel.class)
                // 一次 receive 必须能接收完整数据报，超出的字节无法补读。
                .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65536))
                .handler(new Socks5UdpServerHandler(tcp, resolvers))
                .bind(local.getAddress(), 0);

        Channel udp = bind.channel();
        tcp.closeFuture().addListener(f -> udp.close());
        bind.addListener(future -> {
            if (!tcp.isActive()) {
                udp.close();
            } else if (!future.isSuccess()) {
                fail(ctx, statusFor(future.cause()));
            } else {
                udp.closeFuture().addListener(f -> tcp.close());
                ctx.writeAndFlush(success((InetSocketAddress) udp.localAddress()))
                        .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                removeSocksPipelineHandlers(ctx);
            }
        });
    }

    static Socks5CommandResponse success(InetSocketAddress address) {
        Socks5AddressType type = address.getAddress() instanceof Inet6Address
                ? Socks5AddressType.IPv6 : Socks5AddressType.IPv4;
        return new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS,
                type, address.getAddress().getHostAddress(), address.getPort());
    }

    static void fail(ChannelHandlerContext ctx, Socks5CommandStatus status) {
        ctx.writeAndFlush(new DefaultSocks5CommandResponse(status, Socks5AddressType.IPv4, "0.0.0.0", 0))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void removeSocksPipelineHandlers(ChannelHandlerContext ctx) {
        ChannelPipeline pipeline = ctx.pipeline();
        pipeline.remove(Socks5ServerEncoder.class);
        pipeline.remove(Socks5CommandRequestDecoder.class);
        pipeline.remove(Socks5InitialRequestDecoder.class);
        if (pipeline.get(Socks5PasswordAuthRequestDecoder.class) != null) {
            pipeline.remove(Socks5PasswordAuthRequestDecoder.class);
        }
        pipeline.remove(this);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Socks5 command handle error", cause);
        ctx.close();
    }
}
