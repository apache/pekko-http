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

import org.apache.pekko.NotUsed;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.headers.AcceptEncoding;
import org.apache.pekko.http.javadsl.model.headers.AvailableDictionary;
import org.apache.pekko.http.javadsl.model.headers.ContentEncoding;
import org.apache.pekko.http.javadsl.model.headers.HttpEncodings;
import org.apache.pekko.http.javadsl.coding.Coder;
import org.apache.pekko.http.javadsl.coding.DictionaryCoder;
import org.apache.pekko.http.javadsl.server.Rejections;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.util.ByteString;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Source;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller.entityToString;

// #responseEncodingAccepted
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.responseEncodingAccepted;

// #responseEncodingAccepted
// #encodeResponse
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.encodeResponse;

// #encodeResponse
// #encodeResponseWith
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.encodeResponseWith;

// #encodeResponseWith
// #encodeResponseWithMinimumSize
import org.apache.pekko.http.javadsl.coding.FlowCoder;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.stream.javadsl.Compression;

import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.concat;
import static org.apache.pekko.http.javadsl.server.Directives.encodeResponseWithFlowCoder;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #encodeResponseWithMinimumSize
// #encodeResponseWithDictionary
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.encodeResponseWithDictionary;

// #encodeResponseWithDictionary
// #decodeRequest
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.decodeRequest;
import static org.apache.pekko.http.javadsl.server.Directives.entity;

// #decodeRequest
// #decodeRequestWith
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.decodeRequestWith;
import static org.apache.pekko.http.javadsl.server.Directives.entity;

// #decodeRequestWith
// #withPrecompressedMediaTypeSupport
import static org.apache.pekko.http.javadsl.server.Directives.complete;
import static org.apache.pekko.http.javadsl.server.Directives.withPrecompressedMediaTypeSupport;

// #withPrecompressedMediaTypeSupport

public class CodingDirectivesExamplesTest extends JUnitJupiterRouteTest {

  @Test
  public void testResponseEncodingAccepted() {
    // #responseEncodingAccepted
    final Route route = responseEncodingAccepted(HttpEncodings.GZIP, () -> complete("content"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/")).assertEntity("content");
    runRouteUnSealed(
            route, HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.DEFLATE)))
        .assertRejections(Rejections.unacceptedResponseEncoding(HttpEncodings.GZIP));
    // #responseEncodingAccepted
  }

  @Test
  public void testEncodeResponse() {
    // #encodeResponse
    final Route route = encodeResponse(() -> complete("content"));

    // tests:
    testRoute(route)
        .run(
            HttpRequest.GET("/")
                .addHeader(AcceptEncoding.create(HttpEncodings.GZIP))
                .addHeader(AcceptEncoding.create(HttpEncodings.DEFLATE)))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));

    testRoute(route)
        .run(HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.DEFLATE)))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.DEFLATE));

    // This case failed!
    //    testRoute(route).run(
    //      HttpRequest.GET("/")
    //        .addHeader(AcceptEncoding.create(HttpEncodings.IDENTITY))
    //    ).assertHeaderExists(ContentEncoding.create(HttpEncodings.IDENTITY));

    // #encodeResponse
  }

  @Test
  public void testEncodeResponseWithDictionary() {
    // #encodeResponseWithDictionary
    final DictionaryCoder coder =
        DictionaryCoder.create(ByteString.fromString("a dictionary that the client got earlier"));

    final Route route =
        encodeResponseWithDictionary(
            hash -> hash.equals(coder.getDictionaryHash()) ? Optional.of(coder) : Optional.empty(),
            () -> complete("content"));

    // tests:
    testRoute(route)
        .run(
            HttpRequest.GET("/")
                .addHeader(AcceptEncoding.create(HttpEncodings.DCZ))
                .addHeader(AvailableDictionary.create(coder.getDictionaryHash())))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.DCZ));
    // #encodeResponseWithDictionary
  }

  @Test
  public void testEncodeResponseWith() {
    // #encodeResponseWith
    final Route route = encodeResponseWith(List.of(Coder.Gzip), () -> complete("content"));

    // tests:
    testRoute(route)
        .run(HttpRequest.GET("/"))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));

    testRoute(route)
        .run(
            HttpRequest.GET("/")
                .addHeader(AcceptEncoding.create(HttpEncodings.GZIP))
                .addHeader(AcceptEncoding.create(HttpEncodings.DEFLATE)))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));

    runRouteUnSealed(
            route, HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.DEFLATE)))
        .assertRejections(Rejections.unacceptedResponseEncoding(HttpEncodings.GZIP));

    runRouteUnSealed(
            route, HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.IDENTITY)))
        .assertRejections(Rejections.unacceptedResponseEncoding(HttpEncodings.GZIP));

    final Route routeWithLevel9 =
        encodeResponseWith(List.of(Coder.GzipLevel9), () -> complete("content"));

    testRoute(routeWithLevel9)
        .run(HttpRequest.GET("/"))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));
    // #encodeResponseWith
  }

  @Test
  public void testEncodeResponseWithMinimumSize() {
    // #encodeResponseWithMinimumSize
    final long minimumBytes = 1024L;
    final FlowCoder minimumSizeGzip =
        FlowCoder.create(
            "gzip",
            Compression.gzip(),
            Compression::gzipDecompress,
            message -> {
              final var entity = message.entity();
              return (!(message instanceof HttpResponse response)
                      || response.status().allowsEntity())
                  && entity.getContentType().mediaType().isCompressible()
                  && entity.getContentLengthOption().orElse(0L) >= minimumBytes;
            });

    final String report = "Example report line\n".repeat(100);
    final Route route =
        encodeResponseWithFlowCoder(
            minimumSizeGzip,
            () ->
                concat(
                    path("report", () -> complete(report)), path("summary", () -> complete("OK"))));

    testRoute(route)
        .run(HttpRequest.GET("/report").addHeader(AcceptEncoding.create(HttpEncodings.GZIP)))
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));
    testRoute(route)
        .run(HttpRequest.GET("/summary").addHeader(AcceptEncoding.create(HttpEncodings.GZIP)))
        .assertHeaderKindNotExists("Content-Encoding")
        .assertEntity("OK");
    // #encodeResponseWithMinimumSize

    final var streamed =
        HttpEntities.createChunked(
            org.apache.pekko.http.javadsl.model.ContentTypes.TEXT_PLAIN_UTF8,
            Source.single(ByteString.fromString(report)));
    testRoute(encodeResponseWithFlowCoder(minimumSizeGzip, () -> complete(streamed)))
        .run(HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.GZIP)))
        .assertHeaderKindNotExists("Content-Encoding")
        .assertEntity(report);
  }

  @Test
  public void testDecodeRequest() throws Exception {
    // #decodeRequest
    final ByteString helloGzipped = compress("Hello", Compression.gzip());
    final ByteString helloDeflated = compress("Hello", Compression.deflate());

    final Route route =
        decodeRequest(
            () ->
                entity(
                    entityToString(), content -> complete("Request content: '" + content + "'")));

    // tests:
    testRoute(route)
        .run(
            HttpRequest.POST("/")
                .withEntity(helloGzipped)
                .addHeader(ContentEncoding.create(HttpEncodings.GZIP)))
        .assertEntity("Request content: 'Hello'");

    testRoute(route)
        .run(
            HttpRequest.POST("/")
                .withEntity(helloDeflated)
                .addHeader(ContentEncoding.create(HttpEncodings.DEFLATE)))
        .assertEntity("Request content: 'Hello'");

    testRoute(route)
        .run(
            HttpRequest.POST("/")
                .withEntity("hello uncompressed")
                .addHeader(ContentEncoding.create(HttpEncodings.IDENTITY)))
        .assertEntity("Request content: 'hello uncompressed'");
    // #decodeRequest
  }

  @Test
  public void testDecodeRequestWith() throws Exception {
    // #decodeRequestWith
    final ByteString helloGzipped = compress("Hello", Compression.gzip());
    final ByteString helloDeflated = compress("Hello", Compression.deflate());

    final Route route =
        decodeRequestWith(
            Coder.Gzip,
            () ->
                entity(
                    entityToString(), content -> complete("Request content: '" + content + "'")));

    // tests:
    testRoute(route)
        .run(
            HttpRequest.POST("/")
                .withEntity(helloGzipped)
                .addHeader(ContentEncoding.create(HttpEncodings.GZIP)))
        .assertEntity("Request content: 'Hello'");

    runRouteUnSealed(
            route,
            HttpRequest.POST("/")
                .withEntity(helloDeflated)
                .addHeader(ContentEncoding.create(HttpEncodings.DEFLATE)))
        .assertRejections(Rejections.unsupportedRequestEncoding(HttpEncodings.GZIP));

    runRouteUnSealed(
            route,
            HttpRequest.POST("/")
                .withEntity("hello")
                .addHeader(ContentEncoding.create(HttpEncodings.IDENTITY)))
        .assertRejections(Rejections.unsupportedRequestEncoding(HttpEncodings.GZIP));
    // #decodeRequestWith
  }

  @Test
  public void testWithPrecompressedMediaTypeSupport() throws Exception {
    // #withPrecompressedMediaTypeSupport
    final ByteString svgz = compress("<svg/>", Compression.gzip());

    final Route route =
        withPrecompressedMediaTypeSupport(
            () ->
                complete(
                    HttpResponse.create()
                        .withEntity(
                            HttpEntities.create(MediaTypes.IMAGE_SVGZ.toContentType(), svgz))));

    // tests:
    testRoute(route)
        .run(HttpRequest.GET("/"))
        .assertMediaType(MediaTypes.IMAGE_SVG_XML)
        .assertHeaderExists(ContentEncoding.create(HttpEncodings.GZIP));
    // #withPrecompressedMediaTypeSupport
  }

  private ByteString compress(String input, Flow<ByteString, ByteString, NotUsed> compressionFlow)
      throws Exception {
    return Source.single(ByteString.fromString(input))
        .via(compressionFlow)
        .runFold(ByteString.emptyByteString(), ByteString::concat, materializer())
        .toCompletableFuture()
        .get(); // Wait for result
  }
}
