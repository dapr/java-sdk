/*
 * Copyright 2026 The Dapr Authors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
limitations under the License.
*/

package io.dapr.internal.opentelemetry;

import org.junit.jupiter.api.Test;
import reactor.util.context.ContextView;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class OpenTelemetryContextTest {

  @Test
  public void returnsEmptyContextWhenOpenTelemetryIsNotOnClasspath() throws Exception {
    assertEmptyContextWithout("io.opentelemetry.");
  }

  @Test
  public void returnsEmptyContextWhenOnlyOpenTelemetryContextIsMissing() throws Exception {
    assertEmptyContextWithout("io.opentelemetry.context.");
  }

  private static void assertEmptyContextWithout(String hiddenPackage) throws Exception {
    ClassLoader loader = new WithoutOpenTelemetry(OpenTelemetryContextTest.class.getClassLoader(), hiddenPackage);
    assertThrows(ClassNotFoundException.class, () -> loader.loadClass("io.opentelemetry.context.Context"));

    Class<?> isolated = loader.loadClass(OpenTelemetryContext.class.getName());
    assertNotSame(OpenTelemetryContext.class, isolated);

    Method current = isolated.getMethod("current");
    ContextView context = (ContextView) current.invoke(null);

    assertTrue(context.isEmpty());
  }

  /**
   * Hides the classes of {@code hiddenPackage} and loads its own copy of the
   * {@code io.dapr.internal.opentelemetry} classes, so their static state is computed without those classes
   * on the classpath.
   */
  private static final class WithoutOpenTelemetry extends ClassLoader {

    private static final String ISOLATED_PACKAGE = "io.dapr.internal.opentelemetry.";

    private final String hiddenPackage;

    WithoutOpenTelemetry(ClassLoader parent, String hiddenPackage) {
      super(parent);
      this.hiddenPackage = hiddenPackage;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      synchronized (getClassLoadingLock(name)) {
        if (name.startsWith(hiddenPackage)) {
          throw new ClassNotFoundException(name);
        }
        if (!name.startsWith(ISOLATED_PACKAGE) || name.endsWith("Test")) {
          return super.loadClass(name, resolve);
        }

        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          loaded = defineFromParent(name);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }

    private Class<?> defineFromParent(String name) throws ClassNotFoundException {
      String resource = name.replace('.', '/') + ".class";
      try (InputStream in = getParent().getResourceAsStream(resource)) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        byte[] bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }
}
