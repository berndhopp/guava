/*
 * Copyright (C) 2026 The Guava Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.common.io;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullUnmarked;

/**
 * Tests for {@link ReusableBuffers}. The reuse-specific assertions only apply when the JVM was
 * started with {@code -Dguava.io.enable_thread_local_reusable_buffers=true}; the correctness
 * assertions apply in both modes.
 */
@NullUnmarked
public class ReusableBuffersTest extends IoTestCase {

  private static final boolean ENABLED = ReusableBuffers.isEnabled();

  @Override
  protected void setUp() throws Exception {
    super.setUp();
    drain();
  }

  /** Empties the calling thread's cache so that each test starts from a known state. */
  private static void drain() {
    while (ReusableBuffers.cachedBufferCount() > 0) {
      ReusableBuffers.acquire();
    }
  }

  public void testAcquire_returnsFullSizeBuffer() {
    byte[] buffer = ReusableBuffers.acquire();
    assertThat(buffer).hasLength(8192);
    ReusableBuffers.release(buffer);
  }

  public void testReleaseThenAcquire() {
    byte[] first = ReusableBuffers.acquire();
    ReusableBuffers.release(first);
    byte[] second = ReusableBuffers.acquire();
    if (ENABLED) {
      assertThat(second).isSameInstanceAs(first);
    } else {
      assertThat(second).isNotSameInstanceAs(first);
    }
    ReusableBuffers.release(second);
  }

  public void testBufferInUse_isNeverHandedOutAgain() {
    byte[] a = ReusableBuffers.acquire();
    ReusableBuffers.release(a);
    byte[] outer = ReusableBuffers.acquire();
    byte[] nested1 = ReusableBuffers.acquire();
    byte[] nested2 = ReusableBuffers.acquire();
    assertThat(nested1).isNotSameInstanceAs(outer);
    assertThat(nested2).isNotSameInstanceAs(outer);
    assertThat(nested2).isNotSameInstanceAs(nested1);
    ReusableBuffers.release(nested2);
    ReusableBuffers.release(nested1);
    ReusableBuffers.release(outer);
    // Only a bounded number of buffers is retained per thread.
    assertThat(ReusableBuffers.cachedBufferCount()).isEqualTo(ENABLED ? 2 : 0);
  }

  public void testDoubleRelease_doesNotDuplicateBuffer() {
    byte[] buffer = ReusableBuffers.acquire();
    ReusableBuffers.release(buffer);
    ReusableBuffers.release(buffer);
    byte[] first = ReusableBuffers.acquire();
    byte[] second = ReusableBuffers.acquire();
    assertThat(second).isNotSameInstanceAs(first);
  }

  public void testBuffersAreNotSharedBetweenThreads() throws Exception {
    byte[] mine = ReusableBuffers.acquire();
    ReusableBuffers.release(mine);
    AtomicReference<byte[]> theirs = new AtomicReference<>();
    Thread thread =
        new Thread(
            () -> {
              byte[] buffer = ReusableBuffers.acquire();
              theirs.set(buffer);
              ReusableBuffers.release(buffer);
            });
    thread.start();
    thread.join();
    assertThat(theirs.get()).isNotSameInstanceAs(mine);
  }

  public void testVirtualThreads_neverCache() throws Exception {
    Method startVirtualThread;
    try {
      startVirtualThread = Thread.class.getMethod("startVirtualThread", Runnable.class);
    } catch (NoSuchMethodException e) {
      return; // Java < 21
    }
    AtomicReference<Integer> cached = new AtomicReference<>();
    AtomicReference<Boolean> reused = new AtomicReference<>();
    Runnable task =
        () -> {
          byte[] first = ReusableBuffers.acquire();
          ReusableBuffers.release(first);
          byte[] second = ReusableBuffers.acquire();
          ReusableBuffers.release(second);
          reused.set(first == second);
          cached.set(ReusableBuffers.cachedBufferCount());
        };
    Thread thread = (Thread) startVirtualThread.invoke(null, task);
    thread.join();
    assertThat(reused.get()).isFalse();
    assertThat(cached.get()).isEqualTo(0);
  }

  public void testCopy_releasesBufferAndProducesCorrectOutputRepeatedly() throws IOException {
    for (int size : new int[] {0, 1, 100, 8191, 8192, 8193, 50_000}) {
      for (int round = 0; round < 3; round++) {
        byte[] expected = newPreFilledByteArray(round, size);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ByteStreams.copy(new ByteArrayInputStream(expected), out)).isEqualTo(size);
        assertThat(out.toByteArray()).isEqualTo(expected);
      }
    }
    assertThat(ReusableBuffers.cachedBufferCount()).isEqualTo(ENABLED ? 1 : 0);
  }

  public void testCopy_releasesBufferWhenStreamThrows() {
    InputStream failing =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("expected");
          }
        };
    assertThrows(
        IOException.class, () -> ByteStreams.copy(failing, new ByteArrayOutputStream()));
    assertThat(ReusableBuffers.cachedBufferCount()).isEqualTo(ENABLED ? 1 : 0);
  }

  /** A stream whose {@code read} itself uses {@code ByteStreams} must not corrupt the outer copy. */
  public void testNestedCopy_onSameThread() throws IOException {
    byte[] inner = newPreFilledByteArray(7, 20_000);
    byte[] outer = newPreFilledByteArray(3, 30_000);
    InputStream nesting =
        new ByteArrayInputStream(outer) {
          @Override
          public synchronized int read(byte[] b, int off, int len) {
            try {
              ByteArrayOutputStream sink = new ByteArrayOutputStream();
              ByteStreams.copy(new ByteArrayInputStream(inner), sink);
              assertThat(sink.toByteArray()).isEqualTo(inner);
              assertThat(ByteStreams.exhaust(new ByteArrayInputStream(inner))).isEqualTo(20_000);
              assertThat(
                      ByteSource.wrap(inner).contentEquals(ByteSource.wrap(inner.clone())))
                  .isTrue();
            } catch (IOException e) {
              throw new AssertionError(e);
            }
            return super.read(b, off, len);
          }
        };
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteStreams.copy(nesting, out);
    assertThat(out.toByteArray()).isEqualTo(outer);
  }

  /** A sink that writes through {@code ByteStreams} while the outer copy still holds its buffer. */
  public void testNestedCopy_fromOutputStream() throws IOException {
    byte[] data = newPreFilledByteArray(20_000);
    ByteArrayOutputStream result = new ByteArrayOutputStream();
    OutputStream nesting =
        new OutputStream() {
          @Override
          public void write(int b) {
            throw new AssertionError();
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            ByteStreams.copy(new ByteArrayInputStream(b, off, len), result);
          }
        };
    ByteStreams.copy(new ByteArrayInputStream(data), nesting);
    assertThat(result.toByteArray()).isEqualTo(data);
  }

  public void testContentEquals_repeatedly() throws IOException {
    byte[] a = newPreFilledByteArray(20_000);
    byte[] b = a.clone();
    byte[] c = a.clone();
    c[19_999]++;
    for (int i = 0; i < 3; i++) {
      assertThat(ByteSource.wrap(a).contentEquals(ByteSource.wrap(b))).isTrue();
      assertThat(ByteSource.wrap(a).contentEquals(ByteSource.wrap(c))).isFalse();
      assertThat(ByteSource.wrap(a).contentEquals(ByteSource.wrap(new byte[100]))).isFalse();
    }
    assertThat(ReusableBuffers.cachedBufferCount()).isEqualTo(ENABLED ? 2 : 0);
  }

  public void testReadBytes_repeatedly() throws IOException {
    byte[] data = newPreFilledByteArray(20_000);
    for (int i = 0; i < 3; i++) {
      ByteArrayOutputStream seen = new ByteArrayOutputStream();
      ByteStreams.readBytes(
          new ByteArrayInputStream(data),
          new ByteProcessor<Void>() {
            @Override
            public boolean processBytes(byte[] buf, int off, int len) {
              seen.write(buf, off, len);
              return true;
            }

            @Override
            public Void getResult() {
              return null;
            }
          });
      assertThat(seen.toByteArray()).isEqualTo(data);
    }
  }

  public void testManyThreads_concurrentCopies() throws Exception {
    int threads = 16;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread[] workers = new Thread[threads];
    for (int t = 0; t < threads; t++) {
      int seed = t;
      workers[t] =
          new Thread(
              () -> {
                try {
                  byte[] expected = newPreFilledByteArray(seed, 30_000 + seed);
                  for (int i = 0; i < 200; i++) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    ByteStreams.copy(new ByteArrayInputStream(expected), out);
                    assertThat(out.toByteArray()).isEqualTo(expected);
                  }
                } catch (Throwable e) {
                  failure.compareAndSet(null, e);
                }
              });
      workers[t].start();
    }
    for (Thread worker : workers) {
      worker.join();
    }
    assertThat(failure.get()).isNull();
  }
}
