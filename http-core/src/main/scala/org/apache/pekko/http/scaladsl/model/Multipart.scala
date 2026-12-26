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

package org.apache.pekko.http.scaladsl.model

import java.io.File
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletionStage

import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.http.impl.engine.rendering.BodyPartRenderer
import pekko.http.impl.util.{ DefaultNoLogging, MultipartFilenameDecoding }
import pekko.http.impl.util.JavaMapping.Implicits._
import pekko.http.javadsl.{ model => jm }
import pekko.http.scaladsl.model.headers._
import pekko.http.scaladsl.util.FastFuture
import pekko.http.scaladsl.util.FastFuture._
import pekko.stream.Materializer
import pekko.stream.javadsl.{ Source => JSource }
import pekko.stream.scaladsl._
import pekko.util.{ ConstantFun, OptionalUtil }

/**
 * The model of multipart content for media-types `multipart/\*` (general multipart content),
 * `multipart/form-data` and `multipart/byteranges`.
 *
 * The basic modelling classes for these media-types ([[Multipart.General]], [[Multipart.FormData]] and
 * [[Multipart.ByteRanges]], respectively) are stream-based but each have a strict counterpart
 * (namely [[Multipart.General.Strict]], [[Multipart.FormData.Strict]] and [[Multipart.ByteRanges.Strict]]).
 */
sealed trait Multipart extends jm.Multipart {

  /**
   * The media-type this multipart content carries.
   */
  def mediaType: MediaType.Multipart

  /**
   * The stream of body parts this content consists of.
   */
  def parts: Source[Multipart.BodyPart, Any]

  /**
   * Converts this content into its strict counterpart.
   * The given `timeout` denotes the max time that an individual part must be read in.
   * The Future is failed with an TimeoutException if one part isn't read completely after the given timeout.
   */
  def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.Strict]

  /**
   * Creates an entity from this multipart object using the specified boundary and logger.
   *
   * Throws an `IllegalArgumentException` if RFC 2046, section 5.1.1 does not allow the boundary: if it is empty, has
   * more than 70 characters, ends with a space or contains a character other than ASCII letters, digits, spaces and
   * `'()+_,-./:=?`. That holds for all the `toEntity` methods with a boundary.
   */
  def toEntity(boundary: String, log: LoggingAdapter): MessageEntity = {
    val chunks =
      parts
        .via(BodyPartRenderer.streamed(boundary, partHeadersSizeHint = 128, log))
        .flatMapConcat(ConstantFun.scalaIdentityFunction)
    HttpEntity.Chunked(mediaType.withBoundary(boundary), chunks)
  }

  /**
   * Creates an entity from this multipart object using the specified boundary.
   */
  def toEntity(boundary: String): MessageEntity = toEntity(boundary, DefaultNoLogging)

  /**
   * Creates an entity from this multipart object using a random boundary.
   */
  def toEntity: MessageEntity = toEntity(BodyPartRenderer.randomBoundary(), DefaultNoLogging)

  /** Java API */
  def getMediaType: jm.MediaType.Multipart = mediaType

  /** Java API */
  def getParts: JSource[? <: jm.Multipart.BodyPart, AnyRef] =
    JSource.fromGraph(parts.asInstanceOf[Source[Multipart.BodyPart, AnyRef]])

  /** Java API */
  def toStrict(timeoutMillis: Long, materializer: Materializer): CompletionStage[? <: jm.Multipart.Strict] =
    toStrict(FiniteDuration(timeoutMillis, concurrent.duration.MILLISECONDS))(materializer).asJava
}

object Multipart {

  /**
   * A type of multipart content for which all parts have already been loaded into memory
   * and are therefore allow random access.
   */
  trait Strict extends Multipart with jm.Multipart.Strict {

    def parts: Source[Multipart.BodyPart.Strict, Any]

    /**
     * The parts of this content as a strict collection.
     */
    def strictParts: Seq[Multipart.BodyPart.Strict]

    /**
     * Creates an entity from this multipart object using the specified boundary and logger.
     */
    override def toEntity(boundary: String, log: LoggingAdapter): HttpEntity.Strict = {
      val data = BodyPartRenderer.strict(strictParts, boundary, partHeadersSizeHint = 128, log)
      HttpEntity(mediaType.withBoundary(boundary), data)
    }

    /**
     * Creates an entity from this multipart object using the specified boundary.
     */
    override def toEntity(boundary: String): HttpEntity.Strict = toEntity(boundary, DefaultNoLogging)

    /**
     * Creates an entity from this multipart object using a random boundary.
     */
    override def toEntity: HttpEntity.Strict = toEntity(BodyPartRenderer.randomBoundary(), DefaultNoLogging)

    /** Java API */
    override def getParts: JSource[? <: jm.Multipart.BodyPart.Strict, AnyRef] =
      super.getParts.asInstanceOf[JSource[? <: jm.Multipart.BodyPart.Strict, AnyRef]]

    /** Java API */
    override def getStrictParts: java.lang.Iterable[? <: jm.Multipart.BodyPart.Strict] =
      (strictParts: Seq[jm.Multipart.BodyPart.Strict]).asJava
  }

  /**
   * The general model for a single part of a multipart message.
   */
  trait BodyPart extends jm.Multipart.BodyPart {

    /**
     * The entity of the part.
     */
    def entity: BodyPartEntity

    /**
     * The headers the part carries.
     */
    def headers: Seq[HttpHeader]

    /**
     * The potentially present `Content-Disposition` header.
     */
    def contentDispositionHeader: Option[`Content-Disposition`] =
      headers.collectFirst { case x: `Content-Disposition` => x }

    /**
     * The parameters of the potentially present `Content-Disposition` header.
     * Returns an empty map if no such header is present.
     */
    def dispositionParams: Map[String, String] =
      contentDispositionHeader match {
        case Some(`Content-Disposition`(_, params)) => params
        case None                                   => Map.empty
      }

    /**
     * The [[pekko.http.scaladsl.model.headers.ContentDispositionType]] of the potentially present `Content-Disposition` header.
     */
    def dispositionType: Option[ContentDispositionType] =
      contentDispositionHeader.map(_.dispositionType)

    def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[BodyPart.Strict]

    /** Java API */
    def getEntity: jm.BodyPartEntity = entity

    /** Java API */
    def getHeaders: java.lang.Iterable[jm.HttpHeader] = (headers: Seq[jm.HttpHeader]).asJava

    /** Java API */
    def getContentDispositionHeader: Optional[jm.headers.ContentDisposition] =
      OptionalUtil.convertOption(contentDispositionHeader)

    /** Java API */
    def getDispositionParams: java.util.Map[String, String] = dispositionParams.asJava

    /** Java API */
    def getDispositionType: Optional[jm.headers.ContentDispositionType] = OptionalUtil.convertOption(dispositionType)

    /** Java API */
    def toStrict(timeoutMillis: Long, materializer: Materializer): CompletionStage[? <: jm.Multipart.BodyPart.Strict] =
      toStrict(FiniteDuration(timeoutMillis, concurrent.duration.MILLISECONDS))(materializer).asJava
  }

  object BodyPart {

    /**
     * A [[BodyPart]] whose entity has already been loaded in its entirety and is therefore
     * full and readily available as a [[HttpEntity.Strict]].
     */
    trait Strict extends Multipart.BodyPart with jm.Multipart.BodyPart.Strict {
      override def entity: HttpEntity.Strict

      /** Java API */
      override def getEntity: jm.HttpEntity.Strict = entity
    }
  }

  private def strictify[BP <: Multipart.BodyPart, BPS <: Multipart.BodyPart.Strict](parts: Source[BP, Any])(
      f: BP => Future[BPS])(implicit fm: Materializer): Future[Seq[BPS]] = {
    parts.mapAsync(Int.MaxValue)(f).runWith(Sink.seq)
  }

  //////////////////////// CONCRETE multipart types /////////////////////////

  /**
   * Basic model for general multipart content as defined by http://tools.ietf.org/html/rfc2046.
   */
  sealed abstract class General extends Multipart with jm.Multipart.General {
    def parts: Source[Multipart.General.BodyPart, Any]

    def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.General.Strict] = {
      import fm.executionContext
      strictify(parts)(_.toStrict(timeout)).fast.map(General.Strict(mediaType, _))
    }

    /** Java API */
    override def getParts: JSource[? <: jm.Multipart.General.BodyPart, AnyRef] =
      super.getParts.asInstanceOf[JSource[? <: jm.Multipart.General.BodyPart, AnyRef]]

    /** Java API */
    override def toStrict(
        timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.General.Strict] =
      super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[Future[jm.Multipart.General.Strict]].asJava
  }
  object General {
    def apply(mediaType: MediaType.Multipart, parts: BodyPart.Strict*): Strict = Strict(mediaType, parts.toVector)

    def apply(_mediaType: MediaType.Multipart, _parts: Source[Multipart.General.BodyPart, Any]): Multipart.General =
      new Multipart.General {
        def mediaType = _mediaType
        def parts = _parts
        override def toString = s"General($mediaType, $parts)"
      }

    def unapply(value: Multipart.General): Option[(MediaType.Multipart, Source[Multipart.General.BodyPart, Any])] =
      Some(value.mediaType -> value.parts)

    /**
     * Strict [[General]] multipart content.
     */
    case class Strict(mediaType: MediaType.Multipart, strictParts: Seq[Multipart.General.BodyPart.Strict])
        extends Multipart.General with Multipart.Strict with jm.Multipart.General.Strict {
      def parts: Source[Multipart.General.BodyPart.Strict, Any] = Source(strictParts)
      override def toStrict(timeout: FiniteDuration)(implicit fm: Materializer) = FastFuture.successful(this)
      override def productPrefix = "General.Strict"

      /** Java API */
      override def getParts: JSource[jm.Multipart.General.BodyPart.Strict, AnyRef] =
        super.getParts.asInstanceOf[JSource[jm.Multipart.General.BodyPart.Strict, AnyRef]]

      /** Java API */
      override def getStrictParts: java.lang.Iterable[jm.Multipart.General.BodyPart.Strict] =
        super.getStrictParts.asInstanceOf[java.lang.Iterable[jm.Multipart.General.BodyPart.Strict]]
    }

    /**
     * Body part of the [[General]] model.
     */
    sealed abstract class BodyPart extends Multipart.BodyPart with jm.Multipart.General.BodyPart {
      def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.General.BodyPart.Strict] = {
        import fm.executionContext
        entity.toStrict(timeout).map(BodyPart.Strict(_, headers))
      }
      def toFormDataBodyPart: Try[Multipart.FormData.BodyPart]
      def toByteRangesBodyPart: Try[Multipart.ByteRanges.BodyPart]

      /** Java API */
      override def toStrict(
          timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.General.BodyPart.Strict] =
        super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[
          Future[jm.Multipart.General.BodyPart.Strict]].asJava

      private[BodyPart] def tryCreateFormDataBodyPart[T](
          f: (String, Map[String, String], Seq[HttpHeader]) => T): Try[T] = {
        val params = dispositionParams
        def create(nameKey: String, name: String): Try[T] =
          Success(f(name, params - nameKey, headers.filterNot(_.is("content-disposition"))))

        params.get("name") match {
          case Some(name) => create("name", name)
          case None       =>
            params.iterator.collectFirst {
              case (key, name) if "name".equalsIgnoreCase(key) && key.forall(_ <= 0x7F) => create(key, name)
            }.getOrElse(Failure(IllegalHeaderException(
              "multipart/form-data part must contain `Content-Disposition` header with `name` parameter")))
        }
      }
      private[BodyPart] def tryCreateByteRangesBodyPart[T](
          f: (ContentRange, RangeUnit, Seq[HttpHeader]) => T): Try[T] =
        headers.collectFirst { case x: `Content-Range` => x } match {
          case Some(`Content-Range`(unit, range)) => Success(f(range, unit, headers.filterNot(_.is("content-range"))))
          case None                               => Failure(IllegalHeaderException("multipart/byteranges part must contain `Content-Range` header"))
        }
    }
    object BodyPart {
      def apply(_entity: BodyPartEntity, _headers: Seq[HttpHeader] = Nil): Multipart.General.BodyPart =
        new Multipart.General.BodyPart {
          def entity = _entity
          def headers: Seq[HttpHeader] = _headers
          def toFormDataBodyPart: Try[Multipart.FormData.BodyPart] =
            tryCreateFormDataBodyPart(FormData.BodyPart(_, entity, _, _))
          def toByteRangesBodyPart: Try[Multipart.ByteRanges.BodyPart] =
            tryCreateByteRangesBodyPart(ByteRanges.BodyPart(_, entity, _, _))
          override def toString = s"General.BodyPart($entity, $headers)"
        }

      def unapply(value: BodyPart): Option[(BodyPartEntity, Seq[HttpHeader])] =
        Some(value.entity -> value.headers)

      /**
       * Strict [[General.BodyPart]].
       */
      case class Strict(entity: HttpEntity.Strict, headers: Seq[HttpHeader] = Nil)
          extends BodyPart with Multipart.BodyPart.Strict with jm.Multipart.General.BodyPart.Strict {
        override def toStrict(timeout: FiniteDuration)(
            implicit fm: Materializer): Future[Multipart.General.BodyPart.Strict] =
          FastFuture.successful(this)
        override def toFormDataBodyPart: Try[Multipart.FormData.BodyPart.Strict] =
          tryCreateFormDataBodyPart(FormData.BodyPart.Strict(_, entity, _, _))
        override def toByteRangesBodyPart: Try[Multipart.ByteRanges.BodyPart.Strict] =
          tryCreateByteRangesBodyPart(ByteRanges.BodyPart.Strict(_, entity, _, _))
        override def productPrefix = "General.BodyPart.Strict"
      }
    }
  }

  /**
   * Model for `multipart/form-data` content as defined in https://www.rfc-editor.org/rfc/rfc7578.html.
   * Multiple files for one field use separate parts with the same name.
   */
  sealed abstract class FormData extends Multipart with jm.Multipart.FormData {

    /**
     * Renders form data with an explicit outgoing filename encoding.
     * Existing overloads retain their current extended filename behavior.
     * A nonlegacy encoding overrides filename* only when filename is present.
     * Percent encoding requires support from the recipient; it does not change decoding.
     */
    override def toEntity(boundary: String, encoding: Multipart.FormData.FilenameEncoding): MessageEntity = {
      require(encoding != null, "filename encoding must not be null")
      val chunks = parts
        .via(BodyPartRenderer.streamed(boundary, 128, DefaultNoLogging, encoding))
        .flatMapConcat(ConstantFun.scalaIdentityFunction)
      HttpEntity.Chunked(mediaType.withBoundary(boundary), chunks)
    }

    def mediaType = MediaTypes.`multipart/form-data`

    def parts: Source[Multipart.FormData.BodyPart, Any]

    def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.FormData.Strict] = {
      import fm.executionContext
      strictify(parts)(_.toStrict(timeout)).fast.map(Multipart.FormData.Strict(_))
    }

    /** Java API */
    override def getParts: JSource[? <: jm.Multipart.FormData.BodyPart, AnyRef] =
      super.getParts.asInstanceOf[JSource[? <: jm.Multipart.FormData.BodyPart, AnyRef]]

    /** Java API */
    override def toStrict(
        timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.FormData.Strict] =
      super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[Future[jm.Multipart.FormData.Strict]].asJava
  }
  object FormData {

    /**
     * Outgoing filename encoding for `toEntity(boundary, encoding)`. This is the Java API's `FilenameEncoding`
     * type, so Scala code can use it and its values from here, without importing from `javadsl`.
     */
    type FilenameEncoding = jm.Multipart.FormData.FilenameEncoding

    /** The available outgoing filename encodings. */
    object FilenameEncoding {

      /** ASCII `filename` fallback plus an extended `filename*` parameter. This is what `toEntity` does by default. */
      val Extended: FilenameEncoding = jm.Multipart.FormData.FilenameEncoding.Extended

      /** ASCII `filename` only, replacing unsupported characters with `?`. */
      val Ascii: FilenameEncoding = jm.Multipart.FormData.FilenameEncoding.Ascii

      /** UTF-8 percent-encoded `filename` only. The recipient must support this encoding. */
      val PercentEncoded: FilenameEncoding = jm.Multipart.FormData.FilenameEncoding.PercentEncoded
    }

    /** INTERNAL API: adapt public Java accessors without casting the Multipart implementation. */
    @InternalApi
    private[http] def renderJava(value: jm.Multipart.FormData, boundary: String,
        encoding: jm.Multipart.FormData.FilenameEncoding): MessageEntity = {
      import pekko.http.impl.util.JavaMapping
      val parts = value.getParts.asScala.map { part =>
        val entity = JavaMapping.HttpEntity.toScala(part.getEntity) match {
          case entity: BodyPartEntity => entity
          case _                      => throw new IllegalArgumentException("Expected a body part entity")
        }
        BodyPart(part.getName, entity, part.getAdditionalDispositionParams.asScala.toMap,
          scala.jdk.CollectionConverters.IterableHasAsScala(part.getAdditionalHeaders).asScala.iterator
            .map(JavaMapping.HttpHeader.toScala).toVector)
      }
      FormData(parts).toEntity(boundary, encoding)
    }

    /** INTERNAL API: preserve strict output when adapting public Java accessors. */
    @InternalApi
    private[http] def renderJavaStrict(value: jm.Multipart.FormData.Strict, boundary: String,
        encoding: jm.Multipart.FormData.FilenameEncoding): HttpEntity.Strict = {
      import pekko.http.impl.util.JavaMapping
      val parts = value.getStrictParts.asScala.iterator.map { part =>
        val entity = JavaMapping.HttpEntity.toScala(part.getEntity) match {
          case entity: HttpEntity.Strict => entity
          case _                         => throw new IllegalArgumentException("Expected a strict entity")
        }
        BodyPart.Strict(part.getName, entity, part.getAdditionalDispositionParams.asScala.toMap,
          scala.jdk.CollectionConverters.IterableHasAsScala(part.getAdditionalHeaders).asScala.iterator
            .map(JavaMapping.HttpHeader.toScala).toVector)
      }.toVector
      Strict(parts).toEntity(boundary, encoding)
    }

    def apply(parts: Multipart.FormData.BodyPart.Strict*): Multipart.FormData.Strict = Strict(parts.toVector)
    def apply(parts: Multipart.FormData.BodyPart*): Multipart.FormData = Multipart.FormData(Source(parts.toVector))

    // FIXME: SI-2991 workaround - two functions below. Remove when (hopefully) this issue is fixed
    /** INTERNAL API */
    @InternalApi
    private[pekko] def createStrict(parts: Multipart.FormData.BodyPart.Strict*): Multipart.FormData.Strict =
      Strict(parts.toVector)

    /** INTERNAL API */
    @InternalApi
    private[pekko] def createNonStrict(parts: Multipart.FormData.BodyPart*): Multipart.FormData =
      Multipart.FormData(Source(parts.toVector))

    /** INTERNAL API */
    @InternalApi
    private[pekko] def createStrict(
        fields: Map[String, pekko.http.javadsl.model.HttpEntity.Strict]): Multipart.FormData.Strict =
      Multipart.FormData.Strict {
        fields.iterator.map {
          case (name, entity: pekko.http.scaladsl.model.HttpEntity.Strict) =>
            Multipart.FormData.BodyPart.Strict(name, entity)
          case _ => throw new IllegalStateException("Entity is expected to be strict.")
        }.to(scala.collection.immutable.IndexedSeq)
      }

    /** INTERNAL API */
    @InternalApi
    private[pekko] def createSource(
        parts: Source[pekko.http.javadsl.model.Multipart.FormData.BodyPart, ?]): Multipart.FormData = {
      apply(parts.asInstanceOf[Source[Multipart.FormData.BodyPart, Any]])
    }

    def apply(fields: Map[String, HttpEntity.Strict]): Multipart.FormData.Strict = Multipart.FormData.Strict {
      fields.iterator.map { case (name, entity) => Multipart.FormData.BodyPart.Strict(name, entity) }.to(
        scala.collection.immutable.IndexedSeq)
    }

    def apply(_parts: Source[Multipart.FormData.BodyPart, Any]): Multipart.FormData =
      new Multipart.FormData {
        def parts = _parts
        override def toString = s"FormData($parts)"
      }

    /**
     * Creates a FormData instance that contains a single part backed by the given file.
     *
     * To create an instance with several parts or for multiple files, use
     * `FormData(BodyPart.fromFile("field1", ...), BodyPart.fromFile("field2", ...)`
     */
    def fromFile(name: String, contentType: ContentType, file: File, chunkSize: Int = -1): Multipart.FormData =
      fromPath(name, contentType, file.toPath, chunkSize)

    /**
     * Creates a FormData instance that contains a single part backed by the given file.
     *
     * To create an instance with several parts or for multiple files, use
     * `FormData(BodyPart.fromPath("field1", ...), BodyPart.fromPath("field2", ...)`
     */
    def fromPath(name: String, contentType: ContentType, file: Path, chunkSize: Int = -1): Multipart.FormData =
      Multipart.FormData(Source.single(Multipart.FormData.BodyPart.fromPath(name, contentType, file, chunkSize)))

    /**
     * Strict [[FormData]].
     */
    case class Strict(strictParts: Seq[Multipart.FormData.BodyPart.Strict])
        extends FormData with Multipart.Strict with jm.Multipart.FormData.Strict {
      override def toEntity(boundary: String, encoding: Multipart.FormData.FilenameEncoding): HttpEntity.Strict = {
        require(encoding != null, "filename encoding must not be null")
        HttpEntity(mediaType.withBoundary(boundary),
          BodyPartRenderer.strict(strictParts, boundary, 128, DefaultNoLogging, encoding))
      }

      def parts: Source[Multipart.FormData.BodyPart.Strict, Any] = Source(strictParts)
      override def toStrict(timeout: FiniteDuration)(implicit fm: Materializer) = FastFuture.successful(this)
      override def productPrefix = "FormData.Strict"

      /** Java API */
      override def getParts: JSource[jm.Multipart.FormData.BodyPart.Strict, AnyRef] =
        super.getParts.asInstanceOf[JSource[jm.Multipart.FormData.BodyPart.Strict, AnyRef]]

      /** Java API */
      override def getStrictParts: java.lang.Iterable[jm.Multipart.FormData.BodyPart.Strict] =
        super.getStrictParts.asInstanceOf[java.lang.Iterable[jm.Multipart.FormData.BodyPart.Strict]]
    }

    /**
     * Body part of the [[FormData]] model.
     */
    sealed abstract class BodyPart extends Multipart.BodyPart with jm.Multipart.FormData.BodyPart {

      /**
       * The name of this part.
       */
      def name: String

      /**
       * The Content-Disposition parameters, not including the `name` parameter.
       */
      def additionalDispositionParams: Map[String, String]

      /**
       * Part headers, not including the Content-Disposition header.
       */
      def additionalHeaders: Seq[HttpHeader]

      override def headers = contentDispositionHeader.get +: additionalHeaders
      override def contentDispositionHeader = Some(`Content-Disposition`(dispositionType.get, dispositionParams))
      override def dispositionParams = additionalDispositionParams.updated("name", name)
      override def dispositionType = Some(ContentDispositionTypes.`form-data`)

      /**
       * The value of the `filename` Content-Disposition parameter, if available.
       */
      def filename: Option[String] = additionalDispositionParams.get("filename")

      /**
       * The value of the `filename` Content-Disposition parameter, if available, percent-decoded as UTF-8.
       *
       * RFC 7578 allows senders to percent-encode non-ASCII filenames, e.g. `filename="caf%C3%A9.txt"`.
       * Use this accessor only when clients are known to do so: a literal `%` is also valid in a filename.
       * If the value is not valid percent-encoded UTF-8 (e.g. `100%.txt`), it is returned unchanged.
       *
       * The result is untrusted client input. Sanitize it before using it as a file system path.
       */
      def percentDecodedFilename: Option[String] = filename.map(MultipartFilenameDecoding.decode)

      def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.FormData.BodyPart.Strict] = {
        import fm.executionContext
        entity.toStrict(timeout).map(Multipart.FormData.BodyPart.Strict(name, _, additionalDispositionParams,
          additionalHeaders))
      }

      /** Java API */
      def getName: String = name

      /** Java API */
      def getAdditionalDispositionParams: java.util.Map[String, String] = additionalDispositionParams.asJava

      /** Java API */
      def getAdditionalHeaders: java.lang.Iterable[jm.HttpHeader] =
        (additionalHeaders: Seq[jm.HttpHeader]).asJava

      /** Java API */
      def getFilename: Optional[String] = filename.asJava

      /** Java API */
      override def toStrict(
          timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.FormData.BodyPart.Strict] =
        super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[
          Future[jm.Multipart.FormData.BodyPart.Strict]].asJava
    }
    object BodyPart {
      def apply(_name: String, _entity: BodyPartEntity,
          _additionalDispositionParams: Map[String, String] = Map.empty,
          _additionalHeaders: Seq[HttpHeader] = Nil): Multipart.FormData.BodyPart =
        new Multipart.FormData.BodyPart {
          def name = _name
          def additionalDispositionParams = _additionalDispositionParams
          def additionalHeaders = _additionalHeaders
          def entity = _entity
          override def toString = s"FormData.BodyPart($name, $entity, $additionalDispositionParams, $additionalHeaders)"
        }

      /**
       * Creates a BodyPart backed by a File that will be streamed using a FileSource.
       */
      def fromFile(name: String, contentType: ContentType, file: File, chunkSize: Int = -1): BodyPart =
        fromPath(name, contentType, file.toPath, chunkSize)

      /**
       * Creates a BodyPart backed by a file that will be streamed using a FileSource.
       */
      def fromPath(name: String, contentType: ContentType, file: Path, chunkSize: Int = -1): BodyPart =
        BodyPart(name, HttpEntity.fromPath(contentType, file, chunkSize), Map("filename" -> file.getFileName.toString))

      def unapply(value: BodyPart): Option[(String, BodyPartEntity, Map[String, String], Seq[HttpHeader])] =
        Some((value.name, value.entity, value.additionalDispositionParams, value.additionalHeaders))

      /**
       * Strict [[FormData.BodyPart]].
       */
      case class Strict(name: String, entity: HttpEntity.Strict,
          additionalDispositionParams: Map[String, String] = Map.empty,
          additionalHeaders: Seq[HttpHeader] = Nil)
          extends Multipart.FormData.BodyPart with Multipart.BodyPart.Strict
          with jm.Multipart.FormData.BodyPart.Strict {
        override def toStrict(timeout: FiniteDuration)(
            implicit fm: Materializer): Future[Multipart.FormData.BodyPart.Strict] =
          FastFuture.successful(this)
        override def productPrefix = "FormData.BodyPart.Strict"
      }

      /** INTERNAL API */
      @InternalApi
      private[pekko] object Builder {
        def create(_name: String, _entity: BodyPartEntity,
            _additionalDispositionParams: Map[String, String],
            _additionalHeaders: Iterable[pekko.http.javadsl.model.HttpHeader]): Multipart.FormData.BodyPart = {
          val _headers = _additionalHeaders.to(Seq).map { case h: pekko.http.scaladsl.model.HttpHeader => h }
          apply(_name, _entity, _additionalDispositionParams, _headers)
        }
      }

      /** INTERNAL API */
      @InternalApi
      private[pekko] object StrictBuilder {
        def createStrict(_name: String, _entity: HttpEntity.Strict,
            _additionalDispositionParams: Map[String, String],
            _additionalHeaders: Iterable[pekko.http.javadsl.model.HttpHeader]): Multipart.FormData.BodyPart.Strict = {
          val _headers = _additionalHeaders.to(Seq).map { case h: pekko.http.scaladsl.model.HttpHeader => h }
          Strict(_name, _entity, _additionalDispositionParams, _headers)
        }
      }
    }
  }

  /**
   * Model for `multipart/byteranges` content as defined by
   * https://www.rfc-editor.org/rfc/rfc9110.html#section-14.6
   */
  sealed abstract class ByteRanges extends Multipart with jm.Multipart.ByteRanges {
    def mediaType = MediaTypes.`multipart/byteranges`
    def parts: Source[Multipart.ByteRanges.BodyPart, Any]
    def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.ByteRanges.Strict] = {
      import fm.executionContext
      strictify(parts)(_.toStrict(timeout)).fast.map(ByteRanges.Strict(_))
    }

    /** Java API */
    override def getParts: JSource[? <: jm.Multipart.ByteRanges.BodyPart, AnyRef] =
      super.getParts.asInstanceOf[JSource[? <: jm.Multipart.ByteRanges.BodyPart, AnyRef]]

    /** Java API */
    override def toStrict(
        timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.ByteRanges.Strict] =
      super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[Future[jm.Multipart.ByteRanges.Strict]].asJava
  }
  object ByteRanges {
    def apply(parts: Multipart.ByteRanges.BodyPart.Strict*): Strict = Strict(parts.toVector)

    def apply(_parts: Source[Multipart.ByteRanges.BodyPart, Any]): Multipart.ByteRanges =
      new Multipart.ByteRanges {
        def parts = _parts
        override def toString = s"ByteRanges($parts)"
      }

    /**
     * INTERNAL API
     *
     * For sources that have to emit the bytes of all parts themselves, for example to read them through one file
     * handle. The marshaller still negotiates the media type and selects the boundary. There is no stream of parts.
     */
    @InternalApi
    private[http] def fromEntity(renderEntity: (String, LoggingAdapter) => MessageEntity): Multipart.ByteRanges =
      new Multipart.ByteRanges {
        def parts: Source[Multipart.ByteRanges.BodyPart, Any] =
          throw new UnsupportedOperationException("These ByteRanges can only be rendered with toEntity")
        override def toEntity(boundary: String, log: LoggingAdapter): MessageEntity = {
          BodyPartRenderer.requireValidBoundary(boundary)
          renderEntity(boundary, log)
        }
        override def toString = "ByteRanges(<entity>)"
      }

    /**
     * Strict [[ByteRanges]].
     */
    case class Strict(strictParts: Seq[Multipart.ByteRanges.BodyPart.Strict])
        extends Multipart.ByteRanges with Multipart.Strict with jm.Multipart.ByteRanges.Strict {
      def parts: Source[Multipart.ByteRanges.BodyPart.Strict, Any] = Source(strictParts)
      override def toStrict(timeout: FiniteDuration)(implicit fm: Materializer) = FastFuture.successful(this)
      override def productPrefix = "ByteRanges.Strict"

      /** Java API */
      override def getParts: JSource[jm.Multipart.ByteRanges.BodyPart.Strict, AnyRef] =
        super.getParts.asInstanceOf[JSource[jm.Multipart.ByteRanges.BodyPart.Strict, AnyRef]]

      /** Java API */
      override def getStrictParts: java.lang.Iterable[jm.Multipart.ByteRanges.BodyPart.Strict] =
        super.getStrictParts.asInstanceOf[java.lang.Iterable[jm.Multipart.ByteRanges.BodyPart.Strict]]
    }

    /**
     * Body part of the [[ByteRanges]] model.
     */
    sealed abstract class BodyPart extends Multipart.BodyPart with jm.Multipart.ByteRanges.BodyPart {

      /**
       * The [[ContentRange]] contained in this part.
       */
      def contentRange: ContentRange

      /**
       * The [[pekko.http.scaladsl.model.headers.RangeUnit]] for the `contentRange`.
       */
      def rangeUnit: RangeUnit

      /**
       * Part headers, not including the Content-Range header.
       */
      def additionalHeaders: Seq[HttpHeader]

      /**
       * The `Content-Range` header of this part.
       */
      def contentRangeHeader = `Content-Range`(rangeUnit, contentRange)

      override def headers = contentRangeHeader +: additionalHeaders
      def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[Multipart.ByteRanges.BodyPart.Strict] = {
        import fm.executionContext
        entity.toStrict(timeout).map(Multipart.ByteRanges.BodyPart.Strict(contentRange, _, rangeUnit,
          additionalHeaders))
      }

      /** Java API */
      def getContentRange: jm.ContentRange = contentRange

      /** Java API */
      def getRangeUnit: RangeUnit = rangeUnit

      /** Java API */
      def getAdditionalHeaders: java.lang.Iterable[jm.HttpHeader] =
        (additionalHeaders: Seq[jm.HttpHeader]).asJava

      /** Java API */
      def getContentRangeHeader: jm.headers.ContentRange = contentRangeHeader

      /** Java API */
      override def toStrict(
          timeoutMillis: Long, materializer: Materializer): CompletionStage[jm.Multipart.ByteRanges.BodyPart.Strict] =
        super.toStrict(timeoutMillis, materializer).asScala.asInstanceOf[Future[
          jm.Multipart.ByteRanges.BodyPart.Strict]].asJava
    }
    object BodyPart {
      def apply(_contentRange: ContentRange, _entity: BodyPartEntity, _rangeUnit: RangeUnit = RangeUnits.Bytes,
          _additionalHeaders: Seq[HttpHeader] = Nil): Multipart.ByteRanges.BodyPart =
        new Multipart.ByteRanges.BodyPart {
          def contentRange = _contentRange
          def entity = _entity
          def rangeUnit = _rangeUnit
          def additionalHeaders = _additionalHeaders
          override def toString = s"ByteRanges.BodyPart($contentRange, $entity, $rangeUnit, $additionalHeaders)"
        }

      def unapply(value: Multipart.ByteRanges.BodyPart)
          : Option[(ContentRange, BodyPartEntity, RangeUnit, Seq[HttpHeader])] =
        Some((value.contentRange, value.entity, value.rangeUnit, value.additionalHeaders))

      /**
       * Strict [[ByteRanges.BodyPart]].
       */
      case class Strict(contentRange: ContentRange, entity: HttpEntity.Strict, rangeUnit: RangeUnit = RangeUnits.Bytes,
          additionalHeaders: Seq[HttpHeader] = Nil)
          extends Multipart.ByteRanges.BodyPart with Multipart.BodyPart.Strict
          with jm.Multipart.ByteRanges.BodyPart.Strict {
        override def toStrict(timeout: FiniteDuration)(
            implicit fm: Materializer): Future[Multipart.ByteRanges.BodyPart.Strict] =
          FastFuture.successful(this)
        override def productPrefix = "ByteRanges.BodyPart.Strict"
      }
    }
  }
}
