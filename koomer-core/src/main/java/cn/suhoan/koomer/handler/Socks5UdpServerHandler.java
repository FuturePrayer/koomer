package cn.suhoan.koomer.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.socksx.v5.Socks5AddressType;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import io.netty.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * @author wangzefeng
 * @date 2025/9/12
 */
public class Socks5UdpServerHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final Logger log = LoggerFactory.getLogger(Socks5UdpServerHandler.class);
    static final int MAX_TARGETS = 1024;
    static final int MAX_PENDING_LOOKUPS = 64;

    // 每个关联只有一个客户端，收发和解析回调都在同一 EventLoop 上执行。
    private final Channel clientChannel;
    private final LinkedHashSet<InetSocketAddress> targets = new LinkedHashSet<>();
    private record PendingDatagram(ByteBuf payload, ScheduledFuture<?> timeout) {
        void release() {
            timeout.cancel(false);
            payload.release();
        }
    }

    private final Map<Future<InetSocketAddress>, PendingDatagram> pending = new HashMap<>();
    private AddressResolverGroup<InetSocketAddress> resolvers;
    private InetSocketAddress clientUdpAddress;

    public Socks5UdpServerHandler(Channel clientChannel) {
        this(clientChannel, null);
    }

    public Socks5UdpServerHandler(Channel clientChannel, AddressResolverGroup<InetSocketAddress> resolvers) {
        this.clientChannel = clientChannel;
        this.resolvers = resolvers;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) throws UnknownHostException {
        if (!clientChannel.isActive()) {
            return;
        }
        InetSocketAddress sender = packet.sender();
        if (clientUdpAddress == null) {
            InetSocketAddress peer = (InetSocketAddress) clientChannel.remoteAddress();
            if (peer == null || !peer.getAddress().equals(sender.getAddress())) {
                return;
            }
        } else if (!clientUdpAddress.equals(sender)) {
            if (targets.contains(sender)) {
                handleTargetResponse(ctx, packet);
            }
            return;
        }

        ByteBuf data = packet.content();
        InetSocketAddress target = readTarget(data);
        if (target == null) {
            return;
        }
        // 只有完整合法的首包才能确定客户端的 UDP 源端口。
        clientUdpAddress = sender;
        if (target.isUnresolved()) {
            resolveAndForward(ctx, target, data);
        } else {
            forward(ctx, target, data.retainedSlice());
        }
    }

    private static InetSocketAddress readTarget(ByteBuf buf) throws UnknownHostException {
        // 不支持 SOCKS5 分片。丢弃非法数据报，保持关联可用。
        if (!buf.isReadable(4) || buf.readUnsignedShort() != 0 || buf.readByte() != 0) {
            return null;
        }
        byte type = buf.readByte();
        if (type == Socks5AddressType.DOMAIN.byteValue()) {
            if (!buf.isReadable()) {
                return null;
            }
            int length = buf.readUnsignedByte();
            if (length == 0 || !buf.isReadable(length + 2)) {
                return null;
            }
            String host = buf.readCharSequence(length, StandardCharsets.US_ASCII).toString();
            int port = buf.readUnsignedShort();
            return port == 0 || host.isBlank() ? null : InetSocketAddress.createUnresolved(host, port);
        }

        int length;
        if (type == Socks5AddressType.IPv4.byteValue()) {
            length = 4;
        } else if (type == Socks5AddressType.IPv6.byteValue()) {
            length = 16;
        } else {
            return null;
        }
        if (!buf.isReadable(length + 2)) {
            return null;
        }
        byte[] address = new byte[length];
        buf.readBytes(address);
        int port = buf.readUnsignedShort();
        return port == 0 ? null : new InetSocketAddress(InetAddress.getByAddress(address), port);
    }

    private void resolveAndForward(ChannelHandlerContext ctx, InetSocketAddress target, ByteBuf data) {
        if (pending.size() >= MAX_PENDING_LOOKUPS) {
            return;
        }
        if (resolvers == null) {
            // 独立使用处理器时按需创建，服务器传入的共享解析器由服务器关闭。
            resolvers = new DnsAddressResolverGroup(NioDatagramChannel.class,
                    DnsServerAddressStreamProviders.platformDefault());
            ctx.channel().closeFuture().addListener(f -> resolvers.close());
        }
        Future<InetSocketAddress> lookup = resolvers.getResolver(ctx.executor()).resolve(target);
        if (lookup.isDone()) {
            if (lookup.isSuccess()) {
                forward(ctx, lookup.getNow(), data.retainedSlice());
            }
            return;
        }

        // 限制单个包等待 DNS 的总时间，不取消同一域名的共享查询。
        ScheduledFuture<?> timeout = ctx.executor().schedule(() -> {
            PendingDatagram expired = pending.remove(lookup);
            if (expired != null) {
                expired.payload().release();
            }
        }, 5, TimeUnit.SECONDS);
        pending.put(lookup, new PendingDatagram(data.copy(), timeout));
        lookup.addListener(f -> {
            PendingDatagram packet = pending.remove(lookup);
            if (packet == null) {
                return;
            }
            if (!f.isSuccess() || !clientChannel.isActive() || !ctx.channel().isActive()) {
                packet.release();
                return;
            }
            packet.timeout().cancel(false);
            forward(ctx, lookup.getNow(), packet.payload());
        });
    }

    private void forward(ChannelHandlerContext ctx, InetSocketAddress target, ByteBuf payload) {
        ctx.writeAndFlush(new DatagramPacket(payload, target)).addListener(f -> {
            if (f.isSuccess() && ctx.channel().isActive()) {
                targets.addLast(target);
                if (targets.size() > MAX_TARGETS) {
                    targets.removeFirst();
                }
            }
        });
    }

    private void handleTargetResponse(ChannelHandlerContext ctx, DatagramPacket packet) {
        InetSocketAddress sender = packet.sender();
        byte[] address = sender.getAddress().getAddress();
        int size = 6 + address.length + packet.content().readableBytes();
        int maxPayload = clientUdpAddress.getAddress() instanceof Inet6Address ? 65527 : 65507;
        if (size > maxPayload) {
            return;
        }

        ByteBuf response = ctx.alloc().buffer(size);
        try {
            response.writeMedium(0); // RSV 和 FRAG
            response.writeByte(address.length == 4 ? Socks5AddressType.IPv4.byteValue() : Socks5AddressType.IPv6.byteValue());
            response.writeBytes(address);
            response.writeShort(sender.getPort());
            response.writeBytes(packet.content());
        } catch (Throwable cause) {
            response.release();
            throw cause;
        }
        ctx.writeAndFlush(new DatagramPacket(response, clientUdpAddress));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        pending.values().forEach(PendingDatagram::release);
        pending.clear();
        targets.clear();
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Udp server error", cause);
        ctx.close();
    }
}
