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

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.http.impl.engine.parsing.ParserOutput
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.model.StatusCodes._
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.server.RouteResult.Complete
import pekko.http.scaladsl.util.FastFuture._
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
   *
   * @group range
   */
  def withRangeSupport: Directive0 = byteRangeSupport(forQuery = false)

  /**
   * Answers QUERY requests with an `Accept-Ranges: bytes` header and converts HttpResponses coming back from its inner
   * route into partial responses if the initial request contained a valid `Range` request header. The ranges apply to
   * the query result, not to the content of the request, and may be coalesced.
   * This directive is transparent to non-QUERY requests.
   * Rejects requests with unsatisfiable ranges `UnsatisfiableRangeRejection`.
   * Rejects requests with too many expected ranges before it runs the inner route.
   * A result of unknown length is sent completely and without `Accept-Ranges`.
   *
   * Note: a request with `If-Range` gets a partial response only if this directive is on the *inside* of a
   * `conditional(...)` directive whose strong entity tag matches. Otherwise the complete result is sent.
   *
   * @see [[https://www.rfc-editor.org/rfc/rfc10008.html#section-2.8]]
   *
   * @since 2.1.0
   * @group range
   */
  @ApiMayChange
  def withQueryRangeSupport: Directive0 = byteRangeSupport(forQuery = true)

  private def byteRangeSupport(forQuery: Boolean): Directive0 =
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
          otherCandidates :+ merged
        }

      def multipartRanges(ranges: Seq[ByteRange], entity: UniversalEntity): Multipart.ByteRanges = {
        val length = entity.contentLength
        val iRanges: Seq[IndexRange] = ranges.map(indexRange(length))

        // It's only possible to run once over the input entity data stream because it's not known if the
        // source is reusable.
        // Therefore, ranges need to be sorted to prevent that some selected ranges already start to accumulate data
        // but cannot be sent out because another range is blocking the queue.
        val coalescedRanges = coalesceRanges(iRanges).sortBy(_.start)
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
        HttpResponse(PartialContent, `Content-Range`(aiRange.contentRange(length)) +: headers, aiRange(entity))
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

      def completeWithRanges(ranges: Seq[ByteRange], response: HttpResponse, entity: UniversalEntity): Route = { ctx =>
        import response.headers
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
      }

      def applyRanges(ranges: Seq[ByteRange]): Directive0 =
        extractRequestContext.flatMap { ctx =>
          mapRouteResultWithPF {
            case Complete(response @ HttpResponse(OK, _, entity, _)) =>
              universal(entity) match {
                case Some(entity) => completeWithRanges(ranges, response, entity)(ctx)
                case None         =>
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

      def applyRangesToQueryResult(ranges: Seq[ByteRange]): Directive0 =
        mapRouteResultWithPF {
          // Range is ignored for a result of unknown length, as RFC 9110 section 14.2 permits.
          case Complete(response @ HttpResponse(OK, _, entity: UniversalEntity, _)) =>
            completeWithRanges(ranges, response, entity)(ctx).fast.map {
              case Complete(completed) => Complete(completed.withAttributes(response.attributes))
              case rejected            =>
                // The result was already selected. Cancel its stream, nobody will read it.
                if (!entity.isStrict) entity.dataBytes.runWith(Sink.cancelled)(ctx.materializer)
                rejected
            }(ctx.executionContext)
        }

      def rangeHeaderOfGetRequests(ctx: RequestContext): Option[Range] =
        if (ctx.request.method == HttpMethods.GET &&
          ctx.request.attribute(ParserOutput.TranslatedHeadRequest).isEmpty) {
          val range = ctx.request.header[Range]
          if (range.isDefined && isRepeatedRangeField(ctx.request)) None else range
        } else None

      if (!forQuery)
        extract(rangeHeaderOfGetRequests).flatMap {
          case Some(Range(RangeUnits.Bytes, ranges)) =>
            if (ranges.size <= rangeCountLimit) applyRanges(ranges) & RangeDirectives.respondWithAcceptByteRangesHeader
            else reject(TooManyRangesRejection(rangeCountLimit))
          case _ => MethodDirectives.get & RangeDirectives.respondWithAcceptByteRangesHeader | pass
        }
      else if (ctx.request.method != HttpMethods.QUERY) pass
      else
        ctx.request.header[Range] match {
          // `conditional` removes an If-Range that is true. Any other If-Range means that Range has to be ignored.
          case Some(Range(RangeUnits.Bytes, ranges))
              if !isRepeatedRangeField(ctx.request) && !ctx.request.headers.exists(_.is("if-range")) =>
            if (ranges.size <= rangeCountLimit)
              applyRangesToQueryResult(ranges) & RangeDirectives.respondWithAcceptByteRangesHeader
            else reject(TooManyRangesRejection(rangeCountLimit))
          case _ => RangeDirectives.respondWithAcceptByteRangesHeader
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
}

private[directives] object ByteRangeEnd {
  def exclusiveOffset(inclusiveEnd: Long, representationLength: Long): Long =
    if (inclusiveEnd < representationLength) inclusiveEnd + 1L else representationLength
}
