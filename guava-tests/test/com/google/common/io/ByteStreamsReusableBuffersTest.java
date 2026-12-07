/*
 * Copyright (C) 2026 The Guava Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.common.io;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.annotations.GwtIncompatible;
import com.google.common.annotations.J2ktIncompatible;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import junit.framework.TestCase;
import org.jspecify.annotations.NullUnmarked;

/**
 * Tests for the opt-in thread-local buffer reuse in {@link ByteStreams}. Every test runs in the
 * state of {@code guava.io.enable_thread_local_reusable_buffers} that {@link TransferBuffer} was
 * initialized with; {@link ByteStreamsReusableBuffersEnabledTest} reruns this class with the
 * property set to {@code true}.
 */
@AndroidIncompatible // TransferBuffer exists only in the JRE flavor
@NullUnmarked
@GwtIncompatible
@J2ktIncompatible
public class ByteStreamsReusableBuffersTest extends TestCase {

  private static final int SIZE = TransferBuffer.BUFFER_SIZE;

  /**
   * The first trusted call on a thread only marks the thread; the cache is used from the second
   * call on. Make sure the test thread is past that point.
   */
  @Override
  protected void setUp() throws IOException {
    warmUp();
  }

  private static void warmUp() throws IOException {
    for (int i = 0; i < 2; i++) {
      ByteStreams.copy(new ByteArrayInputStream(new byte[10]), new ByteArrayOutputStream());
    }
  }

  /** Whether a trusted copy on the current thread is expected to use the cached buffer. */
  private static boolean reuseExpected() {
    return TransferBuffer.ENABLED && !TransferBuffer.bypassesCacheForTesting();
  }

  private static byte[] randomNonZeroBytes(Random random, int size) {
    byte[] bytes = new byte[size];
    random.nextBytes(bytes);
    for (int i = 0; i < size; i++) {
      if (bytes[i] == 0) {
        bytes[i] = 1;
      }
    }
    return bytes;
  }

  private static byte[] gzip(byte[] data) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(data);
    }
    return out.toByteArray();
  }

  /** The upstream algorithm of {@code ByteStreams.copy}, with a fresh buffer, for comparison. */
  private static long referenceCopy(InputStream from, OutputStream to) throws IOException {
    byte[] buf = new byte[SIZE];
    long total = 0;
    int r;
    while ((r = from.read(buf)) != -1) {
      to.write(buf, 0, r);
      total += r;
    }
    return total;
  }

  /** Asserts that this thread holds no buffer and that its cached buffer, if any, is all zeros. */
  private static void assertReleasedAndCleared() {
    assertFalse(TransferBuffer.isInUseForTesting());
    byte[] cached = TransferBuffer.cachedBufferForTesting();
    if (cached != null) {
      for (int i = 0; i < cached.length; i++) {
        if (cached[i] != 0) {
          fail("cached buffer not cleared at index " + i);
        }
      }
    }
  }

  private static void assertCacheState() {
    if (reuseExpected()) {
      assertThat(TransferBuffer.cachedBufferForTesting()).isNotNull();
    } else {
      assertThat(TransferBuffer.cachedBufferForTesting()).isNull();
    }
  }

  /** An untrusted source that records every array it is handed. */
  private static final class RecordingInputStream extends ByteArrayInputStream {
    final Set<byte[]> seen = Collections.newSetFromMap(new IdentityHashMap<byte[], Boolean>());

    RecordingInputStream(byte[] data) {
      super(data);
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) {
      seen.add(b);
      return super.read(b, off, len);
    }
  }

  /** An untrusted sink that records every array it is handed. */
  private static final class RecordingOutputStream extends ByteArrayOutputStream {
    final Set<byte[]> seen = Collections.newSetFromMap(new IdentityHashMap<byte[], Boolean>());

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      seen.add(b);
      super.write(b, off, len);
    }
  }

  /** An untrusted source that returns data in small, irregular chunks. */
  private static class ChunkedInputStream extends InputStream {
    private final byte[] data;
    private final Random random;
    private int pos;

    ChunkedInputStream(byte[] data, long seed) {
      this.data = data;
      this.random = new Random(seed);
    }

    @Override
    public int read() {
      return pos < data.length ? data[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (pos >= data.length) {
        return -1;
      }
      int n = Math.min(Math.min(len, 1 + random.nextInt(3000)), data.length - pos);
      System.arraycopy(data, pos, b, off, n);
      pos += n;
      return n;
    }
  }

  /**
   * A user stream that serves {@code data} and, on its first read after {@link #arm}, runs a
   * callback. Wrapped in a (trusted) {@link GZIPInputStream}, this lets user code run while an
   * outer {@code ByteStreams.copy} holds the thread's cached buffer.
   */
  private static final class CallbackInputStream extends InputStream {
    interface Callback {
      void run() throws IOException;
    }

    private final ByteArrayInputStream data;
    private final Callback callback;
    private boolean armed;
    boolean ran;

    CallbackInputStream(byte[] data, Callback callback) {
      this.data = new ByteArrayInputStream(data);
      this.callback = callback;
    }

    void arm() {
      armed = true;
    }

    @Override
    public int read() throws IOException {
      maybeRun();
      return data.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      maybeRun();
      return data.read(b, off, len);
    }

    private void maybeRun() throws IOException {
      if (armed && !ran) {
        ran = true;
        callback.run();
      }
    }
  }

  private File tempFile(byte[] contents) throws IOException {
    File file = File.createTempFile("ByteStreamsReusableBuffersTest", ".bin");
    file.deleteOnExit();
    Files.write(contents, file);
    return file;
  }

  // Flag

  public void testFlagMatchesProperty() {
    assertEquals(
        Boolean.parseBoolean(System.getProperty(TransferBuffer.PROPERTY, "false")),
        TransferBuffer.ENABLED);
    assertEquals(!TransferBuffer.ENABLED, TransferBuffer.bypassesCacheForTesting());
  }

  // Trusted-type rule

  public void testTrustedTypes() throws IOException {
    assertTrue(TransferBuffer.isTrustedSource(new ByteArrayInputStream(new byte[1])));
    assertFalse(TransferBuffer.isTrustedSource(new RecordingInputStream(new byte[1])));
    assertFalse(
        TransferBuffer.isTrustedSource(
            new BufferedInputStream(new ByteArrayInputStream(new byte[1]))));
    assertFalse(TransferBuffer.isTrustedSource(new ChunkedInputStream(new byte[1], 0)));
    assertTrue(
        TransferBuffer.isTrustedSource(
            new GZIPInputStream(new ByteArrayInputStream(gzip(new byte[1])))));
    File file = tempFile(new byte[1]);
    try (FileInputStream in = new FileInputStream(file)) {
      assertTrue(TransferBuffer.isTrustedSource(in));
    }
    try (FileOutputStream out = new FileOutputStream(file)) {
      assertTrue(TransferBuffer.isTrustedSink(out));
    }
    assertTrue(TransferBuffer.isTrustedSink(new ByteArrayOutputStream()));
    assertFalse(TransferBuffer.isTrustedSink(new RecordingOutputStream()));
    assertFalse(
        TransferBuffer.isTrustedSink(new BufferedOutputStream(new ByteArrayOutputStream())));
    if (TransferBuffer.ENABLED) {
      // Private JDK classes, resolved only when the cache is on.
      File zip = zipFile(new byte[100]);
      try (ZipFile zipFile = new ZipFile(zip)) {
        for (ZipEntry entry : Collections.list(zipFile.entries())) {
          try (InputStream in = zipFile.getInputStream(entry)) {
            assertTrue(entry.getName(), TransferBuffer.isTrustedSource(in));
          }
        }
      }
    }
  }

  private File zipFile(byte[] contents) throws IOException {
    File file = File.createTempFile("ByteStreamsReusableBuffersTest", ".zip");
    file.deleteOnExit();
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
      ZipEntry deflated = new ZipEntry("deflated");
      out.putNextEntry(deflated);
      out.write(contents);
      out.closeEntry();
      ZipEntry stored = new ZipEntry("stored");
      stored.setMethod(ZipEntry.STORED);
      stored.setSize(contents.length);
      java.util.zip.CRC32 crc = new java.util.zip.CRC32();
      crc.update(contents, 0, contents.length);
      stored.setCrc(crc.getValue());
      out.putNextEntry(stored);
      out.write(contents);
      out.closeEntry();
    }
    return file;
  }

  // Correctness against the upstream algorithm

  private static int[] interestingSizes(Random random) {
    int[] fixed = {
      0,
      1,
      2,
      100,
      SIZE - 2,
      SIZE - 1,
      SIZE,
      SIZE + 1,
      SIZE + 2,
      2 * SIZE - 1,
      2 * SIZE,
      2 * SIZE + 1,
      3 * SIZE,
      100_000
    };
    int[] sizes = Arrays.copyOf(fixed, fixed.length + 30);
    for (int i = fixed.length; i < sizes.length; i++) {
      sizes[i] = i % 2 == 0 ? random.nextInt(4 * SIZE) : SIZE + random.nextInt(65) - 32;
    }
    return sizes;
  }

  public void testCopy_matchesReference_randomSizes() throws IOException {
    Random random = new Random(42);
    for (int size : interestingSizes(random)) {
      byte[] data = randomNonZeroBytes(random, size);
      String message = "size " + size;

      ByteArrayOutputStream expected = new ByteArrayOutputStream();
      assertEquals(size, referenceCopy(new ChunkedInputStream(data, size), expected));
      assertThat(expected.toByteArray()).isEqualTo(data);

      // trusted -> trusted
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      assertEquals(message, size, ByteStreams.copy(new ByteArrayInputStream(data), out));
      assertThat(out.toByteArray()).isEqualTo(data);
      assertReleasedAndCleared();

      assertEquals(
          message,
          size,
          ByteStreams.copy(new ByteArrayInputStream(data), ByteStreams.nullOutputStream()));
      assertReleasedAndCleared();

      out = new ByteArrayOutputStream();
      assertEquals(
          message,
          size,
          ByteStreams.copy(new GZIPInputStream(new ByteArrayInputStream(gzip(data))), out));
      assertThat(out.toByteArray()).isEqualTo(data);
      assertReleasedAndCleared();

      // untrusted on either side
      RecordingOutputStream recordingOut = new RecordingOutputStream();
      assertEquals(
          message, size, ByteStreams.copy(new ChunkedInputStream(data, size), recordingOut));
      assertThat(recordingOut.toByteArray()).isEqualTo(data);
      out = new ByteArrayOutputStream();
      assertEquals(message, size, ByteStreams.copy(new RecordingInputStream(data), out));
      assertThat(out.toByteArray()).isEqualTo(data);
      assertReleasedAndCleared();
    }
  }

  public void testCopy_files() throws IOException {
    Random random = new Random(7);
    for (int size : new int[] {0, 1, SIZE - 1, SIZE, SIZE + 1, 50_000}) {
      byte[] data = randomNonZeroBytes(random, size);
      File source = tempFile(data);
      File target = File.createTempFile("ByteStreamsReusableBuffersTest", ".out");
      target.deleteOnExit();
      try (FileInputStream in = new FileInputStream(source);
          FileOutputStream out = new FileOutputStream(target)) {
        assertEquals(size, ByteStreams.copy(in, out));
      }
      assertThat(Files.toByteArray(target)).isEqualTo(data);
      assertReleasedAndCleared();

      File zip = zipFile(data);
      try (ZipFile zipFile = new ZipFile(zip)) {
        for (ZipEntry entry : Collections.list(zipFile.entries())) {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          try (InputStream in = zipFile.getInputStream(entry)) {
            assertEquals(size, ByteStreams.copy(in, out));
          }
          assertThat(out.toByteArray()).isEqualTo(data);
          assertReleasedAndCleared();
        }
      }
    }
  }

  // Reuse, and no reuse

  public void testCopy_reusesCachedBufferOnlyWhenEnabled() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(1), 3000);
    ByteStreams.copy(new ByteArrayInputStream(data), new ByteArrayOutputStream());
    assertCacheState();
    byte[] first = TransferBuffer.cachedBufferForTesting();
    ByteStreams.copy(new ByteArrayInputStream(data), new ByteArrayOutputStream());
    assertSame(first, TransferBuffer.cachedBufferForTesting());
    assertReleasedAndCleared();
  }

  public void testCopy_untrustedStreamsNeverSeeCachedBuffer() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(2), 3 * SIZE + 17);
    // Populate the cache (when enabled).
    ByteStreams.copy(new ByteArrayInputStream(data), new ByteArrayOutputStream());
    byte[] cached = TransferBuffer.cachedBufferForTesting();

    List<Set<byte[]>> seen = new ArrayList<>();
    RecordingInputStream in1 = new RecordingInputStream(data);
    ByteStreams.copy(in1, new ByteArrayOutputStream());
    seen.add(in1.seen);

    RecordingOutputStream out2 = new RecordingOutputStream();
    ByteStreams.copy(new ByteArrayInputStream(data), out2);
    seen.add(out2.seen);

    RecordingInputStream in3 = new RecordingInputStream(data);
    // BufferedInputStream passes large reads straight through to the stream it wraps.
    ByteStreams.copy(new BufferedInputStream(in3, 16), ByteStreams.nullOutputStream());
    seen.add(in3.seen);

    RecordingOutputStream out4 = new RecordingOutputStream();
    // BufferedOutputStream passes large writes straight through to the stream it wraps.
    try (OutputStream buffered = new BufferedOutputStream(out4, 16)) {
      ByteStreams.copy(new ByteArrayInputStream(data), buffered);
    }
    seen.add(out4.seen);

    // ByteProcessor is always user code; readBytes keeps allocating.
    final Set<byte[]> processorSeen =
        Collections.newSetFromMap(new IdentityHashMap<byte[], Boolean>());
    ByteStreams.readBytes(
        new ByteArrayInputStream(data),
        new ByteProcessor<Void>() {
          @Override
          public boolean processBytes(byte[] buf, int off, int len) {
            processorSeen.add(buf);
            return true;
          }

          @Override
          public Void getResult() {
            return null;
          }
        });
    seen.add(processorSeen);

    for (Set<byte[]> arrays : seen) {
      assertThat(arrays).isNotEmpty();
      if (cached != null) {
        assertFalse(arrays.contains(cached));
      }
      for (byte[] array : arrays) {
        assertNotSame(array, TransferBuffer.cachedBufferForTesting());
      }
    }
    assertReleasedAndCleared();
  }

  public void testCopy_flagOffNeverCaches() throws IOException {
    if (TransferBuffer.ENABLED) {
      return;
    }
    for (int i = 0; i < 10; i++) {
      ByteStreams.copy(new ByteArrayInputStream(new byte[SIZE * 2]), new ByteArrayOutputStream());
    }
    assertNull(TransferBuffer.cachedBufferForTesting());
    assertFalse(TransferBuffer.isInUseForTesting());
  }

  // Clearing

  public void testCopy_clearsUsedRangeAfterReturn() throws IOException {
    Random random = new Random(3);
    for (int size : new int[] {1, 5000, SIZE, 20_000}) {
      ByteStreams.copy(
          new ByteArrayInputStream(randomNonZeroBytes(random, size)), new ByteArrayOutputStream());
      assertReleasedAndCleared();
      assertCacheState();
    }
  }

  public void testCopy_clearsBufferWhenSinkThrows() throws IOException {
    File target = File.createTempFile("ByteStreamsReusableBuffersTest", ".out");
    target.deleteOnExit();
    FileOutputStream closed = new FileOutputStream(target);
    closed.close();
    byte[] data = randomNonZeroBytes(new Random(4), 5000);
    assertThrows(IOException.class, () -> ByteStreams.copy(new ByteArrayInputStream(data), closed));
    assertReleasedAndCleared();
    assertCacheState();
  }

  public void testCopy_clearsBufferWhenSourceThrowsMidCopy() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(5), 100_000);
    byte[] compressed = gzip(data);
    InputStream failing =
        new FilterInputStreamThatFailsAfter(
            new ByteArrayInputStream(compressed), compressed.length / 2);
    GZIPInputStream in = new GZIPInputStream(failing, 512);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    IOException e = assertThrows(IOException.class, () -> ByteStreams.copy(in, out));
    assertThat(e).hasMessageThat().isEqualTo("injected failure");
    // Some data was copied through the buffer before the failure.
    assertThat(out.size()).isGreaterThan(SIZE);
    assertReleasedAndCleared();
    assertCacheState();
  }

  private static final class FilterInputStreamThatFailsAfter extends java.io.FilterInputStream {
    private long remaining;

    FilterInputStreamThatFailsAfter(InputStream in, long failAfter) {
      super(in);
      this.remaining = failAfter;
    }

    @Override
    public int read() throws IOException {
      check();
      remaining--;
      return super.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      check();
      int n = super.read(b, off, (int) Math.min(len, remaining));
      remaining -= Math.max(n, 0);
      return n;
    }

    private void check() throws IOException {
      if (remaining <= 0) {
        throw new IOException("injected failure");
      }
    }
  }

  // Re-entrancy

  /**
   * Copies {@code depth} levels deep: each level copies a GZIPInputStream (trusted) over a user
   * stream whose read runs the next level while the outer level holds the buffer.
   */
  private static void nestedCopy(int depth, Random random, List<String> failures)
      throws IOException {
    byte[] data = randomNonZeroBytes(random, 2 * SIZE + random.nextInt(SIZE));
    CallbackInputStream user =
        new CallbackInputStream(
            gzip(data),
            () -> {
              if (TransferBuffer.isInUseForTesting() != reuseExpected()) {
                failures.add("inUse wrong before nested call at depth " + depth);
              }
              if (depth > 1) {
                nestedCopy(depth - 1, random, failures);
              }
              // A nested call that took the fallback path must not reset the outer flag.
              if (TransferBuffer.isInUseForTesting() != reuseExpected()) {
                failures.add("inUse wrong after nested call at depth " + depth);
              }
            });
    GZIPInputStream in = new GZIPInputStream(user, 64);
    user.arm();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    long copied = ByteStreams.copy(in, out);
    if (!user.ran) {
      failures.add("callback did not run at depth " + depth);
    }
    if (copied != data.length || !Arrays.equals(out.toByteArray(), data)) {
      failures.add("wrong data at depth " + depth);
    }
  }

  public void testCopy_reentrantAtSeveralDepths() throws IOException {
    for (int depth : new int[] {1, 2, 3, 5, 8}) {
      List<String> failures = new ArrayList<>();
      nestedCopy(depth, new Random(depth), failures);
      assertThat(failures).isEmpty();
      assertReleasedAndCleared();
    }
  }

  public void testCopy_reentrantThroughUntrustedOverrides() throws IOException {
    // An untrusted outer copy whose streams call back into ByteStreams on every read and write.
    byte[] data = randomNonZeroBytes(new Random(6), 3 * SIZE);
    List<String> failures = new ArrayList<>();
    InputStream in =
        new ChunkedInputStream(data, 6) {
          @Override
          public int read(byte[] b, int off, int len) {
            try {
              byte[] inner = randomNonZeroBytes(new Random(len), 100 + len % 9000);
              ByteArrayOutputStream innerOut = new ByteArrayOutputStream();
              ByteStreams.copy(new ByteArrayInputStream(inner), innerOut);
              if (!Arrays.equals(inner, innerOut.toByteArray())) {
                failures.add("inner copy");
              }
            } catch (IOException e) {
              failures.add(e.toString());
            }
            return super.read(b, off, len);
          }
        };
    OutputStream out =
        new ByteArrayOutputStream() {
          @Override
          public synchronized void write(byte[] b, int off, int len) {
            try {
              byte[] inner = randomNonZeroBytes(new Random(off), 1 + len % 20_000);
              if (ByteStreams.exhaust(new ByteArrayInputStream(inner)) != inner.length) {
                failures.add("inner exhaust");
              }
            } catch (IOException e) {
              failures.add(e.toString());
            }
            super.write(b, off, len);
          }
        };
    assertEquals(data.length, ByteStreams.copy(in, out));
    assertThat(((ByteArrayOutputStream) out).toByteArray()).isEqualTo(data);
    assertThat(failures).isEmpty();
    assertReleasedAndCleared();
  }

  public void testReentrancyFlag_resetAfterException() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(8), 3 * SIZE);
    CallbackInputStream user =
        new CallbackInputStream(
            gzip(data),
            () -> {
              assertEquals(reuseExpected(), TransferBuffer.isInUseForTesting());
              throw new IOException("from callback");
            });
    GZIPInputStream in = new GZIPInputStream(user, 64);
    user.arm();
    IOException e =
        assertThrows(IOException.class, () -> ByteStreams.copy(in, new ByteArrayOutputStream()));
    assertThat(e).hasMessageThat().isEqualTo("from callback");
    assertReleasedAndCleared();
    // The thread can use the cache again afterwards.
    ByteStreams.copy(new ByteArrayInputStream(data), new ByteArrayOutputStream());
    assertCacheState();
    assertReleasedAndCleared();
  }

  // Threads

  public void testCopy_concurrentPlatformThreads() throws Exception {
    int threads = 8;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<byte[]>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        long seed = t;
        futures.add(
            executor.submit(() -> {
              Random random = new Random(seed);
              for (int i = 0; i < 200; i++) {
                byte[] data = randomNonZeroBytes(random, random.nextInt(3 * SIZE));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                InputStream in =
                    i % 3 == 0
                        ? new GZIPInputStream(new ByteArrayInputStream(gzip(data)))
                        : new ByteArrayInputStream(data);
                assertEquals(data.length, ByteStreams.copy(in, out));
                assertThat(out.toByteArray()).isEqualTo(data);
                assertReleasedAndCleared();
              }
              assertCacheState();
              // Keep the pool's threads busy so that each task runs on its own thread.
              Thread.sleep(50);
              return TransferBuffer.cachedBufferForTesting();
            }));
      }
      Set<byte[]> buffers = Collections.newSetFromMap(new IdentityHashMap<byte[], Boolean>());
      for (Future<byte[]> future : futures) {
        byte[] buffer = future.get(60, TimeUnit.SECONDS);
        if (buffer != null) {
          buffers.add(buffer);
        }
      }
      // One buffer per thread, never shared between threads.
      assertEquals(reuseExpected() ? threads : 0, buffers.size());
    } finally {
      executor.shutdownNow();
    }
  }

  public void testIsolationBetweenThreads() throws Exception {
    byte[] secret = randomNonZeroBytes(new Random(9), 5000);
    ByteStreams.copy(new ByteArrayInputStream(secret), new ByteArrayOutputStream());
    byte[] mine = TransferBuffer.cachedBufferForTesting();
    assertReleasedAndCleared();
    byte[][] theirs = new byte[1][];
    Thread other =
        new Thread(() -> {
          try {
            warmUp();
          } catch (IOException e) {
            throw new AssertionError(e);
          }
          theirs[0] = TransferBuffer.cachedBufferForTesting();
        });
    other.start();
    other.join();
    if (reuseExpected()) {
      assertNotNull(mine);
      assertNotNull(theirs[0]);
      assertNotSame(mine, theirs[0]);
    } else {
      assertNull(mine);
      assertNull(theirs[0]);
    }
  }

  public void testFirstUseOnThreadDoesNotCache() throws Exception {
    List<String> failures = new ArrayList<>();
    Thread thread =
        new Thread(() -> {
          try {
            byte[] data = randomNonZeroBytes(new Random(17), 5000);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteStreams.copy(new ByteArrayInputStream(data), out);
            if (!Arrays.equals(data, out.toByteArray())) {
              failures.add("first copy data");
            }
            if (TransferBuffer.cachedBufferForTesting() != null) {
              failures.add("cached after first use");
            }
            out.reset();
            ByteStreams.copy(new ByteArrayInputStream(data), out);
            if (!Arrays.equals(data, out.toByteArray())) {
              failures.add("second copy data");
            }
            if ((TransferBuffer.cachedBufferForTesting() != null) != reuseExpected()) {
              failures.add("cache state after second use");
            }
            if (TransferBuffer.isInUseForTesting()) {
              failures.add("in use after return");
            }
          } catch (IOException e) {
            failures.add(e.toString());
          }
        });
    thread.start();
    thread.join();
    assertThat(failures).isEmpty();
  }

  @SuppressWarnings("unchecked")
  private static ExecutorService newVirtualThreadPerTaskExecutorOrNull() {
    try {
      return (ExecutorService)
          Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
    } catch (ReflectiveOperationException e) {
      return null; // before Java 21
    }
  }

  private static boolean isVirtual(Thread thread) throws ReflectiveOperationException {
    return (boolean) Thread.class.getMethod("isVirtual").invoke(thread);
  }

  public void testCopy_virtualThreadsBypassCache() throws Exception {
    ExecutorService executor = newVirtualThreadPerTaskExecutorOrNull();
    if (executor == null) {
      return;
    }
    try {
      List<Future<Void>> futures = new ArrayList<>();
      for (int t = 0; t < 500; t++) {
        long seed = t;
        futures.add(
            executor.submit(
                (Callable<Void>)
                    () -> {
                      assertTrue(isVirtual(Thread.currentThread()));
                      assertTrue(TransferBuffer.bypassesCacheForTesting());
                      Random random = new Random(seed);
                      byte[] data = randomNonZeroBytes(random, random.nextInt(3 * SIZE));
                      ByteArrayOutputStream out = new ByteArrayOutputStream();
                      assertEquals(
                          data.length, ByteStreams.copy(new ByteArrayInputStream(data), out));
                      assertThat(out.toByteArray()).isEqualTo(data);
                      List<String> failures = new ArrayList<>();
                      nestedCopy(3, random, failures);
                      assertThat(failures).isEmpty();
                      assertNull(TransferBuffer.cachedBufferForTesting());
                      assertFalse(TransferBuffer.isInUseForTesting());
                      return null;
                    }));
      }
      for (Future<Void> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  // Tier 1: exhaust and contentEquals

  public void testExhaust_matchesReference_randomSizes() throws IOException {
    Random random = new Random(11);
    for (int size : interestingSizes(random)) {
      byte[] data = randomNonZeroBytes(random, size);
      assertEquals(size, ByteStreams.exhaust(new ByteArrayInputStream(data)));
      assertReleasedAndCleared();
      assertCacheState();
      assertEquals(
          size, ByteStreams.exhaust(new GZIPInputStream(new ByteArrayInputStream(gzip(data)))));
      assertReleasedAndCleared();
      RecordingInputStream untrusted = new RecordingInputStream(data);
      assertEquals(size, ByteStreams.exhaust(untrusted));
      assertFalse(untrusted.seen.contains(TransferBuffer.cachedBufferForTesting()));
      ByteArrayInputStream partlyRead = new ByteArrayInputStream(data);
      int skipped = size / 3;
      assertEquals(skipped, partlyRead.skip(skipped));
      assertEquals(size - skipped, ByteStreams.exhaust(partlyRead));
      assertReleasedAndCleared();
    }
  }

  public void testExhaust_clearsBufferWhenSourceThrowsMidRead() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(12), 100_000);
    byte[] compressed = gzip(data);
    GZIPInputStream in =
        new GZIPInputStream(
            new FilterInputStreamThatFailsAfter(
                new ByteArrayInputStream(compressed), compressed.length / 2),
            512);
    assertThrows(IOException.class, () -> ByteStreams.exhaust(in));
    assertReleasedAndCleared();
  }

  public void testContentEquals_matchesReference() throws IOException {
    Random random = new Random(13);
    for (int size : interestingSizes(random)) {
      byte[] data = randomNonZeroBytes(random, size);
      byte[] copy = data.clone();
      assertTrue(ByteSource.wrap(data).contentEquals(ByteSource.wrap(copy)));
      assertReleasedAndCleared();
      assertCacheState();
      for (int position : new int[] {0, size / 2, size - 1, SIZE - 1, SIZE, SIZE + 1}) {
        if (position < 0 || position >= size) {
          continue;
        }
        byte[] different = data.clone();
        different[position]++;
        assertFalse(
            "size " + size + ", position " + position,
            ByteSource.wrap(data).contentEquals(ByteSource.wrap(different)));
        assertReleasedAndCleared();
      }
      if (size > 0) {
        byte[] shorter = Arrays.copyOf(data, size - 1);
        assertFalse(ByteSource.wrap(data).contentEquals(ByteSource.wrap(shorter)));
        assertFalse(ByteSource.wrap(shorter).contentEquals(ByteSource.wrap(data)));
        assertReleasedAndCleared();
      }
      File file = tempFile(data);
      assertTrue(Files.asByteSource(file).contentEquals(ByteSource.wrap(data)));
      assertReleasedAndCleared();
    }
  }

  public void testContentEquals_untrustedSourcesNeverSeeCachedBuffer() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(14), 3 * SIZE + 5);
    assertTrue(ByteSource.wrap(data).contentEquals(ByteSource.wrap(data.clone())));
    byte[] cached = TransferBuffer.cachedBufferForTesting();
    RecordingInputStream recording = new RecordingInputStream(data);
    ByteSource untrusted =
        new ByteSource() {
          @Override
          public InputStream openStream() {
            return recording;
          }
        };
    assertTrue(ByteSource.wrap(data).contentEquals(untrusted));
    assertThat(recording.seen).isNotEmpty();
    if (cached != null) {
      assertFalse(recording.seen.contains(cached));
    }
    assertReleasedAndCleared();
  }

  public void testContentEquals_reentrantInsideCopy() throws IOException {
    byte[] data = randomNonZeroBytes(new Random(15), 3 * SIZE);
    byte[] inner = randomNonZeroBytes(new Random(16), 2 * SIZE + 3);
    List<String> failures = new ArrayList<>();
    CallbackInputStream user =
        new CallbackInputStream(
            gzip(data),
            () -> {
              if (!ByteSource.wrap(inner).contentEquals(ByteSource.wrap(inner.clone()))) {
                failures.add("contentEquals");
              }
              if (ByteStreams.exhaust(new ByteArrayInputStream(inner)) != inner.length) {
                failures.add("exhaust");
              }
              if (TransferBuffer.isInUseForTesting() != reuseExpected()) {
                failures.add("outer flag reset by nested call");
              }
            });
    GZIPInputStream in = new GZIPInputStream(user, 64);
    user.arm();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    assertEquals(data.length, ByteStreams.copy(in, out));
    assertThat(out.toByteArray()).isEqualTo(data);
    assertTrue(user.ran);
    assertThat(failures).isEmpty();
    assertReleasedAndCleared();
  }

  // Unchanged methods keep working

  public void testSkipFully_unchanged() throws IOException {
    Random random = new Random(10);
    for (int size : interestingSizes(random)) {
      byte[] data = randomNonZeroBytes(random, size);
      int skip = size == 0 ? 0 : random.nextInt(size + 1);
      InputStream in = new ChunkedInputStream(data, size);
      ByteStreams.skipFully(in, skip);
      assertThat(ByteStreams.toByteArray(in)).isEqualTo(Arrays.copyOfRange(data, skip, size));
      assertReleasedAndCleared();
    }
  }

  public void testCopy_stringData() throws IOException {
    byte[] data = "hello, reusable buffers".getBytes(UTF_8);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteStreams.copy(new ByteArrayInputStream(data), out);
    assertEquals("hello, reusable buffers", new String(out.toByteArray(), UTF_8));
    assertReleasedAndCleared();
  }
}
