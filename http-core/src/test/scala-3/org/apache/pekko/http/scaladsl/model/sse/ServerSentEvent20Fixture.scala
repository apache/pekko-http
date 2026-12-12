/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.scaladsl.model.sse

private[sse] object ServerSentEvent20Fixture {
  // ObjectOutputStream bytes produced by the published org.apache.pekko:pekko-http-core_3:2.0.0 (Scala 3.3.9).
  // The producer called the Java create overload with data "inventory updated", type "notice",
  // ID "cursor-17", and retry 42. See the independent field assertions in ServerSentEventSpec.
  // SHA-256 of the decoded bytes: e9f4732804f96900f19a393f35053c261be6b526ef949db36d2146b83f2ba7ec
  val base64: String =
    "rO0ABXNyADhvcmcuYXBhY2hlLnBla2tvLmh0dHAuc2NhbGFkc2wubW9kZWwuc3NlLlNlcnZlclNlbnRFdmVudAU9/JdT" +
    "2G+HAgAETAAEZGF0YXQAEkxqYXZhL2xhbmcvU3RyaW5nO0wACWV2ZW50VHlwZXQADkxzY2FsYS9PcHRpb247TAACaWRx" +
    "AH4AAkwABXJldHJ5cQB+AAJ4cHQAEWludmVudG9yeSB1cGRhdGVkc3IACnNjYWxhLlNvbWURIvJpXqGLdAIAAUwABXZh" +
    "bHVldAASTGphdmEvbGFuZy9PYmplY3Q7eHIADHNjYWxhLk9wdGlvbv5pN/3bDmZ0AgAAeHB0AAZub3RpY2VzcQB+AAV0" +
    "AAljdXJzb3ItMTdzcQB+AAVzcgARamF2YS5sYW5nLkludGVnZXIS4qCk94GHOAIAAUkABXZhbHVleHIAEGphdmEubGFu" +
    "Zy5OdW1iZXKGrJUdC5TgiwIAAHhwAAAAKg=="
}
