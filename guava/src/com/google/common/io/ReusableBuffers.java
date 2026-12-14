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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.annotations.GwtIncompatible;
import com.google.common.annotations.J2ktIncompatible;
import com.google.common.annotations.VisibleForTesting;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.SoftReference;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread cache of the transfer buffers used by {@link ByteStreams}, so that repeated calls on
 * the same thread do not allocate a fresh 8 KiB array every time.
 *
 * <p>Reuse is <b>disabled by default</b>. It is enabled by setting the system property {@value
 * #ENABLED_PROPERTY} to {@code true} before this class is initialized.
 *
 * <p>Design notes:
 *
 * <ul>
 *   <li>The thread-local value is a {@code SoftReference<byte[][]>}. It refers only to JDK types,
 *       so it never pins Guava's class loader, and the garbage collector is free to reclaim the
 *       buffers of idle threads under memory pressure.
 *   <li>A buffer is removed from its slot while it is in use. A nested call on the same thread (for
 *       example, an {@code InputStream} whose {@code read} itself calls {@link ByteStreams#copy})
 *       therefore never sees a buffer that an outer call is still using; it takes the second slot
 *       or falls back to a fresh allocation.
 *   <li>Virtual threads never cache: they are numerous and short-lived, so a per-thread buffer
 *       would cost memory without being reused.
 *   <li>Every caller must pair {@link #acquire} with {@link #release} in a {@code finally} block.
 *       A buffer that is not released is simply garbage collected, exactly as before.
 * </ul>
 */
@J2ktIncompatible
@GwtIncompatible
final class ReusableBuffers {
  static final String ENABLED_PROPERTY = "guava.io.enable_thread_local_reusable_buffers";

  /** Enough for {@code ByteStreams.contentsEqual}, or for one level of nesting. */
  private static final int SLOTS = 2;

  private static final boolean ENABLED = readEnabledProperty();

  private static final @Nullable MethodHandle IS_VIRTUAL = findIsVirtual();

  private static final ThreadLocal<@Nullable SoftReference<byte[][]>> CACHE = new ThreadLocal<>();

  /**
   * Returns a buffer of {@code ByteStreams.BUFFER_SIZE} bytes with unspecified contents. The
   * caller must pass it to {@link #release} when done and must not use it afterwards.
   */
  static byte[] acquire() {
    if (ENABLED && !isVirtual(Thread.currentThread())) {
      SoftReference<byte[][]> ref = CACHE.get();
      byte[][] slots = (ref == null) ? null : ref.get();
      if (slots != null) {
        for (int i = 0; i < SLOTS; i++) {
          byte[] buffer = slots[i];
          if (buffer != null) {
            slots[i] = null;
            return buffer;
          }
        }
      }
    }
    return ByteStreams.createBuffer();
  }

  /** Makes {@code buffer} available to later {@link #acquire} calls on the current thread. */
  static void release(byte[] buffer) {
    checkNotNull(buffer);
    if (!ENABLED || isVirtual(Thread.currentThread())) {
      return;
    }
    SoftReference<byte[][]> ref = CACHE.get();
    byte[][] slots = (ref == null) ? null : ref.get();
    if (slots == null) {
      slots = new byte[SLOTS][];
      CACHE.set(new SoftReference<>(slots));
    }
    int free = -1;
    for (int i = 0; i < SLOTS; i++) {
      if (slots[i] == buffer) {
        return; // already released; never hand out the same array twice
      }
      if (slots[i] == null && free == -1) {
        free = i;
      }
    }
    if (free != -1) {
      slots[free] = buffer;
    }
  }

  @VisibleForTesting
  static boolean isEnabled() {
    return ENABLED;
  }

  /** Returns how many buffers are currently cached for the calling thread. */
  @VisibleForTesting
  static int cachedBufferCount() {
    SoftReference<byte[][]> ref = CACHE.get();
    byte[][] slots = (ref == null) ? null : ref.get();
    int count = 0;
    if (slots != null) {
      for (byte[] buffer : slots) {
        if (buffer != null) {
          count++;
        }
      }
    }
    return count;
  }

  private static boolean readEnabledProperty() {
    try {
      // TEST ONLY, not for upstream: default to enabled so CI runs every test with reuse on.
      return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
    } catch (SecurityException e) {
      return false;
    }
  }

  private static boolean isVirtual(Thread thread) {
    if (IS_VIRTUAL == null) {
      return false;
    }
    try {
      return (boolean) IS_VIRTUAL.invokeExact(thread);
    } catch (Throwable t) {
      return true; // can't tell; be conservative and don't cache
    }
  }

  /** {@code Thread.isVirtual()} exists only on Java 21+. */
  private static @Nullable MethodHandle findIsVirtual() {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(Thread.class, "isVirtual", MethodType.methodType(boolean.class));
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private ReusableBuffers() {}
}
