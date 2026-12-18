package cn.suhoan.koomer.handler;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.socksx.v5.*;
import io.netty.resolver.AddressResolverGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetSocketAddress;

/**
 * @author wangzefeng
 * @date 2025/9/12
 */
public class Socks5CommandRequestHandler extends SimpleChannelInboundHandler<Socks5CommandRequest> {

    private static final Logger log = LoggerFactory.getLogger(Socks5CommandRequestHandler.class);
    private final AddressResolverGroup<InetSocketAddress> resolvers;

    public Socks5CommandRequestHandler() {
        this(null);
    }

    public Socks5CommandRequestHandler(AddressResolverGroup<InetSocketAddress> resolvers) {
        this.resolvers = resolvers;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Socks5CommandRequest request) {
        if (request.type() == Socks5CommandType.CONNECT) {
            handleConnect(ctx, request);
        } else if (request.type() == Socks5CommandType.UDP_ASSOCIATE) {
            handleUdpAssociate(ctx, request);
        } else {
            // 不支持其他命令
            sendErrorResponse(ctx, request, Socks5CommandStatus.COMMAND_UNSUPPORTED);
        }
    }

    private void handleConnect(ChannelHandlerContext ctx, Socks5CommandRequest request) {
        // 解析目标地址
        String dstAddr = request.dstAddr();
        int dstPort = request.dstPort();
        log.info("Connect to {}:{}", dstAddr, dstPort);

        // 创建Bootstrap连接目标服务器
        Bootstrap b = new Bootstrap();
        b.group(ctx.channel().eventLoop())
                .channel(ctx.channel().getClass())
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new RelayHandler(ctx.channel()));
                    }
                })
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000);

        b.connect(dstAddr, dstPort).addListener((ChannelFuture future) -> {
            if (future.isSuccess()) {
                // 连接成功
                Channel outboundChannel = future.channel();
                Channel inboundChannel = ctx.channel();

                // 发送成功响应
                ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS,
                                request.dstAddrType(), request.dstAddr(), request.dstPort()))
                        .addListener((ChannelFutureListener) f -> {
                            if (!f.isSuccess()) {
                                // 响应发送失败
                                outboundChannel.close();
                                ctx.close();
                            }
                        });

                // 设置转发
                inboundChannel.pipeline().addLast(new RelayHandler(outboundChannel));
            } else {
                // 连接失败
                ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.FAILURE,
                                request.dstAddrType(), request.dstAddr(), request.dstPort()))
                        .addListener(ChannelFutureListener.CLOSE);
            }
        });
    }

    private void handleUdpAssociate(ChannelHandlerContext ctx, Socks5CommandRequest request) {
        Channel tcp = ctx.channel();
        InetSocketAddress local = (InetSocketAddress) tcp.localAddress();
        ChannelFuture bind = new Bootstrap().group(tcp.eventLoop())
                .channel(NioDatagramChannel.class)
                // 一次 receive 必须能接收完整数据报，超出的字节无法补读。
                .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(65536))
                .handler(new Socks5UdpServerHandler(tcp, resolvers))
                .bind(local.getAddress(), 0);

        // 握手后命令处理器会被移除，直接监听通道关闭，覆盖绑定过程中的断开。
        Channel udp = bind.channel();
        tcp.closeFuture().addListener(f -> udp.close());
        bind.addListener(future -> {
            if (!tcp.isActive()) {
                udp.close();
                return;
            }
            if (!future.isSuccess()) {
                sendErrorResponse(ctx, request, Socks5CommandStatus.FAILURE);
                return;
            }

            udp.closeFuture().addListener(f -> tcp.close());
            InetSocketAddress bound = (InetSocketAddress) udp.localAddress();
            log.info("UDP server started at {}, bind with client {}", bound, tcp.remoteAddress());
            Socks5AddressType type = bound.getAddress() instanceof Inet6Address
                    ? Socks5AddressType.IPv6 : Socks5AddressType.IPv4;
            ctx.writeAndFlush(new DefaultSocks5CommandResponse(Socks5CommandStatus.SUCCESS,
                            type, bound.getAddress().getHostAddress(), bound.getPort()))
                    .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            removeSocksPipelineHandlers(ctx);
        });
    }

    private void sendErrorResponse(ChannelHandlerContext ctx, Socks5CommandRequest request, Socks5CommandStatus status) {
        Socks5CommandResponse response = new DefaultSocks5CommandResponse(
                status,
                request.dstAddrType(),
                request.dstAddr(),
                request.dstPort()
        );
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * 移除TCP管道中的SOCKS5相关处理器。
     * UDP ASSOCIATE完成后，TCP连接仅用于保活信号，不再需要SOCKS5协议处理。
     */
    private void removeSocksPipelineHandlers(ChannelHandlerContext ctx) {
        ChannelPipeline pipeline = ctx.pipeline();
        removePipelineHandler(pipeline, Socks5ServerEncoder.class);
        removePipelineHandler(pipeline, Socks5CommandRequestDecoder.class);
        removePipelineHandler(pipeline, Socks5InitialRequestDecoder.class);
        removePipelineHandler(pipeline, Socks5PasswordAuthRequestDecoder.class);
        removePipelineHandler(pipeline, Socks5CommandRequestHandler.class);
    }

    private void removePipelineHandler(ChannelPipeline pipeline, Class<? extends ChannelHandler> handlerType) {
        if (pipeline.get(handlerType) != null) {
            pipeline.remove(handlerType);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        log.error("Socks5 command handle error", cause);
        ctx.close();
    }
}