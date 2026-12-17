/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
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
package com.skydoves.compose.hotswan.interpreter.runtime;

/** javac 11+ calls a nestmate's private method with INVOKEVIRTUAL, which {@link Caller} does. */
public class CoJavaSecretive {
  private String secret() {
    return "private";
  }

  public static class Caller {
    public static String call(CoJavaSecretive s) {
      return s.secret();
    }
  }

  /** Same name and descriptor as the private method: a new method, not an override. */
  public static class Sub extends CoJavaSecretive {
    public String secret() {
      return "sub";
    }
  }
}
