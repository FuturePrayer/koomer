package cn.suhoan.koomer.handler;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.socksx.v5.Socks5CommandStatus;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static cn.suhoan.koomer.handler.Socks5CommandRequestHandler.fail;
import static cn.suhoan.koomer.handler.Socks5CommandRequestHandler.statusFor;
import static cn.suhoan.koomer.handler.Socks5CommandRequestHandler.success;

/** 一次 BIND 请求独占一个临时监听端口，所有回调都在控制连接的 EventLoop 上执行。 */
final class Socks5BindHandler {
    private final ChannelHandlerContext ctx;
    private final List<InetSocketAddress> targets;
    private Channel listener;
    private ScheduledFuture<?> timeout;
    private boolean finished;

    Socks5BindHandler(ChannelHandlerContext ctx, List<InetSocketAddress> targets) {
        this.ctx = ctx;
        this.targets = targets;
    }

    void listen() {
        if (targets.stream().anyMatch(target -> target.getAddress().isAnyLocalAddress())) {
            fail(ctx, Socks5CommandStatus.FORBIDDEN);
            return;
        }
        Channel control = ctx.channel();
        InetSocketAddress local = (InetSocketAddress) control.localAddress();
        ChannelFuture bind = new ServerBootstrap().group(control.eventLoop())
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.AUTO_READ, false)
                .childOption(ChannelOption.AUTO_READ, false)
                .childOption(ChannelOption.ALLOW_HALF_CLOSURE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel peer) {
                        accept(peer);
                    }
                }).bind(local.getAddress(), 0);
        listener = bind.channel();
        control.closeFuture().addListener(f -> stopListening());
        bind.addListener(f -> {
            if (finished) {
                return;
            }
            if (!f.isSuccess()) {
                stopListening();
                fail(ctx, statusFor(f.cause()));
                return;
            }
            // 第一次应答完成后才开始接收连接，保证两次回复的顺序。
            ctx.writeAndFlush(success((InetSocketAddress) listener.localAddress())).addListener(reply -> {
                if (!reply.isSuccess()) {
                    ctx.close();
                } else if (!finished) {
                    timeout = ctx.executor().schedule(() -> {
                        stopListening();
                        fail(ctx, Socks5CommandStatus.FAILURE);
                    }, 60, TimeUnit.SECONDS);
                    listener.config().setAutoRead(true);
                }
            });
        });
    }

    private void accept(SocketChannel peer) {
        InetSocketAddress remote = peer.remoteAddress();
        if (finished || !ctx.channel().isActive() || targets.stream().noneMatch(target ->
                target.getAddress().equals(remote.getAddress())
                        && (target.getPort() == 0 || target.getPort() == remote.getPort()))) {
            peer.close();
            return;
        }
        stopListening();
        // 第二次应答返回实际接入的远端地址，然后转为双向 TCP 中继。
        ((Socks5CommandRequestHandler) ctx.handler()).startRelay(ctx, peer, remote);
    }

    private void stopListening() {
        if (finished) {
            return;
        }
        finished = true;
        if (timeout != null) {
            timeout.cancel(false);
        }
        listener.close();
    }
}
