/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.http.javadsl.server.directives;

import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.Multipart;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.ByteRange;
import org.apache.pekko.http.javadsl.model.headers.ContentRange;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.Range;
import org.apache.pekko.http.javadsl.model.headers.RangeUnits;
import org.apache.pekko.http.javadsl.model.headers.RawHeader;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRouteResult;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.util.ByteString;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

// #withRangeSupport
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.withRangeSupport;

// #withRangeSupport

// #withQueryRangeSupport
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.conditional;
import static org.apache.pekko.http.javadsl.server.Directives.withQueryRangeSupport;

// #withQueryRangeSupport

public class RangeDirectivesExamplesTest extends JUnitJupiterRouteTest {
  @Override
  public Config additionalConfig() {
    return ConfigFactory.parseString("pekko.http.routing.range-coalescing-threshold=2");
  }

  @Test
  public void testWithRangeSupport() {
    // #withRangeSupport
    final Route route = withRangeSupport(() -> complete("ABCDEFGH"));

    // test:
    final String bytes348Range =
        ContentRange.create(
                RangeUnits.BYTES, org.apache.pekko.http.javadsl.model.ContentRange.create(3, 4, 8))
            .value();
    final org.apache.pekko.http.javadsl.model.ContentRange bytes028Range =
        org.apache.pekko.http.javadsl.model.ContentRange.create(0, 2, 8);
    final org.apache.pekko.http.javadsl.model.ContentRange bytes678Range =
        org.apache.pekko.http.javadsl.model.ContentRange.create(6, 7, 8);
    final Materializer materializer = materializer();

    testRoute(route)
        .run(
            HttpRequest.GET("/")
                .addHeader(Range.create(RangeUnits.BYTES, ByteRange.createSlice(3, 4))))
        .assertHeaderKindExists("Content-Range")
        .assertHeaderExists("Content-Range", bytes348Range)
        .assertStatusCode(StatusCodes.PARTIAL_CONTENT)
        .assertEntity("DE");

    // we set "pekko.http.routing.range-coalescing-threshold = 2"
    // above to make sure we get two BodyParts
    final TestRouteResult response =
        testRoute(route)
            .run(
                HttpRequest.GET("/")
                    .addHeader(
                        Range.create(
                            RangeUnits.BYTES,
                            ByteRange.createSlice(0, 1),
                            ByteRange.createSlice(1, 2),
                            ByteRange.createSlice(6, 7))));
    response.assertHeaderKindNotExists("Content-Range");

    final CompletionStage<List<Multipart.ByteRanges.BodyPart>> completionStage =
        response
            .entity(Unmarshaller.entityToMultipartByteRangesUnmarshaller())
            .getParts()
            .runFold(
                new ArrayList<>(),
                (acc, n) -> {
                  acc.add(n);
                  return acc;
                },
                materializer);
    try {
      final List<Multipart.ByteRanges.BodyPart> bodyParts =
          completionStage.toCompletableFuture().get(3, TimeUnit.SECONDS);
      assertEquals(2, bodyParts.size());

      final Multipart.ByteRanges.BodyPart part1 = bodyParts.get(0);
      assertEquals(bytes028Range, part1.getContentRange());
      assertEquals(
          ByteString.fromString("ABC"),
          part1.toStrict(1000, materializer).toCompletableFuture().get().getEntity().getData());

      final Multipart.ByteRanges.BodyPart part2 = bodyParts.get(1);
      assertEquals(bytes678Range, part2.getContentRange());
      assertEquals(
          ByteString.fromString("GH"),
          part2.toStrict(1000, materializer).toCompletableFuture().get().getEntity().getData());

    } catch (Exception e) {
      // please handle this in production code
    }
    // #withRangeSupport
  }

  @Test
  public void testWithQueryRangeSupport() {
    // #withQueryRangeSupport
    final EntityTag resultTag = EntityTag.create("team-blue-v2", false);
    final Route route =
        conditional(resultTag, () -> withQueryRangeSupport(() -> complete("ABCDEFGH")));

    final HttpRequest rangeOfQuery =
        HttpRequest.QUERY("/")
            .withEntity("team=blue")
            .addHeader(Range.create(RangeUnits.BYTES, ByteRange.createFromOffset(5)));

    // the client has the first bytes of the current result
    testRoute(route)
        .run(rangeOfQuery.addHeader(HttpHeader.parse("If-Range", "\"team-blue-v2\"")))
        .assertStatusCode(StatusCodes.PARTIAL_CONTENT)
        .assertHeaderExists("Content-Range", "bytes 5-7/8")
        .assertEntity("FGH");

    // the client has the first bytes of an older result
    testRoute(route)
        .run(rangeOfQuery.addHeader(HttpHeader.parse("If-Range", "\"team-blue-v1\"")))
        .assertStatusCode(StatusCodes.OK)
        .assertEntity("ABCDEFGH");
    // #withQueryRangeSupport
  }

  @Test
  public void testWithQueryRangeSupportOfRouteSubtype() {
    final Supplier<? extends Route> inner = () -> complete("ABCDEFGH");
    testRoute(withQueryRangeSupport(inner))
        .run(
            HttpRequest.QUERY("/")
                .withEntity("team=blue")
                .addHeader(Range.create(RangeUnits.BYTES, ByteRange.createSlice(1, 2))))
        .assertStatusCode(StatusCodes.PARTIAL_CONTENT)
        .assertEntity("BC");
  }

  @Test
  public void testUnsatisfiableRangeOverHttp11() {
    final Route route = withRangeSupport(() -> complete("ABCDEFGH"));
    for (String range : List.of("bytes=8-", "bytes=9-")) {
      final HttpRequest request = HttpRequest.GET("/").addHeader(RawHeader.create("Range", range));
      testRoute(route)
          .runClientServer(request)
          .assertStatusCode(416)
          .assertHeaderExists("Content-Range", "bytes */8");
    }
  }
}
