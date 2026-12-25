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

import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.server.directives.DirectoryRenderer;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import scala.NotImplementedError;

import static org.apache.pekko.http.javadsl.server.PathMatchers.segment;

// #getFromFile
import static org.apache.pekko.http.javadsl.server.Directives.getFromFile;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #getFromFile
// #getFromFileVariants
import static org.apache.pekko.http.javadsl.server.Directives.getFromFileVariants;
import static org.apache.pekko.http.javadsl.server.Directives.path;

import java.io.File;
import java.util.List;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.headers.AcceptEncoding;
import org.apache.pekko.http.javadsl.model.headers.ETag;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.HttpEncodings;
import org.apache.pekko.http.javadsl.server.directives.FileVariant;

// #getFromFileVariants
// #getFromResource
import static org.apache.pekko.http.javadsl.server.Directives.getFromResource;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #getFromResource
// #listDirectoryContents
import org.apache.pekko.http.javadsl.server.Directives;

import static org.apache.pekko.http.javadsl.server.Directives.listDirectoryContents;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #listDirectoryContents
// #getFromBrowseableDirectory
import static org.apache.pekko.http.javadsl.server.Directives.getFromBrowseableDirectory;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #getFromBrowseableDirectory
// #getFromBrowseableDirectories
import static org.apache.pekko.http.javadsl.server.Directives.getFromBrowseableDirectories;
import static org.apache.pekko.http.javadsl.server.Directives.path;

// #getFromBrowseableDirectories
// #getFromDirectory
import static org.apache.pekko.http.javadsl.server.Directives.getFromDirectory;
import static org.apache.pekko.http.javadsl.server.Directives.pathPrefix;

// #getFromDirectory
// #getFromResourceDirectory
import static org.apache.pekko.http.javadsl.server.Directives.getFromResourceDirectory;
import static org.apache.pekko.http.javadsl.server.Directives.pathPrefix;

// #getFromResourceDirectory

// #content-type-resolver-with-extensions
import java.util.Map;
import org.apache.pekko.http.javadsl.model.MediaType;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.server.directives.ContentTypeResolver;

import static org.apache.pekko.http.javadsl.server.Directives.getFromDirectory;
import static org.apache.pekko.http.javadsl.server.Directives.pathPrefix;

// #content-type-resolver-with-extensions

public class FileAndResourceDirectivesExamplesTest extends JUnitJupiterRouteTest {

  @Disabled("Compile only test")
  @Test
  public void testContentTypeResolverWithExtensions() {
    // #content-type-resolver-with-extensions
    final MediaType.Binary gltfBinary =
        MediaTypes.customBinary("model", "gltf-binary", MediaTypes.NOT_COMPRESSIBLE);

    // serve .glb files as model/gltf-binary, and everything else as by default
    final ContentTypeResolver resolver =
        ContentTypeResolver.withExtensions(Map.of("glb", gltfBinary));

    final Route route = pathPrefix("models", () -> getFromDirectory("/var/www/models", resolver));
    // #content-type-resolver-with-extensions
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromFile() {
    // #getFromFile
    final Route route =
        path(PathMatchers.segment("logs").slash(segment()), name -> getFromFile(name + ".log"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/logs/example")).assertEntity("example file contents");
    // #getFromFile
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromFileVariants() {
    // #getFromFileVariants
    // the build of the assets writes the files and computes the tags
    final FileVariant original =
        FileVariant.create(
            HttpEncodings.IDENTITY,
            new File("assets/index.html"),
            EntityTag.create("5d41402a", false));
    final FileVariant zstd =
        FileVariant.create(
            HttpEncodings.ZSTD,
            new File("assets/index.html.zst"),
            EntityTag.create("7a3f91c0", false));
    final FileVariant gzip =
        FileVariant.create(
            HttpEncodings.GZIP,
            new File("assets/index.html.gz"),
            EntityTag.create("e29b8d14", false));

    final Route route =
        path(
            "index.html",
            () -> getFromFileVariants(List.of(original, zstd, gzip), ContentTypes.TEXT_HTML_UTF8));

    // tests:
    testRoute(route)
        .run(
            HttpRequest.GET("/index.html")
                .addHeader(
                    AcceptEncoding.create(
                        HttpEncodings.GZIP.toRange(), HttpEncodings.ZSTD.toRange())))
        .assertHeaderExists("Content-Encoding", "zstd")
        .assertHeaderExists(ETag.create(EntityTag.create("7a3f91c0", false)));
    // #getFromFileVariants
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromResource() {
    // #getFromResource
    final Route route =
        path(PathMatchers.segment("logs").slash(segment()), name -> getFromResource(name + ".log"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/logs/example")).assertEntity("example file contents");
    // #getFromResource
  }

  @Disabled("Compile only test")
  @Test
  public void testListDirectoryContents() {
    // #listDirectoryContents
    final Route route =
        Directives.concat(
            path("tmp", () -> listDirectoryContents("/tmp")),
            path(
                "custom",
                () -> {
                  // implement your custom renderer here
                  final DirectoryRenderer renderer =
                      renderVanityFooter -> {
                        throw new NotImplementedError();
                      };
                  return listDirectoryContents(renderer, "/tmp");
                }));

    // tests:
    testRoute(route).run(HttpRequest.GET("/logs/example")).assertEntity("example file contents");
    // #listDirectoryContents
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromBrowseableDirectory() {
    // #getFromBrowseableDirectory
    final Route route = path("tmp", () -> getFromBrowseableDirectory("/tmp"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/tmp")).assertStatusCode(StatusCodes.OK);
    // #getFromBrowseableDirectory
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromBrowseableDirectories() {
    // #getFromBrowseableDirectories
    final Route route = path("tmp", () -> getFromBrowseableDirectories("/main", "/backups"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/tmp")).assertStatusCode(StatusCodes.OK);
    // #getFromBrowseableDirectories
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromDirectory() {
    // #getFromDirectory
    final Route route = pathPrefix("tmp", () -> getFromDirectory("/tmp"));

    // tests:
    testRoute(route).run(HttpRequest.GET("/tmp/example")).assertEntity("example file contents");
    // #getFromDirectory
  }

  @Disabled("Compile only test")
  @Test
  public void testGetFromResourceDirectory() {
    // #getFromResourceDirectory
    final Route route = pathPrefix("examples", () -> getFromResourceDirectory("/examples"));

    // tests:
    testRoute(route)
        .run(HttpRequest.GET("/examples/example-1"))
        .assertEntity("example file contents");
    // #getFromResourceDirectory
  }
}
