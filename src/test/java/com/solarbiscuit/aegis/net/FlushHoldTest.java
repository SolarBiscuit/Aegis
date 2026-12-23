package com.solarbiscuit.aegis.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.solarbiscuit.aegis.net.flush.FlushControl;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.util.concurrent.SingleThreadEventExecutor;

/**
 * Flush holds with a real event loop thread, which can be kept busy: what matters is what happens while the packets of a
 * hold are still queued. The test thread plays the server thread and sends the way Connection.sendPacket does.
 */
@Timeout(20)
class FlushHoldTest {
    /** The socket: "w10" per write of 10 bytes, "F" per flush. */
    private final List<String> socket = Collections.synchronizedList(new ArrayList<>());
    private final FlushControl.Handler handler = new FlushControl.Handler();
    /** Every latch {@link #busy} made, opened again after the test: a failed assertion must not leave the thread stuck. */
    private final List<CountDownLatch> latches = new ArrayList<>();
    private DefaultEventLoopGroup group;
    private Channel channel;

    @BeforeEach
    void open() throws Exception {
        this.group = new DefaultEventLoopGroup(1);
        this.channel = new LocalChannel();
        this.channel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ByteBuf buf = (ByteBuf) msg;
                FlushHoldTest.this.socket.add("w" + buf.readableBytes());
                buf.release();
                promise.setSuccess();
            }

            @Override
            public void flush(ChannelHandlerContext ctx) {
                FlushHoldTest.this.socket.add("F");
            }
        }, this.handler);
        this.group.register(this.channel).sync();
    }

    @AfterEach
    void close() throws Exception {
        this.latches.forEach(CountDownLatch::countDown);
        this.channel.close().sync();
        this.group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    /** Blocks the Netty thread until the returned latch is counted down. */
    private CountDownLatch busy() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        this.latches.add(latch);
        this.channel.eventLoop().execute(() -> {
            started.countDown();
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        started.await();
        return latch;
    }

    private void send(int bytes) {
        this.handler.beforeSend();
        this.channel.eventLoop().execute(() -> this.channel.writeAndFlush(Unpooled.wrappedBuffer(new byte[bytes])));
    }

    private int queued() {
        return ((SingleThreadEventExecutor) this.channel.eventLoop()).pendingTasks();
    }

    private List<String> drain() throws Exception {
        this.channel.eventLoop().submit(() -> {
        }).sync();
        List<String> seen = List.copyOf(this.socket);
        this.socket.clear();
        return seen;
    }

    private static long flushes(List<String> socket) {
        return socket.stream().filter("F"::equals).count();
    }

    @Test
    void packetsStillQueuedWhenTheHoldEndsGoOutInOneFlush() throws Exception {
        // Up to 0.6.1: 101 flushes. Releasing the hold cleared a flag the queued packets had yet to look at.
        CountDownLatch netty = busy();
        assertTrue(this.handler.hold());
        for (int i = 0; i < 100; i++) {
            send(10);
        }
        this.handler.release();
        netty.countDown();
        List<String> seen = drain();
        assertEquals(101, seen.size());
        assertEquals("F", seen.get(100), "one flush, after the last packet");
        assertEquals(1, flushes(seen));
    }

    @Test
    void holdWithNothingSentQueuesNothing() throws Exception {
        // Up to 0.6.1 every release queued a flush: 20 wake-ups per second for every idle player.
        CountDownLatch netty = busy();
        int before = queued();
        for (int tick = 0; tick < 20; tick++) {
            assertTrue(this.handler.hold());
            this.handler.release();
            this.handler.onConnectionTick();
        }
        assertEquals(before, queued());
        netty.countDown();
        assertEquals(List.of(), drain());
    }

    @Test
    void onlyThePacketsOfTheHoldAreHeld() throws Exception {
        CountDownLatch netty = busy();
        send(1);
        this.handler.hold();
        send(2);
        send(3);
        this.handler.release();
        send(4);
        this.handler.hold();
        send(5);
        send(6);
        this.handler.release();
        netty.countDown();
        assertEquals(List.of("w1", "F", "w2", "w3", "F", "w4", "F", "w5", "w6", "F"), drain());
    }

    @Test
    void nestedHoldBelongsToTheOuterOne() throws Exception {
        CountDownLatch netty = busy();
        FlushControl.Batch batch = new FlushControl.Batch();
        assertTrue(this.handler.hold());
        batch.add(this.handler);
        batch.add(FlushControl.NOT_HELD);
        send(1);
        assertFalse(this.handler.hold(), "not taken again");
        send(2);
        FlushControl.NOT_HELD.release(); // what the inner caller releases
        send(3);
        batch.release();
        batch.release(); // nothing left in it
        netty.countDown();
        assertEquals(List.of("w1", "w2", "w3", "F"), drain());
    }

    @Test
    void longBurstStartsGoingOutBeforeItEnds() throws Exception {
        this.handler.hold();
        for (int i = 0; i < 5; i++) {
            send(30 * 1024);
        }
        assertEquals(1, flushes(drain()), "after 64 KiB, while still held");
        this.handler.release();
        assertEquals(List.of("F"), drain(), "the rest");
    }

    @Test
    void closingFlushesWhatIsHeld() throws Exception {
        this.handler.hold();
        send(10);
        assertEquals(List.of("w10"), drain());
        this.channel.close().sync();
        assertEquals(List.of("F"), drain());
        this.handler.release(); // the end of a hold on a closed connection does nothing
        assertEquals(List.of(), drain());
    }

    @Test
    void leakedHoldEndsOnTheNextConnectionTick() throws Exception {
        this.handler.hold();
        send(10);
        assertEquals(List.of("w10"), drain());
        this.handler.onConnectionTick();
        assertEquals(List.of("F"), drain());
        send(20);
        assertEquals(List.of("w20", "F"), drain(), "no longer held");
        assertTrue(this.handler.hold(), "and can be held again");
        this.handler.release();
    }

    @Test
    void otherThreadsAreCoveredByAHoldButNeverStartOne() throws Exception {
        this.handler.hold();
        Thread other = new Thread(() -> send(1));
        other.start();
        other.join();
        assertEquals(List.of("w1", "F"), drain(), "the hold has sent nothing yet");
        send(2);
        other = new Thread(() -> send(3));
        other.start();
        other.join();
        this.handler.release();
        assertEquals(List.of("w2", "w3", "F"), drain(), "order kept, nothing left behind");
    }

    @Test
    void beginQueuedAfterAForcedReleaseIsUndoneByTheNextTick() throws Exception {
        // The one window two threads can hit: A holds and is about to queue its begin, the tick (B) releases the hold in
        // between. The begin then has no end. Reproduced with two holders of the same handler.
        this.handler.hold();
        this.handler.beforeSend();
        this.handler.release();
        this.channel.eventLoop().submit(() -> {
            var begin = FlushControl.Handler.class.getDeclaredMethod("begin");
            begin.setAccessible(true);
            return begin.invoke(this.handler);
        }).sync();
        send(10);
        assertEquals(List.of("w10"), drain(), "stuck");
        this.handler.onConnectionTick();
        assertEquals(List.of("F"), drain());
        send(20);
        assertEquals(List.of("w20", "F"), drain());
    }

    @Test
    void tickFlushesWritesThatWereNeverFlushed() throws Exception {
        this.handler.onConnectionTick();
        assertEquals(List.of(), drain(), "nothing written, nothing to flush");
        this.channel.write(Unpooled.wrappedBuffer(new byte[100])); // a mod writing without flushing
        assertEquals(List.of("w100"), drain());
        this.handler.onConnectionTick();
        assertEquals(List.of("F"), drain());
        this.handler.onConnectionTick();
        assertEquals(List.of(), drain(), "once");
    }
}
