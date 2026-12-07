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

import static com.google.common.base.StandardSystemProperty.JAVA_CLASS_PATH;
import static com.google.common.base.StandardSystemProperty.PATH_SEPARATOR;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.annotations.GwtIncompatible;
import com.google.common.annotations.J2ktIncompatible;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import junit.framework.Test;
import junit.framework.TestCase;
import junit.framework.TestFailure;
import junit.framework.TestResult;
import junit.framework.TestSuite;
import org.jspecify.annotations.NullUnmarked;

/**
 * Reruns {@link ByteStreamsReusableBuffersTest} and the existing byte I/O tests with {@code
 * guava.io.enable_thread_local_reusable_buffers=true}, by loading {@code com.google.common.io} in a
 * new class loader, as {@code AbstractFutureCancellationCauseTest} does for its property.
 */
@AndroidIncompatible // custom classloading
@NullUnmarked
@GwtIncompatible
@J2ktIncompatible
public class ByteStreamsReusableBuffersEnabledTest extends TestCase {

  private static final String[] TEST_CLASSES = {
    ByteStreamsReusableBuffersTest.class.getName(),
    ByteStreamsTest.class.getName(),
    ByteSourceTest.class.getName(),
    ByteSinkTest.class.getName(),
    FilesTest.class.getName(),
  };

  private ClassLoader oldClassLoader;
  private String oldProperty;
  private URLClassLoader classReloader;

  @Override
  protected void setUp() throws Exception {
    // Initialize the normal copy of TransferBuffer before setting the property, so that only the
    // reloaded copy sees it.
    boolean unused = TransferBuffer.ENABLED;
    oldProperty = System.getProperty(TransferBuffer.PROPERTY);
    System.setProperty(TransferBuffer.PROPERTY, "true");
    String ioPackage = ByteStreams.class.getPackage().getName() + ".";
    classReloader =
        new URLClassLoader(classPathUrls()) {
          @GuardedBy("loadedClasses")
          final Map<String, Class<?>> loadedClasses = new HashMap<>();

          @Override
          public Class<?> loadClass(String name) throws ClassNotFoundException {
            if (name.startsWith(ioPackage) && name.indexOf('.', ioPackage.length()) < 0) {
              synchronized (loadedClasses) {
                Class<?> toReturn = loadedClasses.get(name);
                if (toReturn == null) {
                  toReturn = super.findClass(name);
                  loadedClasses.put(name, toReturn);
                }
                return toReturn;
              }
            }
            return super.loadClass(name);
          }
        };
    oldClassLoader = Thread.currentThread().getContextClassLoader();
    Thread.currentThread().setContextClassLoader(classReloader);
  }

  @Override
  protected void tearDown() throws Exception {
    classReloader.close();
    Thread.currentThread().setContextClassLoader(oldClassLoader);
    if (oldProperty == null) {
      System.clearProperty(TransferBuffer.PROPERTY);
    } else {
      System.setProperty(TransferBuffer.PROPERTY, oldProperty);
    }
  }

  public void testReloadedTransferBufferIsEnabled() throws Exception {
    Class<?> reloaded = classReloader.loadClass(TransferBuffer.class.getName());
    assertNotSame(TransferBuffer.class, reloaded);
    Field enabled = reloaded.getDeclaredField("ENABLED");
    enabled.setAccessible(true);
    assertEquals(true, enabled.getBoolean(null));
  }

  public void testAllWithPropertyEnabled() throws Exception {
    List<String> failures = new ArrayList<>();
    int run = 0;
    for (String name : TEST_CLASSES) {
      Class<?> testClass = classReloader.loadClass(name);
      assertThat(testClass.getClassLoader()).isSameInstanceAs(classReloader);
      Test suite = suiteFor(testClass);
      TestResult result = new TestResult();
      suite.run(result);
      run += result.runCount();
      for (Enumeration<TestFailure> e = result.failures(); e.hasMoreElements(); ) {
        failures.add(e.nextElement().toString());
      }
      for (Enumeration<TestFailure> e = result.errors(); e.hasMoreElements(); ) {
        TestFailure failure = e.nextElement();
        failures.add(failure.toString() + "\n" + failure.trace());
      }
    }
    assertThat(failures).isEmpty();
    assertThat(run).isGreaterThan(100);
  }

  private static Test suiteFor(Class<?> testClass) throws Exception {
    try {
      Method suite = testClass.getMethod("suite");
      if (Modifier.isStatic(suite.getModifiers())) {
        return (Test) suite.invoke(null);
      }
    } catch (NoSuchMethodException e) {
      // fall through
    }
    return new TestSuite(testClass.asSubclass(TestCase.class));
  }

  private static URL[] classPathUrls() throws MalformedURLException {
    ClassLoader loader = ByteStreamsReusableBuffersEnabledTest.class.getClassLoader();
    if (loader instanceof URLClassLoader) {
      return ((URLClassLoader) loader).getURLs();
    }
    ImmutableList.Builder<URL> urls = ImmutableList.builder();
    for (String entry : Splitter.on(PATH_SEPARATOR.value()).split(JAVA_CLASS_PATH.value())) {
      urls.add(new File(entry).toURI().toURL());
    }
    return urls.build().toArray(new URL[0]);
  }
}
