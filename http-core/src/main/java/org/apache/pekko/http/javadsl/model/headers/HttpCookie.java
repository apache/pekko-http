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

package org.apache.pekko.http.javadsl.model.headers;

import java.util.Optional;
import java.util.OptionalLong;
import org.apache.pekko.annotation.DoNotInherit;
import org.apache.pekko.http.javadsl.model.DateTime;
import org.apache.pekko.util.OptionalUtil;
import scala.jdk.javaapi.OptionConverters;

@DoNotInherit
public abstract class HttpCookie {
  public abstract String name();

  public abstract String value();

  public abstract HttpCookiePair pair();

  public abstract Optional<DateTime> getExpires();

  public abstract OptionalLong getMaxAge();

  public abstract Optional<String> getDomain();

  public abstract Optional<String> getPath();

  public abstract boolean secure();

  public abstract boolean httpOnly();

  /** Returns whether the typed Partitioned attribute is enabled. */
  public boolean partitioned() {
    return false;
  }

  public abstract Optional<String> getExtension();

  public abstract Optional<SameSite> getSameSite();

  public static HttpCookie create(String name, String value) {
    return new org.apache.pekko.http.scaladsl.model.headers.HttpCookie(
        name,
        value,
        OptionalUtil.<org.apache.pekko.http.scaladsl.model.DateTime>scalaNone(),
        OptionalUtil.scalaNone(),
        OptionalUtil.<String>scalaNone(),
        OptionalUtil.<String>scalaNone(),
        false,
        false,
        OptionalUtil.<String>scalaNone(),
        OptionalUtil.<org.apache.pekko.http.scaladsl.model.headers.SameSite>scalaNone());
  }

  public static HttpCookie create(
      String name, String value, Optional<String> domain, Optional<String> path) {
    return new org.apache.pekko.http.scaladsl.model.headers.HttpCookie(
        name,
        value,
        OptionalUtil.<org.apache.pekko.http.scaladsl.model.DateTime>scalaNone(),
        OptionalUtil.scalaNone(),
        OptionConverters.toScala(domain),
        OptionConverters.toScala(path),
        false,
        false,
        OptionalUtil.<String>scalaNone(),
        OptionalUtil.<org.apache.pekko.http.scaladsl.model.headers.SameSite>scalaNone());
  }

  @SuppressWarnings("unchecked")
  public static HttpCookie create(
      String name,
      String value,
      Optional<DateTime> expires,
      OptionalLong maxAge,
      Optional<String> domain,
      Optional<String> path,
      boolean secure,
      boolean httpOnly,
      Optional<String> extension,
      Optional<SameSite> sameSite) {
    return new org.apache.pekko.http.scaladsl.model.headers.HttpCookie(
        name,
        value,
        OptionalUtil
            .<DateTime, org.apache.pekko.http.scaladsl.model.DateTime>convertOptionalToScala(
                expires),
        OptionalUtil.convertOptionalToScala(maxAge),
        OptionConverters.toScala(domain),
        OptionConverters.toScala(path),
        secure,
        httpOnly,
        OptionConverters.toScala(extension),
        OptionConverters.toScala(sameSite.map(SameSite::asScala)));
  }

  /** Returns a copy of this HttpCookie instance with the given expiration set. */
  public abstract HttpCookie withExpires(DateTime dateTime);

  /**
   * Returns a copy of this HttpCookie instance with the given max age set. A value of zero or less
   * means that the cookie has already expired (RFC 6265 section 5.2.2).
   */
  public abstract HttpCookie withMaxAge(long maxAge);

  /** Returns a copy of this HttpCookie instance with the given domain set. */
  public abstract HttpCookie withDomain(String domain);

  /** Returns a copy of this HttpCookie instance with the given path set. */
  public abstract HttpCookie withPath(String path);

  /** Returns a copy of this HttpCookie instance with the given secure flag set. */
  public abstract HttpCookie withSecure(boolean secure);

  /**
   * Returns a copy with the typed Partitioned attribute enabled or disabled. Browsers require
   * Secure for partitioned cookies; this method does not change Secure or the raw extension.
   */
  public HttpCookie withPartitioned(boolean partitioned) {
    return create(
            name(),
            value(),
            getExpires(),
            getMaxAge(),
            getDomain(),
            getPath(),
            secure(),
            httpOnly(),
            getExtension(),
            getSameSite())
        .withPartitioned(partitioned);
  }

  /** Returns a copy of this HttpCookie instance with the given http-only flag set. */
  public abstract HttpCookie withHttpOnly(boolean httpOnly);

  /** Returns a copy of this HttpCookie instance with the given {@link SameSite} set. */
  public abstract HttpCookie withSameSite(SameSite sameSite);

  /** Returns a copy of this HttpCookie instance with the given Optional {@link SameSite} set. */
  public abstract HttpCookie withSameSite(Optional<SameSite> sameSite);

  /** Returns a copy of this HttpCookie instance with the given extension set. */
  public abstract HttpCookie withExtension(String extension);
}
