/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.server
package directives

import java.nio.file.Path

import scala.concurrent.Future

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.engine.parsing.ParserOutput
import pekko.http.impl.server.PositionalReads
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.RouteResult.Complete
import pekko.stream.OverflowStrategy
import pekko.stream.SourceShape
import pekko.stream.scaladsl._
import pekko.util.ByteString

/**
 * @groupname range Range directives
 * @groupprio range 180
 */
trait RangeDirectives {
  import pekko.http.scaladsl.server.directives.BasicDirectives._
  import pekko.http.scaladsl.server.directives.RouteDirectives._

  /**
   * Answers GET requests with an `Accept-Ranges: bytes` header and converts HttpResponses coming back from its inner
   * route into partial responses if the initial request contained a valid `Range` request header. The requested
   * byte-ranges may be coalesced.
   * This directive is transparent to non-GET requests
   * If the response entity has no known length (chunked or close-delimited), the response is passed on without
   * `Accept-Ranges` and the `Range` header is ignored.
   * Rejects requests with unsatisfiable ranges `UnsatisfiableRangeRejection`.
   * Rejects requests with too many expected ranges.
   *
   * Note: if you want to combine this directive with `conditional(...)` you need to put
   * it on the *inside* of the `conditional(...)` directive, i.e. `conditional(...)` must be
   * on a higher level in your route structure in order to function correctly.
   *
   * @see [[https://www.rfc-editor.org/rfc/rfc9110.html#section-14]]
   * @see [[https://www.rfc-editor.org/rfc/rfc9110.html#section-15.3.7.2]]
   *
   * @group range
   */
  def withRangeSupport: Directive0 = withRangeSupportFor(positional = None)

  /**
   * Completes GET requests with the bytes of the given resource. A `Range` request reads only the selected ranges, with
   * the same limits, coalescing, part order and rejections as `withRangeSupport`. The validators of the resource are
   * evaluated as by `conditional`.
   *
   * @since 2.1.0
   * @group range
   */
  @ApiMayChange
  def getFromRangeResource(resource: RangeResource): Route =
    (MethodDirectives.get & CacheConditionDirectives.conditional(resource.entityTag, resource.lastModified) &
    mapRequest(RangeDirectives.ignoreRangeIfUnverified(resource))) {
      import resource.{ contentLength, contentType, openReader }
      val entity: UniversalEntity =
        if (contentLength == 0L) HttpEntity.empty(contentType)
        else HttpEntity.Default(contentType, contentLength, PositionalReads.bytes(0L, contentLength, openReader))
      withRangeSupportFor(Some((entity, openReader)))(complete(entity))
    }

  // `positional` is the entity that the inner route is known to complete with, if its ranges are to be read by
  // position. A response with another entity, for example a transformed one, falls back to the one-pass stream.
  private def withRangeSupportFor(positional: Option[(UniversalEntity, () => Future[RangeResource.Reader])])
      : Directive0 =
    extractRequestContext.flatMap { ctx =>
      val settings = ctx.settings
      implicit val log = ctx.log
      import settings.{ rangeCountLimit, rangeCoalescingThreshold }

      class IndexRange(val start: Long, val end: Long) {
        def length = end - start
        def apply(entity: UniversalEntity): UniversalEntity =
          entity.transformDataBytes(length, StreamUtils.sliceBytesTransformer(start, length))
        def distance(other: IndexRange) = mergedEnd(other) - mergedStart(other) - (length + other.length)
        def mergeWith(other: IndexRange) = new IndexRange(mergedStart(other), mergedEnd(other))
        def contentRange(entityLength: Long) = ContentRange(start, end - 1, entityLength)
        private def mergedStart(other: IndexRange) = math.min(start, other.start)
        private def mergedEnd(other: IndexRange) = math.max(end, other.end)
      }

      def indexRange(entityLength: Long)(range: ByteRange): IndexRange =
        range match {
          case ByteRange.Slice(start, end) =>
            new IndexRange(start, ByteRangeEnd.exclusiveOffset(end, entityLength))
          case ByteRange.FromOffset(first)    => new IndexRange(first, entityLength)
          case ByteRange.Suffix(suffixLength) => new IndexRange(math.max(0, entityLength - suffixLength), entityLength)
        }

      // See comment of the `range-coalescing-threshold` setting in `reference.conf` for the rationale of this behavior.
      def coalesceRanges(iRanges: Seq[IndexRange]): Seq[IndexRange] =
        iRanges.foldLeft(Seq.empty[IndexRange]) { (acc, iRange) =>
          val (mergeCandidates, otherCandidates) = acc.partition(_.distance(iRange) <= rangeCoalescingThreshold)
          val merged = mergeCandidates.foldLeft(iRange)(_.mergeWith(_))
          // Merging into the current range keeps the surviving ranges in request order.
          otherCandidates :+ merged
        }

      def multipartRanges(ranges: Seq[ByteRange], entity: UniversalEntity): Multipart.ByteRanges = {
        val length = entity.contentLength
        val coalescedRanges = coalesceRanges(ranges.map(indexRange(length)))
        (entity, positional) match {
          case (strict: HttpEntity.Strict, _) if settings.preserveRangeRequestOrder =>
            Multipart.ByteRanges(Source(coalescedRanges).map { range =>
              Multipart.ByteRanges.BodyPart(range.contentRange(length),
                HttpEntity(strict.contentType, strict.data.slice(range.start.toInt, range.end.toInt)))
            })
          case (_, Some((`entity`, open))) =>
            val parts = if (settings.preserveRangeRequestOrder) coalescedRanges else coalescedRanges.sortBy(_.start)
            PositionalReads.multipart(entity.contentType, parts.map(_.contentRange(length)), open)
          case _ => singlePassRanges(coalescedRanges.sortBy(_.start), entity)
        }
      }

      // It's only possible to run once over the input entity data stream because it's not known if the
      // source is reusable.
      // Therefore, ranges need to be sorted to prevent that some selected ranges already start to accumulate data
      // but cannot be sent out because another range is blocking the queue.
      def singlePassRanges(coalescedRanges: Seq[IndexRange], entity: UniversalEntity): Multipart.ByteRanges = {
        val length = entity.contentLength
        val source = coalescedRanges.size match {
          case 0 => Source.empty
          case 1 =>
            val range = coalescedRanges.head
            val flow = StreamUtils.sliceBytesTransformer(range.start, range.length)
            val bytes = entity.dataBytes.via(flow)
            val part = Multipart.ByteRanges.BodyPart(range.contentRange(length),
              HttpEntity(entity.contentType, range.length, bytes))
            Source.single(part)
          case n =>
            Source.fromGraph(GraphDSL.create() { implicit b =>
              import GraphDSL.Implicits._
              val bcast = b.add(Broadcast[ByteString](n))
              val merge = b.add(Concat[Multipart.ByteRanges.BodyPart](n))
              for (range <- coalescedRanges) {
                val flow = StreamUtils.sliceBytesTransformer(range.start, range.length)
                bcast ~> flow.buffer(16, OverflowStrategy.backpressure).prefixAndTail(0).map {
                  case (_, bytes) =>
                    Multipart.ByteRanges.BodyPart(range.contentRange(length),
                      HttpEntity(entity.contentType, range.length, bytes))
                } ~> merge
              }
              entity.dataBytes ~> bcast
              SourceShape(merge.out)
            })
        }
        Multipart.ByteRanges(source)
      }

      def rangeResponse(range: ByteRange, entity: UniversalEntity, length: Long, headers: Seq[HttpHeader]) = {
        val aiRange = indexRange(length)(range)
        val selected = positional match {
          case Some((`entity`, open)) =>
            HttpEntity.Default(
              entity.contentType, aiRange.length, PositionalReads.bytes(aiRange.start, aiRange.length, open))
          case _ => aiRange(entity)
        }
        HttpResponse(PartialContent, `Content-Range`(aiRange.contentRange(length)) +: headers, selected)
      }

      def satisfiable(entityLength: Long)(range: ByteRange): Boolean =
        range match {
          case ByteRange.Slice(firstPos, _)   => firstPos < entityLength
          case ByteRange.FromOffset(firstPos) => firstPos < entityLength
          case ByteRange.Suffix(length)       => length > 0
        }
      def universal(entity: HttpEntity): Option[UniversalEntity] = entity match {
        case u: UniversalEntity => Some(u)
        case _                  => None
      }

      def applyRanges(ranges: Seq[ByteRange]): Directive0 =
        extractRequestContext.flatMap { ctx =>
          mapRouteResultWithPF {
            case Complete(response @ HttpResponse(OK, headers, entity, _)) =>
              universal(entity) match {
                case Some(entity) =>
                  val length = entity.contentLength
                  ranges.filter(satisfiable(length)) match {
                    case Nil              => ctx.reject(UnsatisfiableRangeRejection(ranges, length))
                    case _ if length == 0 =>
                      // An empty representation has no byte interval to send.
                      ctx.complete(response)
                    case Seq(satisfiableRange) => ctx.complete(rangeResponse(satisfiableRange, entity, length, headers))
                    case satisfiableRanges     =>
                      ctx.complete((PartialContent, headers, multipartRanges(satisfiableRanges, entity)))
                  }
                case None =>
                  // The length of a Chunked or CloseDelimited entity is not known here, so the ranges can neither
                  // be applied nor be called unsatisfiable. Ignore the Range header (RFC 9110 section 14.2).
                  ctx.complete(response)
              }
          }
        }

      // Repeated field lines form one combined value (RFC 9110 section 5.2). Like a single line with that value,
      // which is not modeled, the field is then ignored (RFC 9110 section 14.2).
      def isRepeatedRangeField(request: HttpRequest): Boolean = {
        val fields = request.headers.iterator
        var seen = false
        while (fields.hasNext)
          if (fields.next().is("range")) {
            if (seen) return true
            seen = true
          }
        false
      }

      def rangeHeaderOfGetRequests(ctx: RequestContext): Option[Range] =
        if (ctx.request.method == HttpMethods.GET &&
          ctx.request.attribute(ParserOutput.TranslatedHeadRequest).isEmpty) {
          val range = ctx.request.header[Range]
          if (range.isDefined && isRepeatedRangeField(ctx.request)) None else range
        } else None

      extract(rangeHeaderOfGetRequests).flatMap {
        case Some(Range(RangeUnits.Bytes, ranges)) =>
          if (ranges.size <= rangeCountLimit) applyRanges(ranges) & RangeDirectives.respondWithAcceptByteRangesHeader
          else reject(TooManyRangesRejection(rangeCountLimit))
        case _ => MethodDirectives.get & RangeDirectives.respondWithAcceptByteRangesHeader | pass
      }
    }
}

object RangeDirectives extends RangeDirectives {
  // No ranges are served for an entity of unknown length. This looks at the response of the inner route: the ranges
  // are applied after it, so a partial response keeps the header, also the chunked one with multiple ranges.
  private val respondWithAcceptByteRangesHeader: Directive0 =
    BasicDirectives.mapResponse { response =>
      if (response.entity.contentLengthOption.isDefined) response.addHeader(`Accept-Ranges`(RangeUnits.Bytes))
      else response
    }

  private[directives] def withFileRangeSupport(entity: UniversalEntity, path: Path): Directive0 =
    BasicDirectives.extractSettings.flatMap { settings =>
      // One pass over the file cannot send the parts in request order.
      if (settings.preserveRangeRequestOrder)
        (this: RangeDirectives).withRangeSupportFor(
          Some((entity, () => Future.successful(new PositionalReads.FileReader(path)))))
      else withRangeSupport
    }

  // `conditional` leaves an `If-Range` alone that it cannot evaluate. The condition is not met then, so that the client
  // has to get the full representation (RFC 9110, section 13.1.5).
  private def ignoreRangeIfUnverified(resource: RangeResource)(request: HttpRequest): HttpRequest = {
    val unverified = request.headers.exists {
      case `If-Range`(Left(_))  => resource.entityTag.isEmpty
      case `If-Range`(Right(_)) => resource.lastModified.isEmpty
      case header               => header.is("if-range")
    }
    if (unverified) request.mapHeaders(_.filterNot(_.isInstanceOf[Range])) else request
  }
}

private[directives] object ByteRangeEnd {
  def exclusiveOffset(inclusiveEnd: Long, representationLength: Long): Long =
    if (inclusiveEnd < representationLength) inclusiveEnd + 1L else representationLength
}
