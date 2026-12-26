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

package org.apache.pekko.http.javadsl.server

import java.util.concurrent.CompletionStage
import java.util.function.Supplier

import scala.concurrent.ExecutionContext.parasitic
import scala.jdk.javaapi.FutureConverters

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.model.{ ContentType, DateTime }
import pekko.http.javadsl.model.headers.EntityTag
import pekko.http.scaladsl.{ server => sd }
import pekko.stream.javadsl.Source
import pekko.util.ByteString

/**
 * A resource of known length whose bytes can be read by position, to be served with `getFromRangeResource`.
 * The content type, the length and the validators have to describe the bytes that its readers supply.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class RangeResource private (private[http] val delegate: sd.RangeResource) {

  /** Sets the `ETag` that is sent and that conditional requests are evaluated against. */
  def withEntityTag(entityTag: EntityTag): RangeResource =
    new RangeResource(delegate.withEntityTag(entityTag.asScala))

  /** Sets the `Last-Modified` date that is sent and that conditional requests are evaluated against. */
  def withLastModified(lastModified: DateTime): RangeResource =
    new RangeResource(delegate.withLastModified(lastModified.asScala))
}

/**
 * @since 2.1.0
 */
@ApiMayChange
object RangeResource {

  /**
   * Creates a resource without validators. `openReader` is called once for every response body that is sent.
   */
  def create(
      contentType: ContentType,
      contentLength: Long,
      openReader: Supplier[? <: CompletionStage[? <: Reader]]): RangeResource =
    new RangeResource(sd.RangeResource(contentType.asScala, contentLength) { () =>
      val opening: CompletionStage[? <: Reader] = openReader.get()
      FutureConverters.asScala(opening).map(asScalaReader)(parasitic)
    })

  private def asScalaReader(reader: Reader): sd.RangeResource.Reader =
    new sd.RangeResource.Reader {
      override def read(offset: Long, length: Long) = reader.read(offset, length).asScala
      override def close(): Unit = reader.close()
    }

  /**
   * Reads the resource for one response body.
   *
   * `openReader`, `read` and `close` are called on the dispatcher for blocking I/O, and the sources run on it unless
   * they select another one. They may block.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  trait Reader {

    /**
     * Supplies the `length` bytes that start at the zero-based `offset`. The source is cancelled after the last of
     * these bytes, and only then the next range is read. The response fails if the source completes earlier or if a
     * chunk goes past the last of these bytes. Later chunks are not read.
     */
    def read(offset: Long, length: Long): Source[ByteString, ?]

    /**
     * Releases what the reader holds. Called once when the response body was sent, failed or was cancelled, also if the
     * reader was opened too late to be used. A source of this reader may see its cancellation only after this call.
     */
    def close(): Unit = ()
  }
}
