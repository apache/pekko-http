/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.settings

import java.util

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.actor.{ ActorSystem, ClassicActorSystemProvider }
import pekko.annotation.DoNotInherit
import pekko.http.impl.settings.ParserSettingsImpl
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.{ settings => js }
import pekko.util.Helpers.toRootLowerCase

/**
 * Public API but not intended for subclassing
 */
@DoNotInherit
abstract class ParserSettings private[pekko] () extends pekko.http.javadsl.settings.ParserSettings {
  self: ParserSettingsImpl =>
  def maxUriLength: Int
  def maxMethodLength: Int
  def maxResponseReasonLength: Int
  def maxHeaderNameLength: Int
  def maxHeaderValueLength: Int
  def maxHeaderCount: Int

  /**
   * The size limit, in bytes, for each incoming HTTP/1 field section. Long.MaxValue disables this limit.
   *
   * @since 2.1.0
   */
  def maxHttp1FieldSectionSize: Long = Long.MaxValue

  def maxContentLength: Long
  def maxToStrictBytes: Long
  def maxChunkExtLength: Int
  def maxChunkSize: Int
  def maxChunkCount: Int

  /**
   * The maximum number of body parts a multipart entity may consist of.
   *
   * @since 2.0.0
   */
  def maxPartCount: Int
  def maxCommentParsingDepth: Int
  def uriParsingMode: Uri.ParsingMode
  def cookieParsingMode: ParserSettings.CookieParsingMode
  def illegalHeaderWarnings: Boolean
  def ignoreIllegalHeaderFor: Set[String]
  def errorLoggingVerbosity: ParserSettings.ErrorLoggingVerbosity
  def illegalResponseHeaderNameProcessingMode: ParserSettings.IllegalResponseHeaderNameProcessingMode
  def illegalResponseHeaderValueProcessingMode: ParserSettings.IllegalResponseHeaderValueProcessingMode
  def conflictingContentTypeHeaderProcessingMode: ParserSettings.ConflictingContentTypeHeaderProcessingMode
  def headerValueCacheLimits: Map[String, Int]
  def includeTlsSessionInfoHeader: Boolean
  def includeSslSessionAttribute: Boolean
  def customMethods: String => Option[HttpMethod]
  def customStatusCodes: Int => Option[StatusCode]
  def customMediaTypes: MediaTypes.FindCustom
  def modeledHeaderParsing: Boolean

  /**
   * Whether the lines of the HTTP/1 start-line and header section must end with CRLF. When `false`, a bare LF is
   * accepted as a line end as well.
   *
   * @since 2.1.0
   */
  def strictLineParsing: Boolean = true

  /* Java APIs */
  override def getCookieParsingMode: js.ParserSettings.CookieParsingMode = this.cookieParsingMode
  override def getHeaderValueCacheLimits: util.Map[String, Int] = this.headerValueCacheLimits.asJava
  override def getMaxChunkExtLength = this.maxChunkExtLength
  override def getMaxChunkCount = this.maxChunkCount

  /**
   * @since 2.0.0
   */
  override def getMaxPartCount = this.maxPartCount
  override def getUriParsingMode: pekko.http.javadsl.model.Uri.ParsingMode = this.uriParsingMode
  override def getMaxHeaderCount = this.maxHeaderCount

  /**
   * @since 2.1.0
   */
  override def getMaxHttp1FieldSectionSize: Long = this.maxHttp1FieldSectionSize
  override def getMaxContentLength = this.maxContentLength
  override def getMaxToStrictBytes = this.maxToStrictBytes
  override def getMaxHeaderValueLength = this.maxHeaderValueLength
  override def getIncludeTlsSessionInfoHeader = this.includeTlsSessionInfoHeader
  override def getIncludeSslSessionAttribute = this.includeSslSessionAttribute
  override def getIllegalHeaderWarnings = this.illegalHeaderWarnings
  override def getIgnoreIllegalHeaderFor = this.ignoreIllegalHeaderFor
  override def getMaxHeaderNameLength = this.maxHeaderNameLength
  override def getMaxChunkSize = this.maxChunkSize
  override def getMaxResponseReasonLength = this.maxResponseReasonLength
  override def getMaxUriLength = this.maxUriLength
  override def getMaxMethodLength = this.maxMethodLength
  override def getMaxCommentParsingDepth: Int = this.maxCommentParsingDepth
  override def getErrorLoggingVerbosity: js.ParserSettings.ErrorLoggingVerbosity = this.errorLoggingVerbosity
  override def getIllegalResponseHeaderNameProcessingMode = this.illegalResponseHeaderNameProcessingMode
  override def getIllegalResponseHeaderValueProcessingMode = this.illegalResponseHeaderValueProcessingMode
  override def getConflictingContentTypeHeaderProcessingMode = this.conflictingContentTypeHeaderProcessingMode

  override def getCustomMethods =
    (t: String) => (self.customMethods(t): Option[pekko.http.javadsl.model.HttpMethod]).toJava
  override def getCustomStatusCodes =
    (t: Int) => (self.customStatusCodes(t): Option[pekko.http.javadsl.model.StatusCode]).toJava
  override def getCustomMediaTypes =
    (mainType: String, subType: String) =>
      (self.customMediaTypes(mainType, subType): Option[pekko.http.javadsl.model.MediaType]).toJava
  def getModeledHeaderParsing: Boolean = this.modeledHeaderParsing

  /**
   * @since 2.1.0
   */
  override def getStrictLineParsing: Boolean = this.strictLineParsing

  // override for more specific return type
  override def withMaxUriLength(newValue: Int): ParserSettings = self.copy(maxUriLength = newValue)
  override def withMaxMethodLength(newValue: Int): ParserSettings = self.copy(maxMethodLength = newValue)
  override def withMaxResponseReasonLength(newValue: Int): ParserSettings =
    self.copy(maxResponseReasonLength = newValue)
  override def withMaxHeaderNameLength(newValue: Int): ParserSettings = self.copy(maxHeaderNameLength = newValue)
  override def withMaxHeaderValueLength(newValue: Int): ParserSettings = self.copy(maxHeaderValueLength = newValue)
  override def withMaxHeaderCount(newValue: Int): ParserSettings = self.copy(maxHeaderCount = newValue)

  /**
   * Returns settings with the given incoming HTTP/1 field-section limit, in bytes. Use Long.MaxValue to disable it.
   *
   * @since 2.1.0
   */
  override def withMaxHttp1FieldSectionSize(newValue: Long): ParserSettings =
    self.copy(maxHttp1FieldSectionSize = newValue)
  override def withMaxContentLength(newValue: Long): ParserSettings =
    self.copy(maxContentLengthSetting = Some(newValue))
  def withMaxContentLength(newValue: Option[Long]): ParserSettings = self.copy(maxContentLengthSetting = newValue)
  override def withMaxToStrictBytes(newValue: Long): ParserSettings = self.copy(maxToStrictBytes = newValue)
  override def withMaxChunkExtLength(newValue: Int): ParserSettings = self.copy(maxChunkExtLength = newValue)
  override def withMaxChunkSize(newValue: Int): ParserSettings = self.copy(maxChunkSize = newValue)
  override def withMaxChunkCount(newValue: Int): ParserSettings = self.copy(maxChunkCount = newValue)

  /**
   * @since 2.0.0
   */
  override def withMaxPartCount(newValue: Int): ParserSettings = self.copy(maxPartCount = newValue)
  override def withMaxCommentParsingDepth(newValue: Int): ParserSettings = self.copy(maxCommentParsingDepth = newValue)
  override def withIllegalHeaderWarnings(newValue: Boolean): ParserSettings =
    self.copy(illegalHeaderWarnings = newValue)
  override def withIncludeTlsSessionInfoHeader(newValue: Boolean): ParserSettings =
    self.copy(includeTlsSessionInfoHeader = newValue)
  override def withIncludeSslSessionAttribute(newValue: Boolean): ParserSettings =
    self.copy(includeSslSessionAttribute = newValue)
  override def withModeledHeaderParsing(newValue: Boolean): ParserSettings = self.copy(modeledHeaderParsing = newValue)

  /**
   * @since 2.1.0
   */
  override def withStrictLineParsing(newValue: Boolean): ParserSettings = self.copy(strictLineParsing = newValue)
  override def withIgnoreIllegalHeaderFor(newValue: List[String]): ParserSettings =
    self.copy(ignoreIllegalHeaderFor = newValue.map(toRootLowerCase).toSet)

  // overloads for idiomatic Scala use
  def withUriParsingMode(newValue: Uri.ParsingMode): ParserSettings = self.copy(uriParsingMode = newValue)
  def withCookieParsingMode(newValue: ParserSettings.CookieParsingMode): ParserSettings =
    self.copy(cookieParsingMode = newValue)
  def withErrorLoggingVerbosity(newValue: ParserSettings.ErrorLoggingVerbosity): ParserSettings =
    self.copy(errorLoggingVerbosity = newValue)
  def withHeaderValueCacheLimits(newValue: Map[String, Int]): ParserSettings =
    self.copy(headerValueCacheLimits = newValue)
  def withCustomMethods(methods: HttpMethod*): ParserSettings = {
    val map = methods.map(m => m.name -> m).toMap
    self.copy(customMethods = map.get)
  }
  def withCustomStatusCodes(codes: StatusCode*): ParserSettings = {
    val map = codes.map(c => c.intValue -> c).toMap
    self.copy(customStatusCodes = map.get)
  }
  def withCustomMediaTypes(types: MediaType*): ParserSettings = {
    val map = types.map(c => (c.mainType, c.subType) -> c).toMap
    self.copy(customMediaTypes = (main, sub) => map.get((main, sub)))
  }
  def withIllegalResponseHeaderNameProcessingMode(
      newValue: ParserSettings.IllegalResponseHeaderNameProcessingMode): ParserSettings =
    self.copy(illegalResponseHeaderNameProcessingMode = newValue)
  def withIllegalResponseHeaderValueProcessingMode(
      newValue: ParserSettings.IllegalResponseHeaderValueProcessingMode): ParserSettings =
    self.copy(illegalResponseHeaderValueProcessingMode = newValue)
  def withConflictingContentTypeHeaderProcessingMode(
      newValue: ParserSettings.ConflictingContentTypeHeaderProcessingMode): ParserSettings =
    self.copy(conflictingContentTypeHeaderProcessingMode = newValue)
}

object ParserSettings {
  sealed trait CookieParsingMode extends pekko.http.javadsl.settings.ParserSettings.CookieParsingMode
  object CookieParsingMode {
    case object RFC6265 extends CookieParsingMode
    case object Raw extends CookieParsingMode

    def apply(mode: String): CookieParsingMode = mode.toRootLowerCase match {
      case "rfc6265" => RFC6265
      case "raw"     => Raw
    }
  }

  sealed trait ErrorLoggingVerbosity extends pekko.http.javadsl.settings.ParserSettings.ErrorLoggingVerbosity
  object ErrorLoggingVerbosity {
    case object Off extends ErrorLoggingVerbosity
    case object Simple extends ErrorLoggingVerbosity
    case object Full extends ErrorLoggingVerbosity

    def apply(string: String): ErrorLoggingVerbosity =
      string.toRootLowerCase match {
        case "off"    => Off
        case "simple" => Simple
        case "full"   => Full
        case x        => throw new IllegalArgumentException(s"[$x] is not a legal `error-logging-verbosity` setting")
      }
  }

  sealed trait IllegalResponseHeaderValueProcessingMode
      extends pekko.http.javadsl.settings.ParserSettings.IllegalResponseHeaderValueProcessingMode
  object IllegalResponseHeaderValueProcessingMode {
    case object Error extends IllegalResponseHeaderValueProcessingMode
    case object Warn extends IllegalResponseHeaderValueProcessingMode
    case object Ignore extends IllegalResponseHeaderValueProcessingMode

    def apply(string: String): IllegalResponseHeaderValueProcessingMode =
      string.toRootLowerCase match {
        case "error"  => Error
        case "warn"   => Warn
        case "ignore" => Ignore
        case x        => throw new IllegalArgumentException(
            s"[$x] is not a legal `illegal-response-header-value-processing-mode` setting")
      }
  }

  sealed trait IllegalResponseHeaderNameProcessingMode
      extends pekko.http.javadsl.settings.ParserSettings.IllegalResponseHeaderNameProcessingMode
  object IllegalResponseHeaderNameProcessingMode {
    case object Error extends IllegalResponseHeaderNameProcessingMode
    case object Warn extends IllegalResponseHeaderNameProcessingMode
    case object Ignore extends IllegalResponseHeaderNameProcessingMode

    def apply(string: String): IllegalResponseHeaderNameProcessingMode =
      string.toRootLowerCase match {
        case "error"  => Error
        case "warn"   => Warn
        case "ignore" => Ignore
        case x        => throw new IllegalArgumentException(
            s"[$x] is not a legal `illegal-response-header-name-processing-mode` setting")
      }
  }

  sealed trait ConflictingContentTypeHeaderProcessingMode
      extends pekko.http.javadsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
  object ConflictingContentTypeHeaderProcessingMode {
    case object Error extends ConflictingContentTypeHeaderProcessingMode
    case object First extends ConflictingContentTypeHeaderProcessingMode
    case object Last extends ConflictingContentTypeHeaderProcessingMode
    case object NoContentType extends ConflictingContentTypeHeaderProcessingMode

    def apply(string: String): ConflictingContentTypeHeaderProcessingMode =
      string.toRootLowerCase match {
        case "error"           => Error
        case "first"           => First
        case "last"            => Last
        case "no-content-type" => NoContentType
        case x                 => throw new IllegalArgumentException(
            s"[$x] is not a legal `conflicting-content-type-header-processing-mode` setting")
      }
  }

  def apply(system: ActorSystem): ParserSettings = forServer(system)
  def apply(system: ClassicActorSystemProvider): ParserSettings = forServer(system)
  implicit def default(implicit system: ClassicActorSystemProvider): ParserSettings = forServer(system)

  def forServer(implicit system: ClassicActorSystemProvider): ParserSettings =
    ParserSettingsImpl.forServer(system.classicSystem.settings.config)
  def forClient(implicit system: ClassicActorSystemProvider): ParserSettings =
    ParserSettingsImpl.fromSubConfig(system.classicSystem.settings.config,
      system.classicSystem.settings.config.getConfig("pekko.http.client.parsing"))
}
