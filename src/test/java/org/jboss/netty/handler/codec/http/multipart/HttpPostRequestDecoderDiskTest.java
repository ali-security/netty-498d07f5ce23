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
package org.jboss.netty.handler.codec.http.multipart;

import org.jboss.netty.buffer.ChannelBuffer;
import org.jboss.netty.buffer.ChannelBuffers;
import org.jboss.netty.handler.codec.http.DefaultHttpChunk;
import org.jboss.netty.handler.codec.http.DefaultHttpRequest;
import org.jboss.netty.handler.codec.http.HttpMethod;
import org.jboss.netty.handler.codec.http.HttpRequest;
import org.jboss.netty.handler.codec.http.HttpVersion;
import org.jboss.netty.handler.codec.http.multipart.HttpPostRequestDecoder.ErrorDataDecoderException;
import org.jboss.netty.handler.codec.http.multipart.HttpPostRequestDecoder.TooManyFormFieldsException;
import org.jboss.netty.util.CharsetUtil;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.jboss.netty.util.internal.PlatformDependentTest.*;
import static org.junit.Assert.*;

/**
 * Tests for url-encoded values that are written to disk. These must not be loaded onto the heap in one piece when the
 * field completes.
 */
public class HttpPostRequestDecoderDiskTest {
    private static final byte[] HEX = "0123456789abcdefABCDEF".getBytes(CharsetUtil.US_ASCII);
    // size of the chunks the decoder reads back from disk
    private static final int DECODE_CHUNK_SIZE = 8192;

    private static HttpRequest newRequest() {
        HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
        request.setChunked(true);
        return request;
    }

    @Test
    public void testLargeValueWithEscapesAcrossChunkBoundaries() throws Exception {
        Random random = new Random(0);
        byte[] expected = new byte[200000];
        random.nextBytes(expected);
        byte[] encoded = encode(expected, random);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
        try {
            byte[] body = concat(ascii("a="), encoded, ascii("&b=%41%2b+c"));
            // odd chunk size so that escapes are also split across http chunks
            offerChunked(decoder, body, 4099);

            List<InterfaceHttpData> datas = decoder.getBodyHttpDatas();
            assertEquals(2, datas.size());
            Attribute a = (Attribute) datas.get(0);
            assertEquals("a", a.getName());
            assertTrue(a.isCompleted());
            assertFalse(a.isInMemory());
            assertEquals(expected.length, a.length());
            assertArrayEquals(expected, readFile(a.getFile()));

            Attribute b = (Attribute) datas.get(1);
            assertEquals("b", b.getName());
            assertArrayEquals(ascii("A+ c"), readFile(b.getFile()));
        } finally {
            decoder.cleanFiles();
        }
        factory.assertAllDeleted();
    }

    @Test
    public void testEscapeAtDecodeChunkBoundary() throws Exception {
        for (int prefixLength = DECODE_CHUNK_SIZE - 3; prefixLength <= DECODE_CHUNK_SIZE + 1; prefixLength++) {
            byte[] prefix = new byte[prefixLength];
            Arrays.fill(prefix, (byte) 'x');
            byte[] body = concat(ascii("a="), prefix, ascii("%41%4a+%2B"));

            NoMaterializeFactory factory = new NoMaterializeFactory();
            HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
            try {
                offerChunked(decoder, body, 1000);
                Attribute a = (Attribute) decoder.getBodyHttpData("a");
                assertArrayEquals(concat(prefix, ascii("AJ +")), readFile(a.getFile()));
            } finally {
                decoder.cleanFiles();
            }
            factory.assertAllDeleted();
        }
    }

    @Test
    public void testInvalidEscapeAtDecodeChunkBoundary() throws Exception {
        // suffix -> offset of the invalid escape in the suffix
        String[] suffixes = { "%", "%4", "%zz", "%4z", "%%41", "%4%41", "%41%", "%41%4", "%41%z1" };
        int[] offsets = { 0, 0, 0, 0, 0, 0, 3, 3, 3 };
        for (int prefixLength = DECODE_CHUNK_SIZE - 6; prefixLength <= DECODE_CHUNK_SIZE + 1; prefixLength++) {
            for (int i = 0; i < suffixes.length; i++) {
                for (boolean trailingField : new boolean[] { false, true }) {
                    byte[] prefix = new byte[prefixLength];
                    Arrays.fill(prefix, (byte) 'x');
                    byte[] body = concat(ascii("a="), prefix, ascii(suffixes[i]),
                            trailingField ? ascii("&b=c") : new byte[0]);

                    // in-memory path
                    HttpPostRequestDecoder memory =
                            new HttpPostRequestDecoder(new DefaultHttpDataFactory(false), newRequest());
                    try {
                        assertNotNull(offer(memory, body));
                    } finally {
                        memory.cleanFiles();
                    }

                    // disk path
                    NoMaterializeFactory factory = new NoMaterializeFactory();
                    HttpPostRequestDecoder disk = new HttpPostRequestDecoder(factory, newRequest());
                    try {
                        ErrorDataDecoderException e = offer(disk, body);
                        assertNotNull(e);
                        assertEquals("Invalid hex byte at index '" + (prefixLength + offsets[i]) +
                                "' in attribute: 'a'", e.getMessage());
                    } finally {
                        disk.cleanFiles();
                    }
                    factory.assertAllDeleted();
                }
            }
        }
    }

    @Test
    public void testTooManyFieldsAfterDiskDecode() throws Exception {
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        byte[] body = concat(ascii("a=%41"), value, ascii("&b=%41"), value, ascii("&c="), value);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest(), CharsetUtil.UTF_8, 1,
                HttpPostRequestDecoder.DEFAULT_MAX_BUFFERED_BYTES);
        try {
            ErrorDataDecoderException e = offer(decoder, body);
            assertNotNull(e);
            assertEquals(TooManyFormFieldsException.class, e.getClass());
            Attribute a = (Attribute) decoder.next();
            assertEquals("a", a.getName());
            assertArrayEquals(concat(ascii("A"), value), readFile(a.getFile()));
        } finally {
            decoder.cleanFiles();
        }
        factory.assertAllDeleted();
    }

    @Test
    public void testEmptyValueOnDisk() throws Exception {
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
        try {
            // split inside the values only: a key split across http chunks is not supported by this decoder
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(ascii("a="))));
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(ascii("&b="))));
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(ascii("%4"))));
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(ascii("1"))));
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.EMPTY_BUFFER));
            Attribute a = (Attribute) decoder.getBodyHttpData("a");
            assertEquals(0, a.length());
            Attribute b = (Attribute) decoder.getBodyHttpData("b");
            assertArrayEquals(ascii("A"), readFile(b.getFile()));
        } finally {
            decoder.cleanFiles();
        }
        factory.assertAllDeleted();
    }

    @Test
    public void testDiskMatchesMemory() throws Exception {
        String[] inputs = {
                "a=b",
                "a=b&c=d",
                "a=%41%42%43&b=+++&c=%2b%2B",
                "a=%E2%82%AC+%C3%A9t%C3%A9&b=",
                "a=&b=&c=x",
                "a=b%26c%3Dd&e=f%25",
                "%61=%62&%63=%64",
                "a=b\r\n",
                "a=b%20c\n",
                "a=%4",
                "a=%zz&b=c",
                "a=x%",
        };
        for (String input : inputs) {
            byte[] bytes = ascii(input);
            for (int chunkSize = 1; chunkSize <= bytes.length; chunkSize++) {
                compareWithMemory(bytes, new DefaultHttpDataFactory(true), chunkSize);
                compareWithMemory(bytes, new DefaultHttpDataFactory(2), chunkSize);
            }
        }
    }

    @Test
    public void testNoFilesLeftBehind() throws Exception {
        Random random = new Random(2);
        byte[] large = new byte[3 * DECODE_CHUNK_SIZE];
        random.nextBytes(large);
        byte[] encodedLarge = encode(large, random);
        // spills to disk when received, but is small enough for memory once decoded
        byte[] encodedSmall = ascii("%41%42%43%44%45%46%47%48%49%4a%4b%4c");
        byte[][] bodies = {
                concat(ascii("a="), encodedLarge, ascii("&b="), encodedSmall, ascii("&c=d")),
                concat(ascii("a="), encodedLarge, ascii("%zz")),
        };
        File dir = newTempDirectory();
        String oldBaseDirectory = DiskAttribute.baseDirectory;
        DiskAttribute.baseDirectory = dir.getPath();
        try {
            for (int i = 0; i < bodies.length; i++) {
                byte[] body = bodies[i];
                boolean valid = i == 0;
                for (boolean mixed : new boolean[] { false, true }) {
                    DefaultHttpDataFactory factory = mixed ? new DefaultHttpDataFactory(16) :
                            new DefaultHttpDataFactory(true);
                    HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
                    try {
                        ErrorDataDecoderException e = offer(decoder, body);
                        if (valid) {
                            assertNull(e);
                            int onDisk = 0;
                            for (InterfaceHttpData data : decoder.getBodyHttpDatas()) {
                                if (!((Attribute) data).isInMemory()) {
                                    onDisk++;
                                }
                            }
                            // no leftover files of the undecoded content or of the temporary decoded content
                            assertEquals(onDisk, dir.list().length);
                            assertArrayEquals(large, ((Attribute) decoder.getBodyHttpData("a")).get());
                            assertArrayEquals(ascii("ABCDEFGHIJKL"),
                                    ((Attribute) decoder.getBodyHttpData("b")).get());
                        } else {
                            assertNotNull(e);
                        }
                    } finally {
                        decoder.cleanFiles();
                    }
                    assertEquals(Arrays.toString(dir.list()), 0, dir.list().length);
                }
            }
        } finally {
            DiskAttribute.baseDirectory = oldBaseDirectory;
            assertTrue(dir.delete());
        }
    }

    @Test
    public void testDecodedFileIsOnlyAccessibleByOwner() throws Exception {
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        byte[] body = concat(ascii("a=%41"), value, ascii("&b="), value);
        for (boolean mixed : new boolean[] { false, true }) {
            DefaultHttpDataFactory factory = mixed ? new DefaultHttpDataFactory(16) :
                    new DefaultHttpDataFactory(true);
            HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
            try {
                assertNull(offer(decoder, body));
                for (String name : new String[] { "a", "b" }) {
                    Attribute attribute = (Attribute) decoder.getBodyHttpData(name);
                    assertFalse(attribute.isInMemory());
                    assertOwnerOnly(attribute.getFile());
                }
                assertArrayEquals(concat(ascii("A"), value), ((Attribute) decoder.getBodyHttpData("a")).get());
            } finally {
                decoder.cleanFiles();
            }
        }
    }

    @Test
    public void testValueWithoutEscapesIsNotCopied() throws Exception {
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, newRequest());
        try {
            // escapes in the first, the middle and the last http chunk of a value
            offerChunked(decoder, concat(ascii("a="), value, ascii("&b=%41"), value, ascii("&c="), value,
                    ascii("+&d="), value, ascii("+"), value, ascii("&e=f")), 4096);
            assertArrayEquals(value, readFile(((Attribute) decoder.getBodyHttpData("a")).getFile()));
            assertArrayEquals(concat(ascii("A"), value),
                    readFile(((Attribute) decoder.getBodyHttpData("b")).getFile()));
            assertArrayEquals(concat(value, ascii(" ")),
                    readFile(((Attribute) decoder.getBodyHttpData("c")).getFile()));
            assertArrayEquals(concat(value, ascii(" "), value),
                    readFile(((Attribute) decoder.getBodyHttpData("d")).getFile()));
            // one temporary attribute each for b, c and d, but none for a and e
            assertEquals(5 + 3, factory.created.size());
        } finally {
            decoder.cleanFiles();
        }
        factory.assertAllDeleted();
    }

    private static void compareWithMemory(byte[] body, HttpDataFactory diskFactory, int chunkSize)
            throws Exception {
        HttpPostRequestDecoder memory = new HttpPostRequestDecoder(new DefaultHttpDataFactory(false), newRequest());
        HttpPostRequestDecoder disk = new HttpPostRequestDecoder(diskFactory, newRequest());
        try {
            for (int i = 0; i < body.length; i += chunkSize) {
                int end = Math.min(body.length, i + chunkSize);
                boolean last = end == body.length;
                // a key split across http chunks fails with an IllegalArgumentException on both paths
                Exception memoryException = offerAny(memory, body, i, end - i, last);
                Exception diskException = offerAny(disk, body, i, end - i, last);
                if (memoryException != null || diskException != null) {
                    assertNotNull(memoryException);
                    assertNotNull(diskException);
                    return;
                }
            }
            List<InterfaceHttpData> m = memory.getBodyHttpDatas();
            List<InterfaceHttpData> d = disk.getBodyHttpDatas();
            assertEquals(m.size(), d.size());
            for (int i = 0; i < m.size(); i++) {
                Attribute ma = (Attribute) m.get(i);
                Attribute da = (Attribute) d.get(i);
                assertEquals(ma.getName(), da.getName());
                assertArrayEquals(ma.get(), da.get());
            }
        } finally {
            memory.cleanFiles();
            disk.cleanFiles();
        }
    }

    private static ErrorDataDecoderException offer(HttpPostRequestDecoder decoder, byte[] body) {
        for (int i = 0; i < body.length; i += 4096) {
            int end = Math.min(body.length, i + 4096);
            ErrorDataDecoderException e = offer(decoder, body, i, end - i, end == body.length);
            if (e != null) {
                return e;
            }
        }
        return null;
    }

    private static ErrorDataDecoderException offer(HttpPostRequestDecoder decoder, byte[] body,
                                                   int start, int length, boolean last) {
        try {
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(body, start, length)));
            if (last) {
                decoder.offer(new DefaultHttpChunk(ChannelBuffers.EMPTY_BUFFER));
            }
            return null;
        } catch (ErrorDataDecoderException e) {
            return e;
        }
    }

    private static Exception offerAny(HttpPostRequestDecoder decoder, byte[] body,
                                      int start, int length, boolean last) {
        try {
            return offer(decoder, body, start, length, last);
        } catch (IllegalArgumentException e) {
            return e;
        }
    }

    private static void offerChunked(HttpPostRequestDecoder decoder, byte[] body, int chunkSize)
            throws ErrorDataDecoderException {
        for (int i = 0; i < body.length; i += chunkSize) {
            int end = Math.min(body.length, i + chunkSize);
            decoder.offer(new DefaultHttpChunk(ChannelBuffers.copiedBuffer(body, i, end - i)));
        }
        decoder.offer(new DefaultHttpChunk(ChannelBuffers.EMPTY_BUFFER));
    }

    /**
     * Percent-encode the given bytes, randomly choosing between literal bytes, escapes with mixed case, and
     * {@code +}.
     */
    private static byte[] encode(byte[] raw, Random random) {
        ChannelBuffer out = ChannelBuffers.dynamicBuffer(raw.length * 3);
        for (byte b : raw) {
            boolean safe = b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9';
            if (safe && random.nextBoolean()) {
                out.writeByte(b);
            } else if (b == ' ' && random.nextBoolean()) {
                out.writeByte('+');
            } else {
                out.writeByte('%');
                out.writeByte(hexDigit((b >> 4) & 0xf, random));
                out.writeByte(hexDigit(b & 0xf, random));
            }
        }
        byte[] bytes = new byte[out.readableBytes()];
        out.readBytes(bytes);
        return bytes;
    }

    private static byte hexDigit(int value, Random random) {
        if (value >= 10 && random.nextBoolean()) {
            return HEX[value + 6];
        }
        return HEX[value];
    }

    private static byte[] ascii(String s) {
        return s.getBytes(CharsetUtil.US_ASCII);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    private static byte[] readFile(File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        InputStream in = new FileInputStream(file);
        try {
            int read = 0;
            while (read < bytes.length) {
                int n = in.read(bytes, read, bytes.length - read);
                if (n == -1) {
                    break;
                }
                read += n;
            }
            assertEquals(bytes.length, read);
            assertEquals(-1, in.read());
        } finally {
            in.close();
        }
        return bytes;
    }

    private static File newTempDirectory() throws IOException {
        File dir = File.createTempFile("netty-decoder-dir-", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdir());
        return dir;
    }

    /**
     * Factory that creates disk attributes which fail if their whole content is loaded onto the heap.
     */
    private static final class NoMaterializeFactory extends DefaultHttpDataFactory {
        private final List<HttpData> created = new ArrayList<HttpData>();
        private final List<HttpData> toClean = new ArrayList<HttpData>();

        NoMaterializeFactory() {
            super(true);
        }

        @Override
        public Attribute createAttribute(HttpRequest request, String name) {
            Attribute attribute = new NoMaterializeAttribute(name);
            created.add(attribute);
            toClean.add(attribute);
            return attribute;
        }

        @Override
        public void removeHttpDataFromClean(HttpRequest request, InterfaceHttpData data) {
            // identity check
            for (int i = 0; i < toClean.size(); i++) {
                if (toClean.get(i) == data) {
                    toClean.remove(i);
                    return;
                }
            }
        }

        @Override
        public void cleanRequestHttpDatas(HttpRequest request) {
            for (HttpData data : toClean) {
                data.delete();
            }
            toClean.clear();
        }

        void assertAllDeleted() throws IOException {
            for (HttpData data : created) {
                File file = data.getFile();
                assertTrue(data.getName(), file == null || !file.exists());
            }
        }
    }

    private static final class NoMaterializeAttribute extends DiskAttribute {
        NoMaterializeAttribute(String name) {
            super(name);
        }

        @Override
        public ChannelBuffer getChannelBuffer() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public byte[] get() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String getString() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String getString(Charset encoding) {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String getValue() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String toString() {
            return getName();
        }
    }
}
