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

package org.apache.pekko.http.impl.model.parser

import org.parboiled2.CharPredicate.Digit
import org.parboiled2.{ Parser, Rule1 }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.http.impl.model.parser.CharacterClasses.{ ALPHA, ALPHANUM }
import pekko.http.scaladsl.model.{ HttpHeader, ParsingException, RemoteAddress, TransferEncoding, TransferEncodings }
import pekko.http.scaladsl.model.headers._

/**
 * INTERNAL API.
 * Parser rules for all headers that can be parsed with one single rule.
 * All header rules that require more than one single rule are modelled in their own trait.
 */
@InternalApi
private[parser] trait SimpleHeaders {
  this: Parser with CommonRules with CommonActions with IpAddressParsing =>

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-14.3
  def `accept-ranges` = rule {
    (("none" | ignoreAsciiCase("none")) ~ !CharacterClasses.tchar ~ push(Nil)
    | listStart ~ oneOrMore(`range-unit`).separatedBy(listSep) ~ listEnd) ~ EOI ~>
    (`Accept-Ranges`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-allow-credentials-response-header
  // in addition to the spec we also allow for a `false` value
  def `access-control-allow-credentials` = rule(
    ("true" ~ push(`Access-Control-Allow-Credentials`(true))
    | "false" ~ push(`Access-Control-Allow-Credentials`(false))) ~ EOI)

  // https://www.w3.org/TR/cors/#access-control-allow-headers-response-header
  def `access-control-allow-headers` = rule {
    listStart ~ zeroOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Access-Control-Allow-Headers`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-allow-methods-response-header
  def `access-control-allow-methods` = rule {
    listStart ~ zeroOrMore(httpMethodDef).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Access-Control-Allow-Methods`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-allow-origin-response-header
  def `access-control-allow-origin` = rule(
    ws('*') ~ EOI ~ push(`Access-Control-Allow-Origin`.`*`)
    | `origin-list-or-null` ~ EOI ~> (origins => `Access-Control-Allow-Origin`.forRange(HttpOriginRange(origins: _*))))

  // https://www.w3.org/TR/cors/#access-control-expose-headers-response-header
  def `access-control-expose-headers` = rule {
    listStart ~ zeroOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Access-Control-Expose-Headers`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-max-age-response-header
  def `access-control-max-age` = rule {
    `delta-seconds` ~ EOI ~> (`Access-Control-Max-Age`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-request-headers-request-header
  def `access-control-request-headers` = rule {
    listStart ~ zeroOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Access-Control-Request-Headers`(_))
  }

  // https://www.w3.org/TR/cors/#access-control-request-method-request-header
  def `access-control-request-method` = rule {
    httpMethodDef ~ EOI ~> (`Access-Control-Request-Method`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9111.html#section-5.1
  // Age is a singleton field. For a list-based value, use the first member and discard the others unchecked.
  def age = rule { `delta-seconds` ~ optional(',' ~ zeroOrMore(ANY)) ~ EOI ~> (Age(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.1
  def allow = rule {
    listStart ~ zeroOrMore(httpMethodDef).separatedBy(listSep) ~ listEnd ~ EOI ~> (Allow(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-11.6.2
  def authorization = rule { credentials ~ EOI ~> (Authorization(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-7.6.1
  def connection = rule {
    listStart ~ oneOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (Connection(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.4
  def `content-encoding`: Rule1[HttpHeader] = rule(
    listStart ~ oneOrMore(token ~> (x => HttpEncodings.getForKeyCaseInsensitive(x).getOrElse(HttpEncoding.custom(x))))
      .separatedBy(listSep) ~ listEnd ~ EOI ~> (`Content-Encoding`(_))
    // A received list can contain no codings, but the typed header represents at least one coding.
    | capture(listEnd) ~ EOI ~> ((value: String) => RawHeader("content-encoding", value)))

  // RFC 9110 sections 8.5 and 8.5.1: list of language tags, not language ranges.
  def `content-language` = rule {
    listStart ~ zeroOrMore(`content-language-tag`).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Content-Language`(_))
  }

  private def `content-language-tag`: Rule1[Language] = rule {
    capture(oneOrMore(ALPHA)) ~ zeroOrMore('-' ~ capture(oneOrMore(ALPHANUM))) ~>
    ((primary: String, subTags: Seq[String]) => Language(primary, subTags))
  }

  // Content-Length: https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6
  def `content-length` = rule {
    capture(oneOrMore(Digit)) ~ OWS ~ EOI ~> { (digits: String) =>
      val length = digits.toLongOption.getOrElse(
        throw ParsingException("`Content-Length` header value must not exceed 63-bit integer range"))
      `Content-Length`(length)
    }
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.7
  def `content-location` = rule {
    // we are bit more relaxed than the spec here by also parsing a potential fragment
    // but catch it in the `Content-Location` instance validation (with a `require` in the constructor)
    uriReference ~ EOI ~> (`Content-Location`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-14.4
  def `content-range` = rule {
    `byte-content-range` ~ EOI ~> (`Content-Range`(_, _)) | `other-content-range` ~ EOI ~> (`Content-Range`(_, _))
  }

  // https://tools.ietf.org/html/rfc6265#section-4.2
  def `cookie` = rule {
    oneOrMore(`optional-cookie-pair`).separatedBy(';' ~ OWS) ~ EOI ~> { pairs =>
      val validPairs = pairs.collect { case Some(p) => p }
      `Cookie`.apply {
        if (validPairs.nonEmpty) validPairs
        // Parsing infrastructure requires to return an HttpHeader value here but it is not possible
        // to create a Cookie header without elements, so we throw here. This will 1) log a warning
        // provide the complete content of the header as a RawHeader
        else throw HeaderParser.EmptyCookieException
      }
    }
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-6.6.1
  def `date` = rule {
    dateHeaderValue ~ EOI ~> (Date(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3
  def etag = rule { `entity-tag` ~ EOI ~> (ETag(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.1
  def `expect` = rule {
    ignoreAsciiCase("100-continue") ~ OWS ~ EOI ~ push(Expect.`100-continue`)
  }

  // https://www.rfc-editor.org/rfc/rfc9111.html#section-5.3
  def `expires` = rule { `expires-date` ~ EOI ~> (Expires(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-7.2
  // We don't accept scoped IPv6 addresses as they should not appear in the Host header,
  // see also https://issues.apache.org/bugzilla/show_bug.cgi?id=35122 (WONTFIX in Apache 2 issue) and
  // https://bugzilla.mozilla.org/show_bug.cgi?id=464162 (FIXED in mozilla)
  // Also: an empty hostnames with a non-empty port value (as in `Host: :8080`) are *allowed*,
  // see http://trac.tools.ietf.org/wg/httpbis/trac/ticket/92
  def host = rule {
    runSubParser(newUriParser(_).`hostAndPort-pushed`) ~ EOI ~> (Host(_, _))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.1
  def `if-match` = rule(
    ws('*') ~ EOI ~ push(`If-Match`.`*`)
    | listStart ~ oneOrMore(`entity-tag`).separatedBy(
      listSep) ~ listEnd ~ EOI ~> (tags => `If-Match`(EntityTagRange(tags: _*))))

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.3
  def `if-modified-since` = rule { `HTTP-date` ~ EOI ~> (`If-Modified-Since`(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.2
  def `if-none-match` = rule {
    ws('*') ~ EOI ~ push(`If-None-Match`.`*`) |
    listStart ~ oneOrMore(`entity-tag`).separatedBy(
      listSep) ~ listEnd ~ EOI ~> (tags => `If-None-Match`(EntityTagRange(tags: _*)))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5
  def `if-range` = rule {
    (`entity-tag` ~> (Left(_)) | (`HTTP-date` | zeroAsMinDate ~ OWS) ~> (Right(_))) ~ EOI ~> (`If-Range`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.4
  def `if-unmodified-since` = rule { `HTTP-date` ~ EOI ~> (`If-Unmodified-Since`(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.2
  def `last-modified` = rule { `HTTP-date` ~ EOI ~> (`Last-Modified`(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.2
  def location = rule {
    uriReference ~ EOI ~> (Location(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-7.6.2
  def `max-forwards` = rule {
    capture(oneOrMore(Digit)) ~ OWS ~ EOI ~> { (digits: String) =>
      val count = digits.toLongOption.getOrElse(
        throw ParsingException("`Max-Forwards` header value must not exceed 63-bit integer range"))
      `Max-Forwards`(count)
    }
  }

  // http://tools.ietf.org/html/rfc6454#section-7
  def `origin` = rule { `origin-list-or-null` ~ EOI ~> (Origin(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-11.7.1
  def `proxy-authenticate` = rule {
    listStart ~ oneOrMore(challenge).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Proxy-Authenticate`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-11.7.2
  def `proxy-authorization` = rule { credentials ~ EOI ~> (`Proxy-Authorization`(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2
  def `range` = rule { `byte-ranges-specifier` /*| `other-ranges-specifier` */ ~ EOI ~> (Range(_, _)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.3
  def referer = rule {
    // we are bit more relaxed than the spec here by also parsing a potential fragment
    // but catch it in the `Referer` instance validation (with a `require` in the constructor)
    uriReference ~ EOI ~> (Referer(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.3
  def `retry-after` = rule {
    (`delta-seconds`    ~> (RetryAfterDuration(_)) |
    retryAfterDateValue ~> (RetryAfterDateTime(_))) ~ EOI ~> (`Retry-After`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.2.4
  def server = rule { products ~ EOI ~> (Server(_)) }

  // https://tools.ietf.org/html/rfc6797#section-6
  def `strict-transport-security` = {
    def directives =
      rule(
        // A longer directive name that only starts with `includeSubDomains` is an unrecognized directive.
        ignoreAsciiCase("includesubdomains") ~ !CharacterClasses.tchar ~ push(IncludeSubDomains)
        | ignoreAsciiCase("max-age=") ~ `delta-seconds` ~> (MaxAge(_)))
    def ignoredDirective = rule {
      token ~ optional(ws("=") ~ word) ~> ((k: String, v: Option[String]) => IgnoredDirective(k + v.getOrElse("")))
    }

    rule {
      oneOrMore(directives | ignoredDirective).separatedBy(OWS ~ oneOrMore(ws(";"))) ~ OWS ~ zeroOrMore(ws(";")) ~
      EOI ~>
      (`Strict-Transport-Security`.fromDirectives(_: _*))
    }
  }

  // RFC 9110 sections 10.1.4 and 12.4.2: TE can attach a weight to a transfer coding.
  def te = {
    def weightedCompressionCoding = rule {
      (ignoreAsciiCase("gzip") ~ push("gzip")
      | ignoreAsciiCase("deflate") ~ push("deflate")
      | ignoreAsciiCase("compress") ~ push("compress")) ~
      OWS ~ ws(';') ~ ignoreAsciiCase("q=") ~
      capture('0' ~ optional('.' ~ optional((1 to 3).times(Digit)))
        | '1' ~ optional('.' ~ optional((1 to 3).times('0')))) ~ OWS ~>
      ((name: String, weight: String) => TransferEncodings.Extension(name, Map("q" -> weight)): TransferEncoding)
    }

    rule {
      // Only TE interprets a following weight on a built-in coding. It comes first, because `transfer-coding` would
      // take the weight of a built-in coding as the parameter of an extension coding.
      listStart ~ oneOrMore(weightedCompressionCoding ~ !';' | `transfer-coding` ~ !';').separatedBy(listSep) ~
      listEnd ~ EOI ~> (TE(_))
    }
  }

  // https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1
  def `transfer-encoding` = rule {
    listStart ~ oneOrMore(`transfer-coding`).separatedBy(listSep) ~ listEnd ~ EOI ~> (`Transfer-Encoding`(_))
  }

  // https://tools.ietf.org/html/rfc6265
  def `set-cookie` = rule {
    `cookie-pair` ~> (_.toCookie) ~ zeroOrMore(ws(';') ~ `cookie-av`) ~ EOI ~> (`Set-Cookie`(_))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-7.8
  def upgrade = rule {
    listStart ~ oneOrMore(protocol).separatedBy(listSep) ~ listEnd ~ EOI ~> (Upgrade(_))
  }

  def protocol = rule {
    token ~ optional(ws("/") ~ token) ~> (UpgradeProtocol(_, _))
  }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-10.1.5
  def `user-agent` = rule { products ~ EOI ~> (`User-Agent`(_)) }

  // https://www.rfc-editor.org/rfc/rfc9110.html#section-11.6.1
  def `www-authenticate` = rule {
    listStart ~ oneOrMore(challenge).separatedBy(listSep) ~ listEnd ~ EOI ~> (`WWW-Authenticate`(_))
  }

  // X-Forwarded-For is a legacy field. RFC 7239 discusses how IPv6 address formatting differs from Forwarded:
  // https://www.rfc-editor.org/rfc/rfc7239.html#section-7.4
  def `x-forwarded-for` = {
    def addr =
      rule {
        // The spelling of the `unknown` placeholder is not standardized, so match it case-insensitively.
        (`ip-v4-address` | `ip-v6-address`) ~> (RemoteAddress(_)) |
        ignoreAsciiCase("unknown") ~ push(RemoteAddress.Unknown)
      }
    rule { listStart ~ oneOrMore(addr).separatedBy(listSep) ~ listEnd ~ EOI ~> (`X-Forwarded-For`(_)) }
  }

  // de-facto standard as per https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/X-Forwarded-Host
  def `x-forwarded-host` = rule {
    host ~> (hostHeader => `X-Forwarded-Host`(hostHeader.host))
  }

  // de-facto standard as per https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/X-Forwarded-Proto
  def `x-forwarded-proto` = rule {
    runSubParser(newUriParser(_).`scheme-pushed`) ~ EOI ~> (`X-Forwarded-Proto`(_))
  }

  def `x-real-ip` = rule {
    (`ip-v4-address` | `ip-v6-address`) ~ EOI ~> (b => `X-Real-Ip`(RemoteAddress(b)))
  }

  def trailer = rule {
    listStart ~ zeroOrMore(token).separatedBy(listSep) ~ listEnd ~ EOI ~> (Trailer(_))
  }
}
