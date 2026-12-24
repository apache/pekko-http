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

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Optional;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpMessage;
import org.apache.pekko.util.Helpers;

/**
 * Companion class for the {@link ModeledCustomHeader} class. It offers methods to create {@link
 * ModeledCustomHeader} from {@code String} or {@link HttpHeader}.
 */
public abstract class ModeledCustomHeaderFactory<H extends ModeledCustomHeader> {

  private static Class<?> resolveModeledType(Class<?> current) {
    while (current != null && current != ModeledCustomHeaderFactory.class) {
      final Type genericSuper = current.getGenericSuperclass();
      if (genericSuper instanceof ParameterizedType) {
        final ParameterizedType pt = (ParameterizedType) genericSuper;
        if (pt.getRawType() == ModeledCustomHeaderFactory.class) {
          final Type arg = pt.getActualTypeArguments()[0];
          if (arg instanceof Class<?>) {
            return (Class<?>) arg;
          }
          if (arg instanceof ParameterizedType) {
            final Type rawArg = ((ParameterizedType) arg).getRawType();
            if (rawArg instanceof Class<?>) {
              return (Class<?>) rawArg;
            }
          }
          return null;
        }
      }
      current = current.getSuperclass();
    }
    return null;
  }

  public abstract String name();

  public String lowercaseName() {
    return Helpers.toRootLowerCase(name());
  }

  /** Parses the value checking that the format is correct. It may throw if value is not correct */
  protected abstract H parse(final String value);

  /**
   * Creates a new {@code ModeledCustomHeader} from the value checking that the format is correct.
   * It may throw if value is not correct
   */
  public H create(final String value) {
    return parse(value);
  }

  /**
   * Transforms an {@code HttpHeader} to this {@code ModeledCustomHeader} if the name and value are
   * correct. It may throw in case of malformed headers
   */
  public Optional<H> from(final HttpHeader header) {
    if (header.lowercaseName().equals(lowercaseName())) {
      return Optional.of(parse(header.value()));
    }
    return Optional.empty();
  }

  /**
   * Parses the first field in the message whose name matches this factory, ignoring case. Returns
   * an empty optional only when the field is absent. This does not change the message or try
   * subsequent occurrences after a parse error.
   *
   * @throws RuntimeException if the factory's parser rejects the value
   * @since 2.1.0
   */
  @SuppressWarnings("unchecked")
  public Optional<H> findIn(final HttpMessage message) {
    final Optional<HttpHeader> header = message.getHeader(lowercaseName());
    if (!header.isPresent()) return Optional.empty();
    final HttpHeader found = header.get();
    // Already modeled as this factory's concrete type: return the instance without reparsing. The
    // type is resolved only here, so raw fields and factories that never call this are unaffected.
    if (found instanceof ModeledCustomHeader) {
      final Class<?> modeledType = resolveModeledType(getClass());
      if (modeledType != null && modeledType.isInstance(found)) {
        return Optional.of((H) found);
      }
    }
    return Optional.of(parse(found.value()));
  }
}
