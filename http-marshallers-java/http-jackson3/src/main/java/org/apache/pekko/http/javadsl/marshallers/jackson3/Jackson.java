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

package org.apache.pekko.http.javadsl.marshallers.jackson3;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;
import java.util.function.BiConsumer;
import org.apache.pekko.http.javadsl.marshalling.Marshaller;
import org.apache.pekko.http.javadsl.model.HttpEntity;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.RequestEntity;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.http.scaladsl.model.ErrorInfo;
import org.apache.pekko.http.scaladsl.model.ExceptionWithErrorInfo;
import org.apache.pekko.util.ByteString;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.util.BufferRecycler;
import tools.jackson.core.util.JsonRecyclerPools;
import tools.jackson.core.util.RecyclerPool;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.json.JsonMapper;

/** A JSON marshaller/unmarshaller using the Jackson library. */
public class Jackson {
  private static final String CONFIG_PATH = "pekko.http.marshallers.jackson3";

  private static final ObjectMapper defaultObjectMapper = createMapper();

  /** INTERNAL API */
  public static class JacksonUnmarshallingException extends ExceptionWithErrorInfo {
    /**
     * Creates a new JacksonUnmarshallingException.
     *
     * @param expectedType the expected type that was being unmarshalled
     * @param cause the underlying exception
     */
    public JacksonUnmarshallingException(Class<?> expectedType, Exception cause) {
      super(
          new ErrorInfo(
              "Cannot unmarshal JSON as " + expectedType.getSimpleName(), cause.getMessage()),
          cause);
    }
  }

  /**
   * Returns a marshaller that converts a value of type {@code T} to a JSON {@link RequestEntity}
   * using the default {@link ObjectMapper}.
   *
   * @param <T> the type of the value to marshal
   */
  public static <T> Marshaller<T, RequestEntity> marshaller() {
    return marshaller(defaultObjectMapper);
  }

  /**
   * Returns a marshaller that converts a value of type {@code T} to a JSON {@link RequestEntity}
   * using the given {@link ObjectMapper}.
   *
   * @param <T> the type of the value to marshal
   * @param mapper the ObjectMapper to use for serialization
   */
  public static <T> Marshaller<T, RequestEntity> marshaller(ObjectMapper mapper) {
    return Marshaller.wrapEntity(
        u -> toJSON(mapper, u), Marshaller.stringToEntity(), MediaTypes.APPLICATION_JSON);
  }

  /**
   * Returns a marshaller that converts a value of type {@code T} to a JSON {@link RequestEntity}
   * using a mapper that is built from the given builder, see {@link #mapperBuilder()}.
   *
   * <p>The mapper is built when this method is called, so later changes to the builder do not
   * affect the result.
   *
   * @param <T> the type of the value to marshal
   * @param builder the builder of the ObjectMapper to use for serialization
   * @since 2.1.0
   */
  public static <T> Marshaller<T, RequestEntity> marshaller(MapperBuilder<?, ?> builder) {
    return marshaller(builder.build());
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link ByteString} to a value of the given type
   * using the default {@link ObjectMapper}.
   *
   * @param <T> the target type
   * @param expectedType the class of the target type
   */
  public static <T> Unmarshaller<ByteString, T> byteStringUnmarshaller(Class<T> expectedType) {
    return byteStringUnmarshaller(defaultObjectMapper, expectedType);
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link HttpEntity} to a value of the given type
   * using the default {@link ObjectMapper}.
   *
   * @param <T> the target type
   * @param expectedType the class of the target type
   */
  public static <T> Unmarshaller<HttpEntity, T> unmarshaller(Class<T> expectedType) {
    return unmarshaller(defaultObjectMapper, expectedType);
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link HttpEntity} to a value of the given type
   * using the given {@link ObjectMapper}.
   *
   * @param <T> the target type
   * @param mapper the ObjectMapper to use for deserialization
   * @param expectedType the class of the target type
   */
  public static <T> Unmarshaller<HttpEntity, T> unmarshaller(
      ObjectMapper mapper, Class<T> expectedType) {
    return Unmarshaller.forMediaType(MediaTypes.APPLICATION_JSON, Unmarshaller.entityToString())
        .thenApply(s -> fromJSON(mapper, s, expectedType));
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link ByteString} to a value of the given type
   * using the given {@link ObjectMapper}.
   *
   * @param <T> the target type
   * @param mapper the ObjectMapper to use for deserialization
   * @param expectedType the class of the target type
   */
  public static <T> Unmarshaller<ByteString, T> byteStringUnmarshaller(
      ObjectMapper mapper, Class<T> expectedType) {
    return Unmarshaller.sync(s -> fromJSON(mapper, s.utf8String(), expectedType));
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link HttpEntity} to a value of the given type
   * using a mapper that is built from the given builder, see {@link #mapperBuilder()}.
   *
   * <p>The mapper is built when this method is called, so later changes to the builder do not
   * affect the result.
   *
   * @param <T> the target type
   * @param builder the builder of the ObjectMapper to use for deserialization
   * @param expectedType the class of the target type
   * @since 2.1.0
   */
  public static <T> Unmarshaller<HttpEntity, T> unmarshaller(
      MapperBuilder<?, ?> builder, Class<T> expectedType) {
    return unmarshaller(builder.build(), expectedType);
  }

  /**
   * Returns an unmarshaller that converts a JSON {@link ByteString} to a value of the given type
   * using a mapper that is built from the given builder, see {@link #mapperBuilder()}.
   *
   * <p>The mapper is built when this method is called, so later changes to the builder do not
   * affect the result.
   *
   * @param <T> the target type
   * @param builder the builder of the ObjectMapper to use for deserialization
   * @param expectedType the class of the target type
   * @since 2.1.0
   */
  public static <T> Unmarshaller<ByteString, T> byteStringUnmarshaller(
      MapperBuilder<?, ?> builder, Class<T> expectedType) {
    return byteStringUnmarshaller(builder.build(), expectedType);
  }

  private static String toJSON(ObjectMapper mapper, Object object) {
    try {
      return mapper.writeValueAsString(object);
    } catch (JacksonException e) {
      throw new IllegalArgumentException("Cannot marshal to JSON: " + object, e);
    }
  }

  private static <T> T fromJSON(ObjectMapper mapper, String json, Class<T> expectedType) {
    try {
      return mapper.readerFor(expectedType).readValue(json);
    } catch (JacksonException e) {
      throw new JacksonUnmarshallingException(expectedType, e);
    }
  }

  /**
   * Returns a new {@link JsonMapper.Builder} that is set up like the default mapper of this module.
   * All of that setup is taken from the {@code pekko.http.marshallers.jackson3} config: the stream
   * constraints, the buffer recycler pool and the Jackson features (by default {@link
   * DeserializationFeature#FAIL_ON_UNKNOWN_PROPERTIES} is enabled).
   *
   * <p>Change what you need on the builder and either build the mapper yourself, to pass it to the
   * methods that take an {@link ObjectMapper}, or pass the builder to {@link
   * #marshaller(MapperBuilder)}, {@link #unmarshaller(MapperBuilder, Class)} or {@link
   * #byteStringUnmarshaller(MapperBuilder, Class)}.
   *
   * @since 2.1.0
   */
  public static JsonMapper.Builder mapperBuilder() {
    return mapperBuilder(defaultConfig());
  }

  private static Config defaultConfig() {
    return ConfigFactory.load().getConfig(CONFIG_PATH);
  }

  private static ObjectMapper createMapper() {
    return createMapper(defaultConfig());
  }

  static JsonFactory createJsonFactory(final Config config) {
    StreamReadConstraints streamReadConstraints =
        StreamReadConstraints.builder()
            .maxNestingDepth(config.getInt("read.max-nesting-depth"))
            .maxNumberLength(config.getInt("read.max-number-length"))
            .maxStringLength(config.getInt("read.max-string-length"))
            .maxNameLength(config.getInt("read.max-name-length"))
            .maxDocumentLength(config.getLong("read.max-document-length"))
            .maxTokenCount(config.getLong("read.max-token-count"))
            .build();
    StreamWriteConstraints streamWriteConstraints =
        StreamWriteConstraints.builder()
            .maxNestingDepth(config.getInt("write.max-nesting-depth"))
            .build();
    JsonFactoryBuilder builder =
        JsonFactory.builder()
            .streamReadConstraints(streamReadConstraints)
            .streamWriteConstraints(streamWriteConstraints)
            .recyclerPool(getBufferRecyclerPool(config));
    forEachFeature(
        config,
        "stream-read-features",
        StreamReadFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "stream-write-features",
        StreamWriteFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "json-read-features",
        JsonReadFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "json-write-features",
        JsonWriteFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    return builder.build();
  }

  static ObjectMapper createMapper(final Config config) {
    return mapperBuilder(config).build();
  }

  static JsonMapper.Builder mapperBuilder(final Config config) {
    JsonMapper.Builder builder = JsonMapper.builder(createJsonFactory(config));
    // the features that this module sets by default are in its reference.conf
    configureFeatures(config, builder);
    return builder;
  }

  private static void configureFeatures(final Config config, JsonMapper.Builder builder) {
    forEachFeature(
        config,
        "serialization-features",
        SerializationFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "deserialization-features",
        DeserializationFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "mapper-features",
        MapperFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "datetime-features",
        DateTimeFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
    forEachFeature(
        config,
        "enum-features",
        EnumFeature.class,
        (feature, enabled) -> builder.configure(feature, enabled));
  }

  private static <F extends Enum<F>> void forEachFeature(
      final Config config, String path, Class<F> featureType, BiConsumer<F, Boolean> configure) {
    Config features = config.getConfig(path);
    for (String name : features.root().keySet()) {
      F feature;
      try {
        feature = Enum.valueOf(featureType, name);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "Unknown Jackson feature [" + name + "] in config [" + CONFIG_PATH + "." + path + "]",
            e);
      }
      configure.accept(feature, features.getBoolean(ConfigUtil.quoteString(name)));
    }
  }

  private static RecyclerPool<BufferRecycler> getBufferRecyclerPool(final Config cfg) {
    final String poolType = cfg.getString("buffer-recycler.pool-instance");
    return switch (poolType) {
      case "thread-local" -> JsonRecyclerPools.threadLocalPool();
      case "concurrent-deque" -> JsonRecyclerPools.newConcurrentDequePool();
      case "shared-concurrent-deque" -> JsonRecyclerPools.sharedConcurrentDequePool();
      case "bounded" ->
          JsonRecyclerPools.newBoundedPool(cfg.getInt("buffer-recycler.bounded-pool-size"));
      case "non-recycling" -> JsonRecyclerPools.nonRecyclingPool();
      default -> throw new IllegalArgumentException("Unknown recycler-pool: " + poolType);
    };
  }
}
