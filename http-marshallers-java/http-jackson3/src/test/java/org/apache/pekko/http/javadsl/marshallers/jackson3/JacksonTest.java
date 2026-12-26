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

import static org.junit.jupiter.api.Assertions.*;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.http.javadsl.marshalling.Marshaller;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpEntity;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.RequestEntity;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.Test;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.util.BufferRecycler;
import tools.jackson.core.util.JsonRecyclerPools.BoundedPool;
import tools.jackson.core.util.RecyclerPool;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.json.JsonMapper;

public class JacksonTest extends JUnitJupiterRouteTest {

  public record SomeData(@com.fasterxml.jackson.annotation.JsonProperty("field") String field) {}

  public record OrderedData(String zebra, String apple, String mango) {}

  RequestEntity invalidEntity =
      HttpEntities.create(
          ContentTypes.APPLICATION_JSON, "{\"droids\":\"not the ones you are looking for\"}");

  @Override
  public Config additionalConfig() {
    return ConfigFactory.parseString("");
  }

  @Test
  public void failingToUnmarshallShouldProvideFailureDetails() throws Exception {
    try {
      CompletionStage<SomeData> unmarshalled =
          Jackson.unmarshaller(SomeData.class).unmarshal(invalidEntity, system());

      SomeData result = unmarshalled.toCompletableFuture().get(3, TimeUnit.SECONDS);
      fail("Invalid json should not parse to object");
    } catch (ExecutionException ex) {
      // CompletableFuture.get wraps in one layer of ExecutionException
      String message = ex.getCause().getMessage();
      assertTrue(
          message.startsWith("Cannot unmarshal JSON as SomeData: Unrecognized property \"droids\""),
          "Unexpected exception message: " + message);
    }
  }

  @Test
  public void detailsShouldBeHiddenFromResponseEntity() throws Exception {
    Route route =
        entity(Jackson.unmarshaller(SomeData.class), theData -> complete(theData.field()));

    runRoute(route.seal(), HttpRequest.PUT("/").withEntity(invalidEntity))
        .assertEntity("The request content was malformed:\nCannot unmarshal JSON as SomeData");
  }

  @Test
  public void configStreamReadsConstraints() throws Exception {
    final int maxNumLen = 987;
    final int maxNameLen = 54321;
    final int maxStringLen = 1234567;
    final long maxDocLen = 123456789L;
    final long maxTokenCount = 9876543210L;
    final int maxNestingDepth = 5;
    String configText =
        """
        read.max-number-length=%d
        read.max-name-length=%d
        read.max-string-length=%d
        read.max-document-length=%d
        read.max-token-count=%d
        read.max-nesting-depth=%d\
        """
            .formatted(
                maxNumLen, maxNameLen, maxStringLen, maxDocLen, maxTokenCount, maxNestingDepth);
    Config config = ConfigFactory.parseString(configText).withFallback(getDefaultConfig());
    JsonFactory jsonFactory = Jackson.createJsonFactory(config);
    StreamReadConstraints constraints = jsonFactory.streamReadConstraints();
    assertEquals(maxNumLen, constraints.getMaxNumberLength());
    assertEquals(maxNameLen, constraints.getMaxNameLength());
    assertEquals(maxStringLen, constraints.getMaxStringLength());
    assertEquals(maxDocLen, constraints.getMaxDocumentLength());
    assertEquals(maxTokenCount, constraints.getMaxTokenCount());
    assertEquals(maxNestingDepth, constraints.getMaxNestingDepth());
  }

  @Test
  public void configStreamWritesConstraints() throws Exception {
    final int maxNestingDepth = 5;
    String configText = "write.max-nesting-depth=" + maxNestingDepth;
    Config config = ConfigFactory.parseString(configText).withFallback(getDefaultConfig());
    JsonFactory jsonFactory = Jackson.createJsonFactory(config);
    StreamWriteConstraints constraints = jsonFactory.streamWriteConstraints();
    assertEquals(maxNestingDepth, constraints.getMaxNestingDepth());
  }

  @Test
  public void testDefaultFactory() throws Exception {
    JsonFactory jsonFactory = Jackson.createJsonFactory(getDefaultConfig());
    RecyclerPool<BufferRecycler> recyclerPool = jsonFactory._getRecyclerPool();
    assertEquals("ThreadLocalPool", recyclerPool.getClass().getSimpleName());
  }

  @Test
  public void testFactoryWithBufferRecyclerSetting() throws Exception {
    final String poolType = "bounded";
    final int poolSize = 10;
    String configText =
        """
        buffer-recycler.pool-instance=%s
        buffer-recycler.bounded-pool-size=%d\
        """
            .formatted(poolType, poolSize);
    Config config = ConfigFactory.parseString(configText).withFallback(getDefaultConfig());
    JsonFactory jsonFactory = Jackson.createJsonFactory(config);
    RecyclerPool<BufferRecycler> recyclerPool = jsonFactory._getRecyclerPool();
    assertEquals("BoundedPool", recyclerPool.getClass().getSimpleName());
    assertEquals(poolSize, ((BoundedPool) recyclerPool).capacity());
  }

  @Test
  public void configFeatures() throws Exception {
    Config defaults = getDefaultConfig();
    ObjectMapper defaultMapper = Jackson.createMapper(defaults);
    assertTrue(defaultMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
    assertFalse(defaultMapper.isEnabled(SerializationFeature.INDENT_OUTPUT));
    assertTrue(defaultMapper.isEnabled(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST));

    String configText =
        """
        serialization-features.INDENT_OUTPUT=on
        deserialization-features.FAIL_ON_UNKNOWN_PROPERTIES=off
        mapper-features.SORT_CREATOR_PROPERTIES_FIRST=off\
        """;
    Config config = ConfigFactory.parseString(configText).withFallback(defaults);
    ObjectMapper mapper = Jackson.createMapper(config);
    assertTrue(mapper.isEnabled(SerializationFeature.INDENT_OUTPUT));
    assertFalse(mapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
    assertFalse(mapper.isEnabled(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST));

    // changes to the builder take precedence over the config
    JsonMapper customized =
        Jackson.mapperBuilder(config).disable(SerializationFeature.INDENT_OUTPUT).build();
    assertFalse(customized.isEnabled(SerializationFeature.INDENT_OUTPUT));
    assertFalse(customized.isEnabled(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST));
  }

  @Test
  public void configFeaturesAreUsedForMarshalling() throws Exception {
    Config config =
        ConfigFactory.parseString("mapper-features.SORT_CREATOR_PROPERTIES_FIRST=off")
            .withFallback(getDefaultConfig());
    OrderedData data = new OrderedData("z", "a", "m");
    runRoute(
            complete(StatusCodes.OK, data, Jackson.marshaller(Jackson.createMapper(config))),
            HttpRequest.GET("/"))
        .assertEntity("{\"apple\":\"a\",\"mango\":\"m\",\"zebra\":\"z\"}");
  }

  @Test
  public void configFeaturesOfTheOtherKinds() throws Exception {
    ObjectMapper defaultMapper = Jackson.createMapper(getDefaultConfig());
    assertFalse(defaultMapper.isEnabled(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS));
    assertFalse(defaultMapper.isEnabled(EnumFeature.WRITE_ENUMS_TO_LOWERCASE));
    assertFalse(defaultMapper.isEnabled(StreamReadFeature.STRICT_DUPLICATE_DETECTION));
    assertTrue(defaultMapper.isEnabled(StreamWriteFeature.AUTO_CLOSE_TARGET));
    assertFalse(jsonFactory(defaultMapper).isEnabled(JsonReadFeature.ALLOW_SINGLE_QUOTES));
    assertFalse(jsonFactory(defaultMapper).isEnabled(JsonWriteFeature.ESCAPE_NON_ASCII));

    String configText =
        """
        datetime-features.WRITE_DATES_AS_TIMESTAMPS=on
        enum-features.WRITE_ENUMS_TO_LOWERCASE=on
        stream-read-features.STRICT_DUPLICATE_DETECTION=on
        stream-write-features.AUTO_CLOSE_TARGET=off
        json-read-features.ALLOW_SINGLE_QUOTES=on
        json-write-features.ESCAPE_NON_ASCII=on\
        """;
    Config config = ConfigFactory.parseString(configText).withFallback(getDefaultConfig());
    ObjectMapper mapper = Jackson.createMapper(config);
    assertTrue(mapper.isEnabled(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS));
    assertTrue(mapper.isEnabled(EnumFeature.WRITE_ENUMS_TO_LOWERCASE));
    assertTrue(mapper.isEnabled(StreamReadFeature.STRICT_DUPLICATE_DETECTION));
    assertFalse(mapper.isEnabled(StreamWriteFeature.AUTO_CLOSE_TARGET));
    assertTrue(jsonFactory(mapper).isEnabled(JsonReadFeature.ALLOW_SINGLE_QUOTES));
    assertTrue(jsonFactory(mapper).isEnabled(JsonWriteFeature.ESCAPE_NON_ASCII));
  }

  @Test
  public void configFeaturesOfTheJsonFactoryAreUsedForUnmarshalling() throws Exception {
    Config config =
        ConfigFactory.parseString("json-read-features.ALLOW_SINGLE_QUOTES=on")
            .withFallback(getDefaultConfig());
    RequestEntity singleQuoted =
        HttpEntities.create(ContentTypes.APPLICATION_JSON, "{'field':'value'}");
    SomeData result =
        Jackson.unmarshaller(Jackson.createMapper(config), SomeData.class)
            .unmarshal(singleQuoted, system())
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals("value", result.field());
  }

  @Test
  public void configWithUnknownFeatureIsRejected() throws Exception {
    Config config =
        ConfigFactory.parseString("mapper-features.NO_SUCH_FEATURE=on")
            .withFallback(getDefaultConfig());
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> Jackson.createMapper(config));
    assertEquals(
        "Unknown Jackson feature [NO_SUCH_FEATURE] in config"
            + " [pekko.http.marshallers.jackson3.mapper-features]",
        ex.getMessage());
  }

  @Test
  public void mapperBuilderHasTheSetupOfTheModule() throws Exception {
    final int maxNumLen = 987;
    Config config =
        ConfigFactory.parseString("read.max-number-length=" + maxNumLen)
            .withFallback(getDefaultConfig());
    JsonMapper mapper =
        Jackson.mapperBuilder(config).enable(SerializationFeature.INDENT_OUTPUT).build();
    assertTrue(mapper.isEnabled(SerializationFeature.INDENT_OUTPUT));
    assertTrue(mapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
    assertEquals(
        maxNumLen, mapper.tokenStreamFactory().streamReadConstraints().getMaxNumberLength());
  }

  @Test
  public void mapperBuilderReturnsANewBuilderEachTime() throws Exception {
    Jackson.mapperBuilder().enable(SerializationFeature.INDENT_OUTPUT);
    assertFalse(Jackson.mapperBuilder().build().isEnabled(SerializationFeature.INDENT_OUTPUT));
  }

  @Test
  public void marshallerFromAMapperBuilder() throws Exception {
    OrderedData data = new OrderedData("z", "a", "m");
    runRoute(complete(StatusCodes.OK, data, Jackson.marshaller()), HttpRequest.GET("/"))
        .assertEntity("{\"zebra\":\"z\",\"apple\":\"a\",\"mango\":\"m\"}");

    // typed as the supertype that the methods take
    MapperBuilder<?, ?> builder =
        Jackson.mapperBuilder().disable(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST);
    runRoute(complete(StatusCodes.OK, data, Jackson.marshaller(builder)), HttpRequest.GET("/"))
        .assertEntity("{\"apple\":\"a\",\"mango\":\"m\",\"zebra\":\"z\"}");
  }

  @Test
  public void unmarshallerFromAMapperBuilder() throws Exception {
    JsonMapper.Builder builder =
        Jackson.mapperBuilder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    SomeData result =
        Jackson.unmarshaller(builder, SomeData.class)
            .unmarshal(invalidEntity, system())
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertNull(result.field());
  }

  @Test
  public void byteStringUnmarshallerFromAMapperBuilder() throws Exception {
    JsonMapper.Builder builder =
        Jackson.mapperBuilder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    SomeData result =
        Jackson.byteStringUnmarshaller(builder, SomeData.class)
            .unmarshal(ByteString.fromString("{\"field\":\"value\",\"droids\":\"none\"}"), system())
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals("value", result.field());
  }

  @Test
  public void changingABuilderDoesNotAffectWhatWasCreatedFromIt() throws Exception {
    JsonMapper.Builder builder = Jackson.mapperBuilder();
    Marshaller<OrderedData, RequestEntity> marshaller = Jackson.marshaller(builder);
    Unmarshaller<HttpEntity, SomeData> unmarshaller = Jackson.unmarshaller(builder, SomeData.class);
    Unmarshaller<ByteString, SomeData> byteStringUnmarshaller =
        Jackson.byteStringUnmarshaller(builder, SomeData.class);

    // the builder is reused for a mapper with other settings
    builder
        .disable(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    Jackson.marshaller(builder);
    Jackson.unmarshaller(builder, SomeData.class);
    Jackson.byteStringUnmarshaller(builder, SomeData.class);

    runRoute(
            complete(StatusCodes.OK, new OrderedData("z", "a", "m"), marshaller),
            HttpRequest.GET("/"))
        .assertEntity("{\"zebra\":\"z\",\"apple\":\"a\",\"mango\":\"m\"}");
    ExecutionException ex =
        assertThrows(
            ExecutionException.class,
            () ->
                unmarshaller
                    .unmarshal(invalidEntity, system())
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));
    assertInstanceOf(Jackson.JacksonUnmarshallingException.class, ex.getCause());
    ExecutionException ex2 =
        assertThrows(
            ExecutionException.class,
            () ->
                byteStringUnmarshaller
                    .unmarshal(
                        ByteString.fromString("{\"field\":\"value\",\"droids\":\"none\"}"),
                        system())
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));
    assertInstanceOf(Jackson.JacksonUnmarshallingException.class, ex2.getCause());
  }

  private static JsonFactory jsonFactory(ObjectMapper mapper) {
    return (JsonFactory) mapper.tokenStreamFactory();
  }

  private static Config getDefaultConfig() {
    return ConfigFactory.load().getConfig("pekko.http.marshallers.jackson3");
  }
}
