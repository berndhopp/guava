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

import static java.lang.Boolean.parseBoolean;
import static java.lang.Math.min;
import static java.lang.invoke.MethodType.methodType;

import com.google.common.annotations.GwtIncompatible;
import com.google.common.annotations.J2ktIncompatible;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.SoftReference;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/**
 * An opt-in, per-thread cache of one transfer buffer for {@link ByteStreams}.
 *
 * <p>The cache is off unless the system property {@value #PROPERTY} is {@code "true"} when this
 * class is initialized. When it is off, callers never reach this class's caching code and allocate
 * a fresh buffer on every call, exactly as before.
 *
 * <p>When it is on, a platform thread may retain one {@value #BUFFER_SIZE}-byte array through a
 * {@link SoftReference}, so the garbage collector can reclaim it under memory pressure. The shared
 * array is:
 *
 * <ul>
 *   <li>used only when every stream that sees it is an instance of exactly one of a fixed set of
 *       JDK classes (see {@link #isTrustedSource} and {@link #isTrustedSink}), so that no user code
 *       is ever handed the array;
 *   <li>cleared ({@linkplain Arrays#fill filled with zeros}) over the range that was used before it
 *       is released, in a {@code finally} block;
 *   <li>never handed out twice at once: a nested use on the same thread runs the ordinary
 *       allocating code;
 *   <li>never cached on virtual threads, or on a thread's first use, which run the ordinary
 *       allocating code.
 * </ul>
 *
 * <p>The Android flavor of Guava does not contain this class and always allocates.
 */
@J2ktIncompatible
@GwtIncompatible
final class TransferBuffer {
  static final String PROPERTY = "guava.io.enable_thread_local_reusable_buffers";

  static final int BUFFER_SIZE = 8192;

  /** Whether the per-thread cache is enabled. Read once, when this class is initialized. */
  static final boolean ENABLED = computeEnabled();

  private static boolean computeEnabled() {
    // System.getProperty may throw if the security policy does not permit access.
    try {
      return parseBoolean(System.getProperty(PROPERTY, "false"));
    } catch (SecurityException e) {
      return false;
    }
  }

  /** {@code Thread.isVirtual()}, or null before Java 21. Looked up reflectively. */
  private static final @Nullable MethodHandle IS_VIRTUAL = ENABLED ? findIsVirtual() : null;

  private static final @Nullable ThreadLocal<Slot> SLOTS = ENABLED ? new ThreadLocal<Slot>() : null;

  // Private JDK classes that ZipFile.getInputStream returns. Null if a JDK does not have them.
  private static final @Nullable Class<?> ZIP_FILE_INFLATER_INPUT_STREAM =
      ENABLED ? jdkClass("java.util.zip.ZipFile$ZipFileInflaterInputStream") : null;
  private static final @Nullable Class<?> ZIP_FILE_INPUT_STREAM =
      ENABLED ? jdkClass("java.util.zip.ZipFile$ZipFileInputStream") : null;

  /** The class of {@code OutputStream.nullOutputStream()} (Java 11+), or null. */
  private static final @Nullable Class<?> JDK_NULL_OUTPUT_STREAM =
      ENABLED ? jdkNullOutputStreamClass() : null;

  /** Per-thread state. The slot itself is tiny and strongly held; the array is soft. */
  private static final class Slot {
    @Nullable SoftReference<byte[]> ref;
    // The array currently handed out, or null. Set only between acquire and release.
    byte @Nullable [] inUse;
  }

  private TransferBuffer() {}

  /**
   * Returns whether {@code in} is an instance of exactly one of the JDK classes whose {@code read}
   * methods write into the caller's array only from JDK code and never pass that array on to
   * another stream.
   *
   * <p>Wrappers such as {@code BufferedInputStream} or {@code HashingInputStream} are deliberately
   * excluded: they can hand the caller's array to the stream they wrap, which may be user code.
   * {@code GZIPInputStream} is included because it reads from the stream it wraps into its own
   * array and only inflates into the caller's array.
   */
  static boolean isTrustedSource(InputStream in) {
    Class<?> c = in.getClass();
    return c == ByteArrayInputStream.class
        || c == FileInputStream.class
        || c == GZIPInputStream.class
        || c == ZIP_FILE_INFLATER_INPUT_STREAM
        || c == ZIP_FILE_INPUT_STREAM;
  }

  /**
   * Returns whether {@code out} is an instance of exactly one of the JDK classes whose {@code
   * write} methods copy the caller's bytes or discard them, and never pass the array to another
   * stream. {@link ByteStreams#nullOutputStream()} is checked separately by identity.
   */
  static boolean isTrustedSink(OutputStream out) {
    Class<?> c = out.getClass();
    return c == ByteArrayOutputStream.class
        || c == FileOutputStream.class
        || c == JDK_NULL_OUTPUT_STREAM;
  }

  /**
   * Returns this thread's cached buffer of {@link #BUFFER_SIZE} bytes and marks it in use, or
   * returns null if the caller should run its ordinary allocating code instead. The caller must
   * pass a non-null result to {@link #release} in a {@code finally} block and must not let it
   * escape to code that is not trusted.
   *
   * <p>Returns null if the cache is disabled, the current thread is virtual, this is the first use
   * on this thread (so that threads that copy only once pay for nothing but a small marker), or the
   * cached buffer is already in use further up the stack.
   */
  static byte @Nullable [] tryAcquire() {
    ThreadLocal<Slot> slots = SLOTS;
    if (slots == null || isVirtual(Thread.currentThread())) {
      return null;
    }
    Slot slot = slots.get();
    if (slot == null) {
      // First use on this thread: remember it, but allocate as usual.
      slots.set(new Slot());
      return null;
    }
    if (slot.inUse != null) {
      // Re-entrant use on this thread: never share the array between two frames.
      return null;
    }
    SoftReference<byte[]> ref = slot.ref;
    byte[] buf = ref == null ? null : ref.get();
    if (buf == null) {
      buf = new byte[BUFFER_SIZE];
      slot.ref = new SoftReference<>(buf);
    }
    slot.inUse = buf;
    return buf;
  }

  /**
   * Releases a buffer returned by {@link #tryAcquire}: zeros its first {@code dirtyLength} bytes
   * (clamped to the buffer length) and marks it free.
   */
  static void release(byte[] buf, int dirtyLength) {
    ThreadLocal<Slot> slots = SLOTS;
    if (slots == null) {
      return;
    }
    Slot slot = slots.get();
    if (slot == null || slot.inUse != buf) {
      return;
    }
    try {
      Arrays.fill(buf, 0, min(dirtyLength, buf.length), (byte) 0);
    } finally {
      slot.inUse = null;
    }
  }

  private static boolean isVirtual(Thread thread) {
    MethodHandle isVirtual = IS_VIRTUAL;
    if (isVirtual == null) {
      return false;
    }
    try {
      return (boolean) isVirtual.invokeExact(thread);
    } catch (Throwable t) {
      // Should not happen. Treat the thread as virtual, so that nothing is cached.
      return true;
    }
  }

  private static @Nullable MethodHandle findIsVirtual() {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(Thread.class, "isVirtual", methodType(boolean.class));
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null; // Before Java 21 there are no virtual threads.
    }
  }

  private static @Nullable Class<?> jdkClass(String name) {
    try {
      Class<?> c = Class.forName(name, false, null);
      // Only trust classes from the boot class loader.
      return c.getClassLoader() == null ? c : null;
    } catch (ClassNotFoundException | RuntimeException | LinkageError e) {
      return null;
    }
  }

  private static @Nullable Class<?> jdkNullOutputStreamClass() {
    try {
      Object out = OutputStream.class.getMethod("nullOutputStream").invoke(null);
      Class<?> c = out.getClass();
      return c.getClassLoader() == null ? c : null;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null; // Before Java 11.
    }
  }

  // Test hooks.

  /** Returns whether this thread's cached buffer is currently handed out. */
  static boolean isInUseForTesting() {
    ThreadLocal<Slot> slots = SLOTS;
    Slot slot = slots == null ? null : slots.get();
    return slot != null && slot.inUse != null;
  }

  /** Returns this thread's cached buffer, or null if there is none. */
  static byte @Nullable [] cachedBufferForTesting() {
    ThreadLocal<Slot> slots = SLOTS;
    Slot slot = slots == null ? null : slots.get();
    SoftReference<byte[]> ref = slot == null ? null : slot.ref;
    return ref == null ? null : ref.get();
  }

  /** Returns whether {@link #tryAcquire} always bypasses the cache on this thread. */
  static boolean bypassesCacheForTesting() {
    return SLOTS == null || isVirtual(Thread.currentThread());
  }
}
