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

package org.apache.pekko.http.scaladsl.model

import java.util.Optional

import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.model.parser.CharacterClasses
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.headers.UpgradeProtocol

/**
 * A custom HTTP/1.1 protocol to register on a server binding.
 * Names are matched case-insensitively; versions must match exactly.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class Http1UpgradeProtocol private (val name: String, val version: Option[String])
    extends jm.Http1UpgradeProtocol {
  private[http] val headerValue = UpgradeProtocol(name, version)

  override def getName: String = name
  override def getVersion: Optional[String] = version.toJava

  override private[http] def asScala: Http1UpgradeProtocol = this

  override def equals(other: Any): Boolean = other match {
    case protocol: Http1UpgradeProtocol => headerValue == protocol.headerValue
    case _                              => false
  }
  override def hashCode(): Int = headerValue.hashCode()
}

@ApiMayChange
object Http1UpgradeProtocol {

  /** Creates a protocol without a version. */
  def apply(name: String): Http1UpgradeProtocol = create(name, None)

  /** Creates a protocol with the given version. */
  def apply(name: String, version: String): Http1UpgradeProtocol = create(name, Some(version))

  private def create(name: String, version: Option[String]): Http1UpgradeProtocol = {
    def isToken(value: String): Boolean = (value ne null) && value.nonEmpty && value.forall(CharacterClasses.tchar(_))

    require(isToken(name) && version.forall(isToken), "Upgrade protocol name and version must be HTTP tokens")
    require(!isBuiltIn(name), "Built-in HTTP and WebSocket protocols use their own upgrade path")
    new Http1UpgradeProtocol(name, version)
  }

  private[http] def isBuiltIn(name: String): Boolean =
    name.equalsIgnoreCase("websocket") || name.equalsIgnoreCase("h2c") ||
    name.equalsIgnoreCase("h2") || name.equalsIgnoreCase("http")
}
