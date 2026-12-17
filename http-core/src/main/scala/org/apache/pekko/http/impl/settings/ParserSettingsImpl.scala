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

package org.apache.pekko.http.impl.settings

import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.util._
import pekko.http.scaladsl.model._
import pekko.http.scaladsl.settings.ParserSettings
import pekko.http.scaladsl.settings.ParserSettings.{
  ConflictingContentTypeHeaderProcessingMode,
  CookieParsingMode,
  ErrorLoggingVerbosity,
  IllegalResponseHeaderNameProcessingMode,
  IllegalResponseHeaderValueProcessingMode
}
import pekko.util.ConstantFun
import pekko.util.Helpers.toRootLowerCase

import com.typesafe.config.Config

/** INTERNAL API */
@InternalApi
private[pekko] final case class ParserSettingsImpl(
    maxUriLength: Int,
    maxMethodLength: Int,
    maxResponseReasonLength: Int,
    maxHeaderNameLength: Int,
    maxHeaderValueLength: Int,
    maxHeaderCount: Int,
    maxContentLengthSetting: Option[Long],
    maxToStrictBytes: Long,
    maxChunkExtLength: Int,
    maxChunkSize: Int,
    maxChunkCount: Int,
    maxPartCount: Int,
    maxCommentParsingDepth: Int,
    uriParsingMode: Uri.ParsingMode,
    cookieParsingMode: CookieParsingMode,
    illegalHeaderWarnings: Boolean,
    ignoreIllegalHeaderFor: Set[String],
    errorLoggingVerbosity: ErrorLoggingVerbosity,
    illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode,
    illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode,
    conflictingContentTypeHeaderProcessingMode: ConflictingContentTypeHeaderProcessingMode,
    headerValueCacheLimits: Map[String, Int],
    includeTlsSessionInfoHeader: Boolean,
    includeSslSessionAttribute: Boolean,
    modeledHeaderParsing: Boolean,
    customMethods: String => Option[HttpMethod],
    customStatusCodes: Int => Option[StatusCode],
    customMediaTypes: MediaTypes.FindCustom,
    override val strictLineParsing: Boolean,
    override val maxHttp1FieldSectionSize: Long)
    extends pekko.http.scaladsl.settings.ParserSettings {

  // `strictLineParsing` was added in 2.1.0, as the last parameter. The constructor, `copy` and (in the companion)
  // `apply` without it preserve the descriptors that code compiled against 2.0.x uses.
  def this(
      maxUriLength: Int,
      maxMethodLength: Int,
      maxResponseReasonLength: Int,
      maxHeaderNameLength: Int,
      maxHeaderValueLength: Int,
      maxHeaderCount: Int,
      maxContentLengthSetting: Option[Long],
      maxToStrictBytes: Long,
      maxChunkExtLength: Int,
      maxChunkSize: Int,
      maxChunkCount: Int,
      maxPartCount: Int,
      maxCommentParsingDepth: Int,
      uriParsingMode: Uri.ParsingMode,
      cookieParsingMode: CookieParsingMode,
      illegalHeaderWarnings: Boolean,
      ignoreIllegalHeaderFor: Set[String],
      errorLoggingVerbosity: ErrorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode,
      illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode: ConflictingContentTypeHeaderProcessingMode,
      headerValueCacheLimits: Map[String, Int],
      includeTlsSessionInfoHeader: Boolean,
      includeSslSessionAttribute: Boolean,
      modeledHeaderParsing: Boolean,
      customMethods: String => Option[HttpMethod],
      customStatusCodes: Int => Option[StatusCode],
      customMediaTypes: MediaTypes.FindCustom) =
    this(
      maxUriLength, maxMethodLength, maxResponseReasonLength, maxHeaderNameLength, maxHeaderValueLength,
      maxHeaderCount, maxContentLengthSetting, maxToStrictBytes, maxChunkExtLength, maxChunkSize,
      maxChunkCount, maxPartCount, maxCommentParsingDepth, uriParsingMode, cookieParsingMode,
      illegalHeaderWarnings, ignoreIllegalHeaderFor, errorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode, illegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode, headerValueCacheLimits, includeTlsSessionInfoHeader,
      includeSslSessionAttribute, modeledHeaderParsing, customMethods, customStatusCodes, customMediaTypes,
      ParserSettingsImpl.DefaultStrictLineParsing, Long.MaxValue)

  def copy(
      maxUriLength: Int,
      maxMethodLength: Int,
      maxResponseReasonLength: Int,
      maxHeaderNameLength: Int,
      maxHeaderValueLength: Int,
      maxHeaderCount: Int,
      maxContentLengthSetting: Option[Long],
      maxToStrictBytes: Long,
      maxChunkExtLength: Int,
      maxChunkSize: Int,
      maxChunkCount: Int,
      maxPartCount: Int,
      maxCommentParsingDepth: Int,
      uriParsingMode: Uri.ParsingMode,
      cookieParsingMode: CookieParsingMode,
      illegalHeaderWarnings: Boolean,
      ignoreIllegalHeaderFor: Set[String],
      errorLoggingVerbosity: ErrorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode,
      illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode: ConflictingContentTypeHeaderProcessingMode,
      headerValueCacheLimits: Map[String, Int],
      includeTlsSessionInfoHeader: Boolean,
      includeSslSessionAttribute: Boolean,
      modeledHeaderParsing: Boolean,
      customMethods: String => Option[HttpMethod],
      customStatusCodes: Int => Option[StatusCode],
      customMediaTypes: MediaTypes.FindCustom): ParserSettingsImpl =
    new ParserSettingsImpl(
      maxUriLength, maxMethodLength, maxResponseReasonLength, maxHeaderNameLength, maxHeaderValueLength,
      maxHeaderCount, maxContentLengthSetting, maxToStrictBytes, maxChunkExtLength, maxChunkSize,
      maxChunkCount, maxPartCount, maxCommentParsingDepth, uriParsingMode, cookieParsingMode,
      illegalHeaderWarnings, ignoreIllegalHeaderFor, errorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode, illegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode, headerValueCacheLimits, includeTlsSessionInfoHeader,
      includeSslSessionAttribute, modeledHeaderParsing, customMethods, customStatusCodes, customMediaTypes,
      strictLineParsing, maxHttp1FieldSectionSize)

  def copy(
      maxUriLength: Int = this.maxUriLength,
      maxMethodLength: Int = this.maxMethodLength,
      maxResponseReasonLength: Int = this.maxResponseReasonLength,
      maxHeaderNameLength: Int = this.maxHeaderNameLength,
      maxHeaderValueLength: Int = this.maxHeaderValueLength,
      maxHeaderCount: Int = this.maxHeaderCount,
      maxContentLengthSetting: Option[Long] = this.maxContentLengthSetting,
      maxToStrictBytes: Long = this.maxToStrictBytes,
      maxChunkExtLength: Int = this.maxChunkExtLength,
      maxChunkSize: Int = this.maxChunkSize,
      maxChunkCount: Int = this.maxChunkCount,
      maxPartCount: Int = this.maxPartCount,
      maxCommentParsingDepth: Int = this.maxCommentParsingDepth,
      uriParsingMode: Uri.ParsingMode = this.uriParsingMode,
      cookieParsingMode: CookieParsingMode = this.cookieParsingMode,
      illegalHeaderWarnings: Boolean = this.illegalHeaderWarnings,
      ignoreIllegalHeaderFor: Set[String] = this.ignoreIllegalHeaderFor,
      errorLoggingVerbosity: ErrorLoggingVerbosity = this.errorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode =
        this.illegalResponseHeaderNameProcessingMode,
      illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode =
        this.illegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode: ConflictingContentTypeHeaderProcessingMode =
        this.conflictingContentTypeHeaderProcessingMode,
      headerValueCacheLimits: Map[String, Int] = this.headerValueCacheLimits,
      includeTlsSessionInfoHeader: Boolean = this.includeTlsSessionInfoHeader,
      includeSslSessionAttribute: Boolean = this.includeSslSessionAttribute,
      modeledHeaderParsing: Boolean = this.modeledHeaderParsing,
      customMethods: String => Option[HttpMethod] = this.customMethods,
      customStatusCodes: Int => Option[StatusCode] = this.customStatusCodes,
      customMediaTypes: MediaTypes.FindCustom = this.customMediaTypes,
      strictLineParsing: Boolean = this.strictLineParsing,
      maxHttp1FieldSectionSize: Long = this.maxHttp1FieldSectionSize): ParserSettingsImpl =
    new ParserSettingsImpl(
      maxUriLength, maxMethodLength, maxResponseReasonLength, maxHeaderNameLength, maxHeaderValueLength,
      maxHeaderCount, maxContentLengthSetting, maxToStrictBytes, maxChunkExtLength, maxChunkSize,
      maxChunkCount, maxPartCount, maxCommentParsingDepth, uriParsingMode, cookieParsingMode,
      illegalHeaderWarnings, ignoreIllegalHeaderFor, errorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode, illegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode, headerValueCacheLimits, includeTlsSessionInfoHeader,
      includeSslSessionAttribute, modeledHeaderParsing, customMethods, customStatusCodes, customMediaTypes,
      strictLineParsing, maxHttp1FieldSectionSize)

  require(maxUriLength > 0, "max-uri-length must be > 0")
  require(maxMethodLength > 0, "max-method-length must be > 0")
  require(maxResponseReasonLength > 0, "max-response-reason-length must be > 0")
  require(maxHeaderNameLength > 0, "max-header-name-length must be > 0")
  require(maxHeaderValueLength > 0, "max-header-value-length must be > 0")
  require(maxHeaderCount > 0, "max-header-count must be > 0")
  require(maxHttp1FieldSectionSize > 0, "max-http1-field-section-size must be > 0")
  require(maxContentLengthSetting.forall(_ >= 0), "if set max-content-length must be >= 0")
  require(maxChunkExtLength > 0, "max-chunk-ext-length must be > 0")
  require(maxChunkSize > 0, "max-chunk-size must be > 0")
  require(maxChunkCount > 0, "max-chunk-count must be > 0")
  require(maxPartCount > 0, "max-part-count must be > 0")
  require(maxCommentParsingDepth > 0, "max-comment-parsing-depth must be > 0")

  override val defaultHeaderValueCacheLimit: Int = headerValueCacheLimits("default")

  override def headerValueCacheLimit(headerName: String): Int =
    headerValueCacheLimits.getOrElse(headerName, defaultHeaderValueCacheLimit)

  override def maxContentLength: Long =
    maxContentLengthSetting.getOrElse(
      throw new IllegalStateException(
        "Generic ParserSettings were created missing a server/client specific max-content-length setting. " +
        "Adapt settings in the config file or use ParserSettings.forClient or ParserSetting.forServer instead of ParserSettings.apply / ParserSettings.create."))

  override def productPrefix = "ParserSettings"
}

object ParserSettingsImpl extends SettingsCompanionImpl[ParserSettingsImpl]("pekko.http.parsing") {

  /** What `strict-line-parsing` is in `reference.conf`, for the 2.0.x constructor and `apply` that do not take it. */
  private[settings] final val DefaultStrictLineParsing = true

  // Preserve the 2.0.x `apply` descriptor, see the class.
  def apply(
      maxUriLength: Int,
      maxMethodLength: Int,
      maxResponseReasonLength: Int,
      maxHeaderNameLength: Int,
      maxHeaderValueLength: Int,
      maxHeaderCount: Int,
      maxContentLengthSetting: Option[Long],
      maxToStrictBytes: Long,
      maxChunkExtLength: Int,
      maxChunkSize: Int,
      maxChunkCount: Int,
      maxPartCount: Int,
      maxCommentParsingDepth: Int,
      uriParsingMode: Uri.ParsingMode,
      cookieParsingMode: CookieParsingMode,
      illegalHeaderWarnings: Boolean,
      ignoreIllegalHeaderFor: Set[String],
      errorLoggingVerbosity: ErrorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode: IllegalResponseHeaderNameProcessingMode,
      illegalResponseHeaderValueProcessingMode: IllegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode: ConflictingContentTypeHeaderProcessingMode,
      headerValueCacheLimits: Map[String, Int],
      includeTlsSessionInfoHeader: Boolean,
      includeSslSessionAttribute: Boolean,
      modeledHeaderParsing: Boolean,
      customMethods: String => Option[HttpMethod],
      customStatusCodes: Int => Option[StatusCode],
      customMediaTypes: MediaTypes.FindCustom): ParserSettingsImpl =
    new ParserSettingsImpl(
      maxUriLength, maxMethodLength, maxResponseReasonLength, maxHeaderNameLength, maxHeaderValueLength,
      maxHeaderCount, maxContentLengthSetting, maxToStrictBytes, maxChunkExtLength, maxChunkSize,
      maxChunkCount, maxPartCount, maxCommentParsingDepth, uriParsingMode, cookieParsingMode,
      illegalHeaderWarnings, ignoreIllegalHeaderFor, errorLoggingVerbosity,
      illegalResponseHeaderNameProcessingMode, illegalResponseHeaderValueProcessingMode,
      conflictingContentTypeHeaderProcessingMode, headerValueCacheLimits, includeTlsSessionInfoHeader,
      includeSslSessionAttribute, modeledHeaderParsing, customMethods, customStatusCodes, customMediaTypes,
      DefaultStrictLineParsing, Long.MaxValue)

  private val noCustomMethods: String => Option[HttpMethod] = ConstantFun.scalaAnyToNone
  private val noCustomStatusCodes: Int => Option[StatusCode] = ConstantFun.scalaAnyToNone
  private[ParserSettingsImpl] val noCustomMediaTypes: (String, String) => Option[MediaType] =
    ConstantFun.scalaAnyTwoToNone

  def forServer(root: Config): ParserSettings =
    fromSubConfig(root, root.getConfig("pekko.http.server.parsing"))

  def fromSubConfig(root: Config, inner: Config): ParserSettingsImpl = {
    val shared = root.getConfig(prefix)
    val c = inner.withFallback(shared)
    val cacheConfig = c.getConfig("header-cache")
    val fieldSectionSizeKey = "max-http1-field-section-size"
    // A null override must not discard a finite shared limit.
    val fieldSectionConfig = if (c.hasPath(fieldSectionSizeKey)) c else shared

    new ParserSettingsImpl(
      c.getIntBytes("max-uri-length"),
      c.getIntBytes("max-method-length"),
      c.getIntBytes("max-response-reason-length"),
      c.getIntBytes("max-header-name-length"),
      c.getIntBytes("max-header-value-length"),
      c.getIntBytes("max-header-count"),
      c.ifDefined("max-content-length", _.getPossiblyInfiniteBytes(_)),
      c.getPossiblyInfiniteBytes("max-to-strict-bytes"),
      c.getIntBytes("max-chunk-ext-length"),
      c.getIntBytes("max-chunk-size"),
      c.getIntBytes("max-chunk-count"),
      c.getIntBytes("max-part-count"),
      c.getInt("max-comment-parsing-depth"),
      Uri.ParsingMode(c.getString("uri-parsing-mode")),
      CookieParsingMode(c.getString("cookie-parsing-mode")),
      c.getBoolean("illegal-header-warnings"),
      c.getStringList("ignore-illegal-header-for").asScala.map(toRootLowerCase).toSet,
      ErrorLoggingVerbosity(c.getString("error-logging-verbosity")),
      IllegalResponseHeaderNameProcessingMode(c.getString("illegal-response-header-name-processing-mode")),
      IllegalResponseHeaderValueProcessingMode(c.getString("illegal-response-header-value-processing-mode")),
      ConflictingContentTypeHeaderProcessingMode(c.getString("conflicting-content-type-header-processing-mode")),
      cacheConfig.entrySet.asScala.iterator.map(kvp => kvp.getKey -> cacheConfig.getInt(kvp.getKey)).toMap,
      c.getBoolean("tls-session-info-header"),
      c.getBoolean("ssl-session-attribute"),
      c.getBoolean("modeled-header-parsing"),
      noCustomMethods,
      noCustomStatusCodes,
      noCustomMediaTypes,
      c.getBoolean("strict-line-parsing"),
      if (fieldSectionConfig.hasPath(fieldSectionSizeKey))
        fieldSectionConfig.getPossiblyInfiniteBytes(fieldSectionSizeKey)
      else Long.MaxValue)
  }

}
