/*
 * Copyright 2026 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package org.jboss.netty.handler.ssl;

import org.jboss.netty.buffer.ChannelBuffer;
import org.jboss.netty.buffer.ChannelBuffers;
import org.jboss.netty.channel.AbstractChannel;
import org.jboss.netty.channel.AbstractChannelSink;
import org.jboss.netty.channel.ChannelConfig;
import org.jboss.netty.channel.ChannelEvent;
import org.jboss.netty.channel.ChannelHandlerContext;
import org.jboss.netty.channel.ChannelPipeline;
import org.jboss.netty.channel.ChannelState;
import org.jboss.netty.channel.ChannelStateEvent;
import org.jboss.netty.channel.Channels;
import org.jboss.netty.channel.DefaultChannelConfig;
import org.jboss.netty.channel.ExceptionEvent;
import org.jboss.netty.channel.MessageEvent;
import org.jboss.netty.channel.SimpleChannelDownstreamHandler;
import org.jboss.netty.channel.SimpleChannelUpstreamHandler;
import org.jboss.netty.channel.socket.nio.NioChannelConfig;
import org.junit.Test;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Verifies that {@link SslHandler} bounds the TLS control output (for example the reply to a renegotiation or a
 * TLS 1.3 KeyUpdate request) that is pending in the transport, as the remote peer decides how much of it we have to
 * produce.
 */
public class SslHandlerControlOutputTest {

    private static final int APPLICATION_DATA = 23;
    private static final int REQUEST_LENGTH = 21;
    private static final int REPLY_LENGTH = 22;

    @Test(timeout = 30000)
    public void testConnectionIsClosedWhileControlOutputIsPending() throws Exception {
        Peer peer = new Peer();
        peer.writes.hold = true;
        int sent = 0;
        // The peer keeps asking for a reply and never reads any of them.
        while (peer.channel.isOpen() && sent < 100000) {
            peer.receive(peer.newRequests(1));
            if (peer.channel.isOpen()) {
                sent++;
            }
        }
        // A peer that reads what we send can't have more than the high water mark pending, so there must be
        // plenty of room for requests, but not for an unbounded number of them.
        assertTrue(String.valueOf(sent), sent > 100 && sent < 2000);
        assertTrue(String.valueOf(peer.failure), peer.failure instanceof SSLException);
        assertFalse(peer.channel.isOpen());
        // The last request was not processed, as we noticed that we have to close when we got it.
        assertEquals(sent, peer.writes.replies);
        // We must not keep the buffer for a whole record allocated for each of the replies.
        assertEquals(REPLY_LENGTH, peer.writes.maxCapacity);
        // No alert is written as the peer does not read what we write.
        assertEquals(0, peer.writes.otherWrites);
    }

    @Test(timeout = 30000)
    public void testManyRequestsInOneReadCloseTheConnection() throws Exception {
        Peer peer = new Peer();
        peer.writes.hold = true;
        peer.receive(peer.newRequests(5000));
        assertTrue(String.valueOf(peer.failure), peer.failure instanceof SSLException);
        // Only a part of the requests were processed.
        assertTrue(String.valueOf(peer.writes.replies), peer.writes.replies > 100 && peer.writes.replies < 2000);
        assertFalse(peer.channel.isOpen());
    }

    @Test(timeout = 30000)
    public void testPendingControlOutputDoesNotRetainWholeRecordBuffers() throws Exception {
        Peer peer = new Peer();
        peer.writes.hold = true;
        // Far less than what makes us close, so only the size of what is retained for each reply matters.
        peer.receive(peer.newRequests(10));
        assertEquals(10, peer.writes.replies);
        assertEquals(REPLY_LENGTH, peer.writes.maxCapacity);
        assertTrue(peer.channel.isOpen());
    }

    @Test(timeout = 30000)
    public void testWrittenControlOutputIsNotCountedAnymore() throws Exception {
        Peer peer = new Peer();
        // Each of the rounds is less than what we accept, but all of them together are not.
        for (int round = 0; round < 10; round++) {
            peer.writes.hold = true;
            for (int i = 0; i < 200; i++) {
                peer.receive(peer.newRequests(1));
            }
            // The peer starts to read again, which completes all the writes.
            peer.writes.release();
        }
        assertEquals(2000, peer.writes.replies);
        assertTrue(peer.channel.isOpen());
        assertNull(peer.failure);
    }

    @Test(timeout = 30000)
    public void testManyRequestsInOneReadWhileWritingIsFine() throws Exception {
        Peer peer = new Peer();
        // The transport writes everything at once.
        peer.receive(peer.newRequests(5000));
        assertEquals(5000, peer.writes.replies);
        assertTrue(peer.channel.isOpen());
        assertNull(peer.failure);
    }

    @Test(timeout = 30000)
    public void testManyRequestsWhileWritingIsFine() throws Exception {
        Peer peer = new Peer();
        for (int i = 0; i < 10000; i++) {
            peer.receive(peer.newRequests(1));
        }
        assertEquals(10000, peer.writes.replies);
        assertTrue(peer.channel.isOpen());
        assertNull(peer.failure);
    }

    @Test(timeout = 30000)
    public void testWritesCompletedAfterTheReadDoNotCloseTheConnection() throws Exception {
        Peer peer = new Peer();
        // The transport only completes the writes once we are done with the read (for example as they are
        // written asynchronously), so more than the limit is pending while we read, but the peer reads everything.
        for (int round = 0; round < 5; round++) {
            peer.writes.hold = true;
            peer.receive(peer.newRequests(400));
            peer.writes.release();
        }
        assertEquals(2000, peer.writes.replies);
        assertTrue(peer.channel.isOpen());
        assertNull(peer.failure);
    }

    @Test(timeout = 30000)
    public void testLowHighWaterMarkDoesNotCloseTheConnection() throws Exception {
        Peer peer = new Peer();
        peer.channel.config.setWriteBufferLowWaterMark(1);
        peer.channel.config.setWriteBufferHighWaterMark(2);
        peer.writes.hold = true;
        // The write buffer high water mark is way lower than what a peer that reads may have pending.
        peer.receive(peer.newRequests(50));
        assertEquals(50, peer.writes.replies);
        assertTrue(peer.channel.isOpen());
        assertNull(peer.failure);
    }

    @Test(timeout = 30000)
    public void testHugeHighWaterMarkStillCloseTheConnection() throws Exception {
        Peer peer = new Peer();
        peer.channel.config.setWriteBufferHighWaterMark(Integer.MAX_VALUE);
        peer.writes.hold = true;
        peer.engine.repliesPerRequest = 200000;
        peer.receive(peer.newRequests(1));
        assertTrue(String.valueOf(peer.failure), peer.failure instanceof SSLException);
        assertTrue(String.valueOf(peer.writes.replies), peer.writes.replies > 1000 && peer.writes.replies < 100000);
        assertFalse(peer.channel.isOpen());
    }

    @Test(timeout = 30000)
    public void testManyRepliesToOneRecordCloseTheConnection() throws Exception {
        Peer peer = new Peer();
        peer.writes.hold = true;
        // The engine answers a single record with many replies, and we are not asked for anything else.
        peer.engine.repliesPerRequest = 5000;
        peer.receive(peer.newRequests(1));
        assertTrue(String.valueOf(peer.failure), peer.failure instanceof SSLException);
        assertTrue(String.valueOf(peer.writes.replies), peer.writes.replies > 100 && peer.writes.replies < 2000);
        assertFalse(peer.channel.isOpen());
    }

    private static final class Peer extends SimpleChannelUpstreamHandler {
        final WriteHoldingHandler writes = new WriteHoldingHandler();
        final KeyUpdateSimulatingEngine engine = new KeyUpdateSimulatingEngine();
        final TestChannel channel;
        volatile Throwable failure;

        Peer() {
            ChannelPipeline pipeline = Channels.pipeline();
            pipeline.addLast("writes", writes);
            pipeline.addLast("ssl", new SslHandler(engine));
            pipeline.addLast("peer", this);
            channel = new TestChannel(pipeline);

            // The first record completes the handshake.
            receive(newRequests(1));
            assertTrue(engine.handshakeDone);
            // From now on the engine behaves like it receives a KeyUpdate for every record. The first one starts a
            // renegotiation in SslHandler, which stays in progress as the simulated engine never finishes it.
            engine.simulate = true;
            writes.simulating = true;
            receive(newRequests(1));
            assertEquals(1, writes.replies);
            writes.replies = 0;
            assertNull(failure);
            assertTrue(channel.isOpen());
        }

        void receive(ChannelBuffer buf) {
            Channels.fireMessageReceived(channel, buf);
        }

        /**
         * Records that make the engine ask for a wrap.
         */
        ChannelBuffer newRequests(int count) {
            ChannelBuffer buf = ChannelBuffers.buffer((5 + REQUEST_LENGTH) * count);
            for (int i = 0; i < count; i++) {
                buf.writeByte(APPLICATION_DATA);
                buf.writeShort(0x0303);
                buf.writeShort(REQUEST_LENGTH);
                buf.writeZero(REQUEST_LENGTH);
            }
            return buf;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, ExceptionEvent e) {
            if (failure == null) {
                failure = e.getCause();
            }
        }
    }

    /**
     * Holds back all writes while {@link #hold} is set, like a transport that does not write anything, which keeps
     * the futures of the writes incomplete.
     */
    private static final class WriteHoldingHandler extends SimpleChannelDownstreamHandler {
        private ChannelHandlerContext ctx;
        private final List<MessageEvent> held = new ArrayList<MessageEvent>();
        volatile boolean simulating;
        boolean hold;
        int replies;
        int otherWrites;
        int maxCapacity;

        @Override
        public void writeRequested(ChannelHandlerContext ctx, MessageEvent e) {
            this.ctx = ctx;
            ChannelBuffer buf = (ChannelBuffer) e.getMessage();
            if (simulating) {
                // Only count the replies, and separately anything else, for example an alert.
                if (buf.readableBytes() == REPLY_LENGTH) {
                    replies++;
                    maxCapacity = Math.max(maxCapacity, buf.capacity());
                } else {
                    otherWrites++;
                }
            }
            if (hold) {
                held.add(e);
            } else {
                ctx.sendDownstream(e);
            }
        }

        /**
         * Stops to hold back writes, and writes what we held back until now, which completes the futures.
         */
        void release() {
            hold = false;
            List<MessageEvent> events = new ArrayList<MessageEvent>(held);
            held.clear();
            for (MessageEvent e: events) {
                ctx.sendDownstream(e);
            }
        }
    }

    /**
     * A transport that completes every write that reaches it and closes when asked to.
     */
    private static final class TestChannel extends AbstractChannel {
        final TestConfig config = new TestConfig();

        TestChannel(ChannelPipeline pipeline) {
            super(null, null, pipeline, new AbstractChannelSink() {
                public void eventSunk(ChannelPipeline pipeline, ChannelEvent e) {
                    if (e instanceof ChannelStateEvent) {
                        ChannelStateEvent event = (ChannelStateEvent) e;
                        if (event.getState() == ChannelState.OPEN && Boolean.FALSE.equals(event.getValue())) {
                            ((TestChannel) e.getChannel()).setClosed();
                        }
                    }
                    e.getFuture().setSuccess();
                }
            });
        }

        @Override
        protected boolean setClosed() {
            return super.setClosed();
        }

        public ChannelConfig getConfig() {
            return config;
        }

        public boolean isBound() {
            return isOpen();
        }

        public boolean isConnected() {
            return isOpen();
        }

        public SocketAddress getLocalAddress() {
            return new InetSocketAddress(0);
        }

        public SocketAddress getRemoteAddress() {
            return new InetSocketAddress(0);
        }
    }

    private static final class TestConfig extends DefaultChannelConfig implements NioChannelConfig {
        private int highWaterMark = 64 * 1024;
        private int lowWaterMark = 32 * 1024;

        public int getWriteBufferHighWaterMark() {
            return highWaterMark;
        }

        public void setWriteBufferHighWaterMark(int writeBufferHighWaterMark) {
            highWaterMark = writeBufferHighWaterMark;
        }

        public int getWriteBufferLowWaterMark() {
            return lowWaterMark;
        }

        public void setWriteBufferLowWaterMark(int writeBufferLowWaterMark) {
            lowWaterMark = writeBufferLowWaterMark;
        }

        public int getWriteSpinCount() {
            return 16;
        }

        public void setWriteSpinCount(int writeSpinCount) {
            // NOOP
        }
    }

    /**
     * An {@link SSLEngine} that completes the handshake with the first record it gets and, once {@link #simulate}
     * is set, behaves as if every record it gets is a KeyUpdate: It consumes it and wants to wrap the reply.
     */
    private static final class KeyUpdateSimulatingEngine extends SSLEngine {
        volatile boolean simulate;
        volatile boolean handshakeDone;
        /**
         * The number of replies the engine wants to wrap for each record it gets.
         */
        volatile int repliesPerRequest = 1;
        private int pendingReplies;
        private boolean inboundDone;
        private boolean outboundDone;

        @Override
        public HandshakeStatus getHandshakeStatus() {
            if (!handshakeDone) {
                return HandshakeStatus.NEED_UNWRAP;
            }
            return pendingReplies > 0 ? HandshakeStatus.NEED_WRAP : HandshakeStatus.NOT_HANDSHAKING;
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) {
            if (pendingReplies == 0) {
                return new SSLEngineResult(Status.OK, getHandshakeStatus(), 0, 0);
            }
            pendingReplies--;
            // Like for a real reply we only know how much we produce when we are asked to, and the buffer is bigger.
            dst.put((byte) APPLICATION_DATA).putShort((short) 0x0303).putShort((short) (REPLY_LENGTH - 5));
            dst.put(new byte[REPLY_LENGTH - 5]);
            return new SSLEngineResult(Status.OK, getHandshakeStatus(), 0, REPLY_LENGTH);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) {
            if (!src.hasRemaining()) {
                return new SSLEngineResult(Status.OK, getHandshakeStatus(), 0, 0);
            }
            int consumed = src.remaining();
            src.position(src.limit());
            if (!handshakeDone) {
                handshakeDone = true;
                return new SSLEngineResult(Status.OK, HandshakeStatus.FINISHED, consumed, 0);
            }
            if (simulate) {
                pendingReplies += repliesPerRequest;
            }
            return new SSLEngineResult(Status.OK, getHandshakeStatus(), consumed, 0);
        }

        @Override
        public Runnable getDelegatedTask() {
            return null;
        }

        @Override
        public void closeInbound() {
            inboundDone = true;
        }

        @Override
        public boolean isInboundDone() {
            return inboundDone;
        }

        @Override
        public void closeOutbound() {
            outboundDone = true;
        }

        @Override
        public boolean isOutboundDone() {
            return outboundDone;
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return new String[0];
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return new String[0];
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            // NOOP
        }

        @Override
        public String[] getSupportedProtocols() {
            return new String[0];
        }

        @Override
        public String[] getEnabledProtocols() {
            return new String[0];
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            // NOOP
        }

        @Override
        public SSLSession getSession() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void beginHandshake() {
            // NOOP
        }

        @Override
        public void setUseClientMode(boolean mode) {
            // NOOP
        }

        @Override
        public boolean getUseClientMode() {
            return false;
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            // NOOP
        }

        @Override
        public boolean getNeedClientAuth() {
            return false;
        }

        @Override
        public void setWantClientAuth(boolean want) {
            // NOOP
        }

        @Override
        public boolean getWantClientAuth() {
            return false;
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            // NOOP
        }

        @Override
        public boolean getEnableSessionCreation() {
            return true;
        }
    }
}
