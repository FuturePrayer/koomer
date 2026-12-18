package cn.suhoan.koomer.handler;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DuplexChannel;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同一 EventLoop 上的两个 TCP 通道各安装一个实例，构造参数为对端通道。
 * 两端启用半关闭，安装期间暂停自动读取，由调用方在安装完成后恢复读取。
 *
 * @author wangzefeng
 * @date 2025/9/12
 */
public class RelayHandler extends ChannelDuplexHandler {

    private static final Logger log = LoggerFactory.getLogger(RelayHandler.class);

    private final Channel relayChannel;
    private boolean inputShutdown;

    public RelayHandler(Channel relayChannel) {
        this.relayChannel = relayChannel;
    }

    @Override
    public void read(ChannelHandlerContext ctx) {
        // 恢复读时对端可能已不可写，也可能已经收到本端的 FIN。
        if (inputShutdown || !relayChannel.isWritable()) {
            ctx.channel().config().setAutoRead(false);
            return;
        }
        ctx.read();
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        if (ctx.channel().isActive() && relayChannel.isActive()) {
            relayChannel.config().setAutoRead(ctx.channel().isWritable());
        }
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (inputShutdown || !relayChannel.isActive()) {
            ReferenceCountUtil.release(msg);
            closeBoth(ctx);
            return;
        }
        relayChannel.writeAndFlush(msg).addListener(write -> {
            if (!write.isSuccess()) {
                closeBoth(ctx);
            }
        });
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
        if (evt == ChannelInputShutdownEvent.INSTANCE && !inputShutdown) {
            inputShutdown = true;
            ctx.channel().config().setAutoRead(false);
            // shutdownOutput 会丢弃待写数据。用空写入等待此前排队的所有字节写完。
            relayChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(drain -> {
                if (!drain.isSuccess() || !(relayChannel instanceof DuplexChannel target)) {
                    closeBoth(ctx);
                    return;
                }
                target.shutdownOutput().addListener(shutdown -> {
                    // 仅本端输入结束时，反向仍可传输。两个输出都关闭后才能释放连接。
                    if (!shutdown.isSuccess()
                            || (ctx.channel() instanceof DuplexChannel local && local.isOutputShutdown())) {
                        closeBoth(ctx);
                    }
                });
            });
        }
        ctx.fireUserEventTriggered(evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (relayChannel.isOpen()) {
            relayChannel.close();
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Relay channel error", cause);
        closeBoth(ctx);
    }

    private void closeBoth(ChannelHandlerContext ctx) {
        ctx.close();
        relayChannel.close();
    }
}
