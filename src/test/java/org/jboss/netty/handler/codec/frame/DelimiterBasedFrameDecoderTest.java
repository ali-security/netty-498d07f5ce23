/*
 * Copyright 2012 The Netty Project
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
package org.jboss.netty.handler.codec.frame;

import org.jboss.netty.buffer.ChannelBuffer;
import org.jboss.netty.buffer.ChannelBuffers;
import org.jboss.netty.handler.codec.embedder.CodecEmbedderException;
import org.jboss.netty.handler.codec.embedder.DecoderEmbedder;
import org.jboss.netty.util.CharsetUtil;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

public class DelimiterBasedFrameDecoderTest {
    @Test
    public void testFailSlowTooLongFrameRecovery() throws Exception {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(1, Delimiters.nulDelimiter()));

        for (int i = 0; i < 2; i ++) {
            embedder.offer(ChannelBuffers.wrappedBuffer(new byte[] { 1, 2 }));
            try {
                embedder.offer(ChannelBuffers.wrappedBuffer(new byte[] { 0 }));
                Assert.fail(CodecEmbedderException.class.getSimpleName() + " must be raised.");
            } catch (CodecEmbedderException e) {
                Assert.assertTrue(e.getCause() instanceof TooLongFrameException);
                // Expected
            }

            embedder.offer(ChannelBuffers.wrappedBuffer(new byte[] { 'A', 0 }));
            ChannelBuffer buf = embedder.poll();
            Assert.assertEquals("A", buf.toString(CharsetUtil.ISO_8859_1));
        }
    }

    @Test
    public void testFailFastTooLongFrameRecovery() throws Exception {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(1, true, true, Delimiters.nulDelimiter()));

        for (int i = 0; i < 2; i ++) {
            try {
                embedder.offer(ChannelBuffers.wrappedBuffer(new byte[] { 1, 2 }));
                Assert.fail(CodecEmbedderException.class.getSimpleName() + " must be raised.");
            } catch (CodecEmbedderException e) {
                Assert.assertTrue(e.getCause() instanceof TooLongFrameException);
                // Expected
            }

            embedder.offer(ChannelBuffers.wrappedBuffer(new byte[] { 0, 'A', 0 }));
            ChannelBuffer buf = embedder.poll();
            Assert.assertEquals("A", buf.toString(CharsetUtil.ISO_8859_1));
        }
    }

    @Test
    public void testDecode() throws Exception {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(8192, true, Delimiters.lineDelimiter()));

        Assert.assertTrue(embedder.offer(ChannelBuffers.copiedBuffer("first\r\nsecond\nthird", CharsetUtil.US_ASCII)));
        Assert.assertTrue(embedder.finish());
        Assert.assertEquals("first", embedder.poll().toString(CharsetUtil.US_ASCII));
        Assert.assertEquals("second", embedder.poll().toString(CharsetUtil.US_ASCII));
        Assert.assertNull(embedder.poll());

    }

    /**
     * A multi-byte, non-line delimiter that straddles the resumed-scan boundary must still be
     * found. This guards the scan-offset optimization added to fix the quadratic rescanning of
     * {@link DelimiterBasedFrameDecoder#decode}: the decoder must
     * not skip past a match whose bytes span the previously-scanned region and newly-arrived data.
     */
    @Test
    public void testMultiByteDelimiterFoundAcrossResumedScanBoundary() throws Exception {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(8192, true, ascii("###")));

        // "AB#" - contains only a one-byte prefix of the delimiter; nothing to emit yet.
        embedder.offer(ascii("AB#"));
        Assert.assertNull(embedder.poll());

        // "#" - now "AB##"; still only a two-byte prefix of the delimiter.
        embedder.offer(ascii("#"));
        Assert.assertNull(embedder.poll());

        // "#" - now "AB###"; the delimiter is completed and spans the resumed-scan boundary.
        embedder.offer(ascii("#"));
        Assert.assertEquals("AB", embedder.poll().toString(CharsetUtil.US_ASCII));
        Assert.assertNull(embedder.poll());

        // A second frame after the first still decodes correctly.
        embedder.offer(ascii("CD###"));
        Assert.assertEquals("CD", embedder.poll().toString(CharsetUtil.US_ASCII));

        Assert.assertFalse(embedder.finish());
    }

    /**
     * Reproduces the DoS scenario: a peer streams delimiter-free bytes one at a time. Before the
     * fix, {@link DelimiterBasedFrameDecoder#decode} rescanned the
     * whole accumulated buffer from the reader index on every call (no persisted scan-progress
     * offset), making total work quadratic in the number of bytes dripped. With the fix, work is
     * linear, so growing the input 8x should grow the runtime roughly 8x, not roughly 64x.
     */
    @Test(timeout = 60000)
    public void testDripFeedWithoutDelimiterDoesNotScaleQuadratically() {
        // Warm up the JIT so timing isn't dominated by interpretation/compilation.
        dripFeedNulDelimited(5000);

        long smallElapsedNanos = dripFeedNulDelimited(25000);
        long largeElapsedNanos = dripFeedNulDelimited(200000);

        double ratio = (double) largeElapsedNanos / Math.max(1, smallElapsedNanos);
        // Linear scaling predicts ~8x for 8x more input; quadratic scaling predicts ~64x.
        // Use a generous threshold so the test isn't flaky, while still catching a regression.
        Assert.assertTrue("runtime scaled by " + ratio + "x for 8x the input; expected roughly linear growth "
                        + "(small=" + smallElapsedNanos + "ns, large=" + largeElapsedNanos + "ns)",
                ratio < 24);
    }

    /**
     * With more than one delimiter, a single large buffer made of many tiny frames must not cause every frame to
     * rescan the rest of the buffer for the delimiters that did not match first.
     */
    @Test(timeout = 60000)
    public void testManyFramesInOneBufferWithMultipleDelimitersDoesNotScaleQuadratically() {
        // Warm up the JIT so timing isn't dominated by interpretation/compilation.
        decodeAllEmptyFrames(5000);

        long smallElapsedNanos = decodeAllEmptyFrames(20000);
        long largeElapsedNanos = decodeAllEmptyFrames(160000);

        double ratio = (double) largeElapsedNanos / Math.max(1, smallElapsedNanos);
        // Linear scaling predicts ~8x for 8x more input; quadratic scaling predicts ~64x.
        Assert.assertTrue("runtime scaled by " + ratio + "x for 8x the input; expected roughly linear growth "
                        + "(small=" + smallElapsedNanos + "ns, large=" + largeElapsedNanos + "ns)",
                ratio < 24);
    }

    private static long decodeAllEmptyFrames(int byteCount) {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(Integer.MAX_VALUE, ascii("a"), ascii("b")));
        byte[] bytes = new byte[byteCount];
        Arrays.fill(bytes, (byte) 'a');
        long start = System.nanoTime();
        embedder.offer(ChannelBuffers.wrappedBuffer(bytes));
        long elapsed = System.nanoTime() - start;
        Assert.assertEquals(byteCount, embedder.size());
        embedder.finish();
        return elapsed;
    }

    /**
     * The window based search used for multiple delimiters must pick the same delimiter as a full search, wherever
     * the delimiters are placed relative to the window boundaries.
     */
    @Test
    public void testMultipleDelimitersChooseShortestFrameAcrossWindowBoundaries() {
        for (int pos = 0; pos < 600; pos++) {
            String prefix = repeat('z', pos);
            // The longer delimiter comes first, but the shorter one is found earlier.
            assertSingleFrame(prefix, prefix + "x" + "abc" + "zzz");
            // The longer delimiter is found earlier.
            assertSingleFrame(prefix, prefix + "abc" + "zzz" + "x");
            // The longer delimiter starts before "x" but only partially precedes it, so "x" wins.
            assertSingleFrame(prefix + "ab", prefix + "ab" + "x");
            // Both delimiters present, the one starting at the same offset as another match is the first one.
            assertSingleFrame(prefix, prefix + "abc");
        }
    }

    @Test
    public void testMaxLengthFrameWithDelimiterSplitAcrossReads() {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(4, ascii("##")));
        // The frame has maxFrameLength bytes, the first delimiter byte is in the same read.
        embedder.offer(ascii("ABCD#"));
        embedder.offer(ascii("#ok##"));
        assertFrame(embedder, "ABCD");
        assertFrame(embedder, "ok");
        Assert.assertNull(embedder.poll());
        Assert.assertFalse(embedder.finish());
    }

    @Test
    public void testDelimiterSplitAcrossReadsWhileDiscarding() {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(4, true, true, ascii("##")));
        // failFast: the exception is raised as soon as the frame is known to be too long.
        assertTooLongFrame(embedder, "AAAAAAAAAA#");
        // The rest of the delimiter ends the discarded frame, the next frame must not be lost.
        embedder.offer(ascii("#ok##"));
        assertFrame(embedder, "ok");
        Assert.assertNull(embedder.poll());
        Assert.assertFalse(embedder.finish());
    }

    @Test
    public void testDelimiterSplitAcrossReadsWhileDiscardingNoFailFast() {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(4, true, false, ascii("##")));
        embedder.offer(ascii("AAAAAAAAAA#"));
        // The exception is raised once the delimiter that ends the too long frame was read.
        assertTooLongFrame(embedder, "#ok##");
        embedder.offer(ascii("next##"));
        assertFrame(embedder, "ok");
        assertFrame(embedder, "next");
        Assert.assertNull(embedder.poll());
        Assert.assertFalse(embedder.finish());
    }

    @Test
    public void testMaxFrameLengthEnforcedWithDelimiterSplitAcrossReads() {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(4, true, true, ascii("##")));
        // One byte more than maxFrameLength.
        assertTooLongFrame(embedder, "ABCDE#");
        embedder.offer(ascii("#ok##"));
        assertFrame(embedder, "ok");
        Assert.assertNull(embedder.poll());
        Assert.assertFalse(embedder.finish());
    }

    private static void assertTooLongFrame(DecoderEmbedder<ChannelBuffer> embedder, String input) {
        try {
            embedder.offer(ascii(input));
            Assert.fail(CodecEmbedderException.class.getSimpleName() + " must be raised.");
        } catch (CodecEmbedderException e) {
            Assert.assertTrue(e.getCause() instanceof TooLongFrameException);
        }
    }

    private static void assertFrame(DecoderEmbedder<ChannelBuffer> embedder, String expected) {
        ChannelBuffer frame = embedder.poll();
        Assert.assertNotNull(frame);
        Assert.assertEquals(expected, frame.toString(CharsetUtil.US_ASCII));
    }

    private static ChannelBuffer ascii(String s) {
        return ChannelBuffers.copiedBuffer(s, CharsetUtil.US_ASCII);
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void assertSingleFrame(String expectedFrame, String input) {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(Integer.MAX_VALUE, ascii("abc"), ascii("x")));
        embedder.offer(ascii(input));
        ChannelBuffer frame = embedder.poll();
        Assert.assertEquals("input: " + input, expectedFrame, frame.toString(CharsetUtil.US_ASCII));
        embedder.finish();
    }

    private static long dripFeedNulDelimited(int byteCount) {
        DecoderEmbedder<ChannelBuffer> embedder = new DecoderEmbedder<ChannelBuffer>(
                new DelimiterBasedFrameDecoder(Integer.MAX_VALUE, Delimiters.nulDelimiter()));
        byte[] single = { 'a' };
        long start = System.nanoTime();
        for (int i = 0; i < byteCount; i++) {
            embedder.offer(ChannelBuffers.wrappedBuffer(single));
            embedder.poll();
        }
        long elapsed = System.nanoTime() - start;
        embedder.finish();
        return elapsed;
    }
}
