<!--
   Licensed to the Apache Software Foundation (ASF) under one or more
   contributor license agreements. See the NOTICE file distributed with
   this work for additional information regarding copyright ownership.
   The ASF licenses this file to You under the Apache License, Version 2.0
   (the "License"); you may not use this file except in compliance with
   the License. You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
-->

# 0. Release Notes (2.2.x)

## 2.2.0

### Behavior Changes

* With modeled header parsing enabled, Scala and Java now expose valid `Vary` fields as `Vary`.
  Applications that match `RawHeader` can match `Vary` or read the field by name.
  Use `Vary.combined(response)` or `Vary.combined(headers)` to combine modeled and raw lines.
  If any line is malformed, the result is `None` in Scala or `Optional.empty()` in Java.
  Treat this as a cache miss ([PR2379](https://github.com/apache/pekko-http/pull/2379)).

* The `cors` directive now adds `Vary: Origin` as a modeled `Vary` header. It preserves existing
  modeled and raw lines. If any `Vary` line is malformed, the directive adds `Vary: Origin` even
  when `Origin` or `*` is already present ([PR2379](https://github.com/apache/pekko-http/pull/2379)).
