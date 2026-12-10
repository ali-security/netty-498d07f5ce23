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
package org.jboss.netty.handler.codec.socks;

import org.jboss.netty.buffer.ChannelBuffer;
import org.jboss.netty.buffer.ChannelBuffers;
import org.jboss.netty.handler.codec.embedder.DecoderEmbedder;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class SocksInitRequestDecoderTest {

    /**
     * NMETHODS values in [0x80, 0xFF] sign-extend to a negative Java {@code byte},
     * so a decoder that reads them with {@link ChannelBuffer#readByte()} instead of
     * {@link ChannelBuffer#readUnsignedByte()} would wrongly treat the greeting as if
     * it offered zero authentication methods, without consuming the method bytes
     * that follow on the wire. Those unconsumed bytes would then leak to whatever
     * handler follows once the decoder removes itself from the pipeline.
     */
    @Test
    public void testHighNMethodsIsReadAsUnsigned() {
        int authSchemeNum = 0x80; // 128, negative if interpreted as a signed byte
        DecoderEmbedder<Object> embedder = new DecoderEmbedder<Object>(new SocksInitRequestDecoder());

        ChannelBuffer buf = ChannelBuffers.dynamicBuffer();
        buf.writeByte(SocksMessage.ProtocolVersion.SOCKS5.getByteValue());
        buf.writeByte(authSchemeNum);
        for (int i = 0; i < authSchemeNum; i++) {
            buf.writeByte(SocksMessage.AuthScheme.NO_AUTH.getByteValue());
        }

        assertTrue(embedder.offer(buf));

        Object o = embedder.poll();
        assertTrue(o instanceof SocksInitRequest);
        List<SocksMessage.AuthScheme> schemes = ((SocksInitRequest) o).getAuthSchemes();
        assertEquals(authSchemeNum, schemes.size());
        for (SocksMessage.AuthScheme scheme : schemes) {
            assertEquals(SocksMessage.AuthScheme.NO_AUTH, scheme);
        }

        // No leftover bytes must have been forwarded to the next handler after self-removal.
        assertNull(embedder.poll());
        assertFalse(embedder.finish());
    }

    @Test
    public void testMaxNMethodsIsReadAsUnsigned() {
        int authSchemeNum = 0xFF; // 255
        DecoderEmbedder<Object> embedder = new DecoderEmbedder<Object>(new SocksInitRequestDecoder());

        ChannelBuffer buf = ChannelBuffers.dynamicBuffer();
        buf.writeByte(SocksMessage.ProtocolVersion.SOCKS5.getByteValue());
        buf.writeByte(authSchemeNum);
        for (int i = 0; i < authSchemeNum; i++) {
            buf.writeByte(SocksMessage.AuthScheme.NO_AUTH.getByteValue());
        }

        assertTrue(embedder.offer(buf));

        Object o = embedder.poll();
        assertTrue(o instanceof SocksInitRequest);
        assertEquals(authSchemeNum, ((SocksInitRequest) o).getAuthSchemes().size());

        assertNull(embedder.poll());
        assertFalse(embedder.finish());
    }

    /**
     * RFC 1928 section 3 requires NMETHODS to be at least 1; a wire value of 0 must be rejected
     * rather than accepted as a zero-auth-scheme success.
     */
    @Test
    public void testZeroNMethodsIsRejected() {
        DecoderEmbedder<Object> embedder = new DecoderEmbedder<Object>(new SocksInitRequestDecoder());

        ChannelBuffer buf = ChannelBuffers.dynamicBuffer();
        buf.writeByte(SocksMessage.ProtocolVersion.SOCKS5.getByteValue());
        buf.writeByte(0x00);

        assertTrue(embedder.offer(buf));

        Object o = embedder.poll();
        assertTrue(o instanceof UnknownSocksRequest);

        assertNull(embedder.poll());
        assertFalse(embedder.finish());
    }

    @Test
    public void testNormalNMethodsStillWorks() {
        DecoderEmbedder<Object> embedder = new DecoderEmbedder<Object>(new SocksInitRequestDecoder());

        ChannelBuffer buf = ChannelBuffers.dynamicBuffer();
        buf.writeByte(SocksMessage.ProtocolVersion.SOCKS5.getByteValue());
        buf.writeByte(0x01);
        buf.writeByte(SocksMessage.AuthScheme.NO_AUTH.getByteValue());

        assertTrue(embedder.offer(buf));

        Object o = embedder.poll();
        assertTrue(o instanceof SocksInitRequest);
        List<SocksMessage.AuthScheme> schemes = ((SocksInitRequest) o).getAuthSchemes();
        assertEquals(1, schemes.size());
        assertEquals(SocksMessage.AuthScheme.NO_AUTH, schemes.get(0));

        assertNull(embedder.poll());
        assertFalse(embedder.finish());
    }
}
