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
import pekko.annotation.InternalApi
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
  def withRangeSupport: Directive0 = withByteRangeSupport(forQuery = false, lastModifiedIsStrong = false)

  /**
   * Applies byte ranges to the selected response of a QUERY request, without changing GET or other methods.
   * When using `conditional`, wrap this directive with it: preconditions must run first. The outer directive
   * passes its selected-result validators through internal request attributes, so they are available before it
   * adds them to the response. A validator already present on the response takes precedence. If neither source
   * supplies a matching strong validator, If-Range leaves an otherwise successful 200 response intact.
   * By default only a matching strong ETag permits a partial response with If-Range. Set
   * `lastModifiedIsStrong` only if the resource guarantees that its Last-Modified timestamp is a strong validator.
   *
   * @see [[https://www.rfc-editor.org/rfc/rfc10008.html#section-2.8]]
   * @since 2.1.0
   * @group range
   */
  final def withQueryRangeSupport(lastModifiedIsStrong: Boolean = false): Directive0 =
    withByteRangeSupport(forQuery = true, lastModifiedIsStrong = lastModifiedIsStrong)

  private def withByteRangeSupport(forQuery: Boolean, lastModifiedIsStrong: Boolean): Directive0 =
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

      def queryRangeAllowed(request: HttpRequest, response: HttpResponse): Boolean =
        request.headers.count(_.is("if-range")) match {
          case 0 => true
          case 1 =>
            request.header[`If-Range`] match {
              case Some(`If-Range`(Left(tag))) =>
                val selectedTag = response.header[ETag].map(_.etag).orElse {
                  // An explicit response field takes precedence over conditional's default field.
                  if (response.headers.exists(_.is("etag"))) None
                  else request.attribute(RangeDirectives.queryIfRangeEntityTag)
                }
                selectedTag.exists(EntityTag.matches(_, tag, weakComparison = false))
              case Some(`If-Range`(Right(date))) if lastModifiedIsStrong =>
                val selectedDate = response.header[`Last-Modified`].map(_.date).orElse {
                  if (response.headers.exists(_.is("last-modified"))) None
                  else request.attribute(RangeDirectives.queryIfRangeLastModified)
                }
                selectedDate.contains(date) && date.clicks < System.currentTimeMillis()
              case _ => false
            }
          case _ => false
        }

      def applyRanges(ranges: Seq[ByteRange]): Directive0 =
        extractRequestContext.flatMap { ctx =>
          def cancelSupersededQueryEntity(entity: HttpEntity): Unit =
            if (forQuery && !entity.isStrict) {
              val _ = entity.dataBytes.runWith(Sink.cancelled)(ctx.materializer)
            }

          mapRouteResultWithPF {
            case Complete(response @ HttpResponse(OK, headers, entity, _))
                if !forQuery || queryRangeAllowed(ctx.request, response) =>
              if (forQuery && ranges.size > rangeCountLimit) {
                // Range is evaluated only if the selected response would otherwise be 200.
                cancelSupersededQueryEntity(entity)
                ctx.reject(TooManyRangesRejection(rangeCountLimit))
              } else universal(entity) match {
                case Some(entity) =>
                  val length = entity.contentLength
                  val supportedRanges = ranges.filter(satisfiable(length))
                  supportedRanges match {
                    case Nil =>
                      cancelSupersededQueryEntity(entity)
                      ctx.reject(UnsatisfiableRangeRejection(ranges, length))
                    case _ if length == 0 =>
                      // An empty representation has no byte interval to send.
                      ctx.complete(response)
                    case Seq(satisfiableRange) =>
                      val partial = rangeResponse(satisfiableRange, entity, length, headers)
                      ctx.complete(
                        if (forQuery && response.attributes.nonEmpty) partial.withAttributes(response.attributes)
                        else partial)
                    case satisfiableRanges =>
                      val multipart = (PartialContent, headers, multipartRanges(satisfiableRanges, entity))
                      if (forQuery && response.attributes.nonEmpty) {
                        val attributes = response.attributes
                        mapResponse(_.withAttributes(attributes)) { complete(multipart) }(ctx)
                      } else ctx.complete(multipart)
                  }
                case None if forQuery => ctx.complete(response)
                case None             =>
                  // Ranges not supported for Chunked or CloseDelimited responses
                  ctx.reject(UnsatisfiableRangeRejection(ranges, -1)) // FIXME: provide better error
              }
          }
        }

      if (!forQuery) {
        // Preserve the original GET routing composition, including method-rejection cancellation.
        def rangeHeaderOfGetRequests(ctx: RequestContext): Option[Range] =
          if (ctx.request.method == HttpMethods.GET) ctx.request.header[Range] else None

        extract(rangeHeaderOfGetRequests).flatMap {
          case Some(Range(RangeUnits.Bytes, ranges)) =>
            if (ranges.size <= rangeCountLimit) applyRanges(ranges) & RangeDirectives.respondWithAcceptByteRangesHeader
            else reject(TooManyRangesRejection(rangeCountLimit))
          case _ => MethodDirectives.get & RangeDirectives.respondWithAcceptByteRangesHeader | pass
        }
      } else if (ctx.request.method != HttpMethods.QUERY) pass
      else {
        val advertiseRanges = mapResponse { response =>
          if (response.status == PartialContent ||
            (response.status == OK && response.entity.isInstanceOf[UniversalEntity]))
            response.withDefaultHeaders(RangeDirectives.acceptByteRangesHeaders)
          else response
        }
        ctx.request.header[Range] match {
          case Some(Range(RangeUnits.Bytes, ranges)) =>
            // Without If-Range the range always applies, so reject an over-limit range set
            // before executing the inner QUERY route (like GET); with If-Range the count is
            // only checked once the selected response would otherwise be 200.
            if (!ctx.request.headers.exists(_.is("if-range")) && ranges.size > rangeCountLimit)
              reject(TooManyRangesRejection(rangeCountLimit))
            else advertiseRanges & applyRanges(ranges)
          case _ => advertiseRanges
        }
      }
    }
}

object RangeDirectives extends RangeDirectives {

  /** INTERNAL API: carries the default ETag from conditional evaluation to QUERY range selection. */
  @InternalApi
  private[pekko] val queryIfRangeEntityTag: AttributeKey[EntityTag] =
    AttributeKey[EntityTag]("pekko.http.query-if-range-entity-tag")

  /** INTERNAL API: carries the default Last-Modified date to QUERY range selection. */
  @InternalApi
  private[pekko] val queryIfRangeLastModified: AttributeKey[DateTime] =
    AttributeKey[DateTime]("pekko.http.query-if-range-last-modified")
  private val acceptByteRangesHeader = `Accept-Ranges`(RangeUnits.Bytes)
  private val acceptByteRangesHeaders = List(acceptByteRangesHeader)
  private val respondWithAcceptByteRangesHeader: Directive0 =
    RespondWithDirectives.respondWithHeader(acceptByteRangesHeader)
}

private[directives] object ByteRangeEnd {
  def exclusiveOffset(inclusiveEnd: Long, representationLength: Long): Long =
    if (inclusiveEnd < representationLength) inclusiveEnd + 1L else representationLength
}
