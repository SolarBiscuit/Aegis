package com.solarbiscuit.aegis.net.flush;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.server.level.ServerPlayer;

/**
 * Flush consolidation (the idea is Krypton's and VMP's), done with a Netty handler instead of rewriting Connection's send
 * methods (which Fabric API / Forgified Fabric API also inject into).
 * <p>
 * While a connection is "held", flushes that reach the handler are swallowed and remembered; the end of the hold flushes
 * once. Packets are still written immediately and in order, only the socket write (one syscall per flush) is batched.
 * Holds are taken around work that sends many packets to many players in one go: a level's chunk tick (block changes)
 * plus entity tracker tick, and a player's chunk loading.
 * <p>
 * <b>Threads.</b> The server thread takes and releases a hold, but every packet it sends is a task the connection's Netty
 * thread runs later. So the hold itself has to travel the same way: its begin and its end are queued as tasks around the
 * packets, and the state that swallows flushes belongs to the Netty thread alone. (Up to 0.6.1 one volatile flag was
 * shared by both threads. Releasing the hold cleared it while the held packets were still queued, and each of those then
 * flushed by itself: the batching stopped working exactly when the Netty thread was behind.) The begin is queued by the
 * first packet sent during the hold ({@link Handler#beforeSend}), so a player who was sent nothing costs no task and no
 * wake-up.
 */
public final class FlushControl {
    public static final String HANDLER_NAME = "aegis_flush";

    /**
     * While held, a flush is let through anyway once this many bytes are waiting, so a long burst (a player's whole view
     * distance of chunks) starts going out after the first few chunks instead of after the last one.
     */
    private static final int MAX_HELD_BYTES = 64 * 1024;

    /** What {@link #hold(ServerPlayer)} returns when there is nothing to release. */
    public static final Handler NOT_HELD = new Handler();

    private FlushControl() {
    }

    /** Implemented by Connection through a mixin; null on client, in-memory and not yet active connections. */
    public interface Holder {
        Handler aegis$flushHandler();
    }

    /**
     * Added at the head of every real (non in-memory) server connection, where it sees the final encoded bytes.
     */
    public static final class Handler extends ChannelOutboundHandlerAdapter {
        private static final AtomicReferenceFieldUpdater<Handler, Thread> OWNER =
                AtomicReferenceFieldUpdater.newUpdater(Handler.class, Thread.class, "owner");

        private final Runnable begin = this::begin;
        private final Runnable end = this::end;
        private volatile ChannelHandlerContext ctx;

        // The side that sends (the server thread).
        /** The thread that holds this connection, null = not held. */
        private volatile Thread owner;
        /** The begin task of the current hold is queued. Volatile only for the safety net, see onConnectionTick. */
        private volatile boolean begun;

        // The Netty thread's side.
        private boolean held;
        private boolean pending;
        private int heldBytes;
        /**
         * A write reached this handler and no flush has gone out since (written on the event loop, read by the tick).
         * Vanilla's Connection always flushes, but a mod writing to the channel without flushing used to be covered by
         * the per-tick flush this mod removes; {@link #onConnectionTick} still flushes such writes once per tick.
         */
        private volatile boolean unflushed;

        /** Takes the hold for the calling thread. False if the connection is held already (that hold covers this one). */
        public boolean hold() {
            if (this.owner != null || !OWNER.compareAndSet(this, null, Thread.currentThread())) {
                return false;
            }
            this.begun = false;
            return true;
        }

        /** Called right before a packet is queued, on whichever thread sends it. */
        public void beforeSend() {
            if (this.owner == Thread.currentThread() && !this.begun) {
                this.begun = true;
                run(this.begin);
            }
        }

        /** Ends the hold. Everything sent during it goes out in one flush, once the Netty thread has got that far. */
        public void release() {
            if (this.owner == null) {
                return;
            }
            boolean sent = this.begun;
            this.owner = null;
            if (sent) {
                run(this.end);
            }
        }

        /**
         * Safety net, called from Connection.tick (outside of any batch): ends a hold that was never released, and
         * flushes writes that were never flushed. Costs two volatile reads per connection per tick when there is nothing
         * to do.
         */
        public void onConnectionTick() {
            if (this.owner != null) {
                release();
            } else if (this.unflushed) {
                // Also ends a hold whose begin was queued by another thread while the line above released it.
                run(this.end);
            }
        }

        private void run(Runnable task) {
            ChannelHandlerContext c = this.ctx;
            if (c == null) {
                return;
            }
            try {
                c.executor().execute(task);
            } catch (RejectedExecutionException ignored) {
                // The server is shutting down and the Netty thread is gone: nothing can be sent any more.
            }
        }

        private void begin() {
            this.held = true;
        }

        private void end() {
            this.held = false;
            if (this.unflushed && !this.ctx.isRemoved()) {
                flushNow(this.ctx);
            }
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (this.held && msg instanceof ByteBuf buf) {
                this.heldBytes += buf.readableBytes();
            }
            if (!this.unflushed) {
                this.unflushed = true;
            }
            ctx.write(msg, promise);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            if (this.held && this.heldBytes < MAX_HELD_BYTES) {
                this.pending = true;
            } else {
                flushNow(ctx);
            }
        }

        private void flushNow(ChannelHandlerContext ctx) {
            this.pending = false;
            this.heldBytes = 0;
            this.unflushed = false;
            ctx.flush();
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
            if (this.pending) {
                flushNow(ctx);
            }
            super.close(ctx, promise);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            if (this.pending) {
                flushNow(ctx);
            }
        }
    }

    /** The connections held for one level tick. Reused every tick, so holding allocates nothing. Server thread only. */
    public static final class Batch {
        private Handler[] held = new Handler[16];
        private int size;

        /** Holds the connections of all {@code players}, after releasing whatever a tick that threw left behind. */
        public void hold(List<ServerPlayer> players) {
            release();
            for (int i = 0, n = players.size(); i < n; i++) {
                add(FlushControl.hold(players.get(i)));
            }
        }

        public void add(Handler handler) {
            if (handler != NOT_HELD) {
                if (this.size == this.held.length) {
                    this.held = Arrays.copyOf(this.held, this.size * 2);
                }
                this.held[this.size++] = handler;
            }
        }

        public void release() {
            for (int i = 0; i < this.size; i++) {
                this.held[i].release();
                this.held[i] = null; // do not keep a closed connection alive
            }
            this.size = 0;
        }
    }

    /** Holds one player's connection. Returns what to release, {@link #NOT_HELD} if nothing (never null). */
    public static Handler hold(ServerPlayer player) {
        if (player.connection == null || !((Object) player.connection.connection instanceof Holder holder)) {
            return NOT_HELD;
        }
        Handler handler = holder.aegis$flushHandler();
        return handler != null && handler.hold() ? handler : NOT_HELD;
    }
}
