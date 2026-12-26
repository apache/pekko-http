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

package org.apache.pekko.http.javadsl.model

import java.util.Optional

import org.apache.pekko
import pekko.annotation.{ ApiMayChange, DoNotInherit }
import pekko.http.scaladsl.{ model => sm }

/**
 * A custom HTTP/1.1 protocol to register on a server binding.
 *
 * @since 2.1.0
 */
@ApiMayChange
@DoNotInherit
abstract class Http1UpgradeProtocol private[http] () {
  def getName: String
  def getVersion: Optional[String]

  private[http] def asScala: sm.Http1UpgradeProtocol
}

@ApiMayChange
object Http1UpgradeProtocol {

  /** Creates a protocol without a version. */
  def create(name: String): Http1UpgradeProtocol = sm.Http1UpgradeProtocol(name)

  /** Creates a protocol with the given version. */
  def create(name: String, version: String): Http1UpgradeProtocol = sm.Http1UpgradeProtocol(name, version)
}
