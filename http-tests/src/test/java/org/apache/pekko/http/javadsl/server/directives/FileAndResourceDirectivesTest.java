/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.server.directives;

import static org.apache.pekko.http.javadsl.server.Directives.getFromFileVariants;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.AcceptEncoding;
import org.apache.pekko.http.javadsl.model.headers.ETag;
import org.apache.pekko.http.javadsl.model.headers.EntityTag;
import org.apache.pekko.http.javadsl.model.headers.EntityTagRange;
import org.apache.pekko.http.javadsl.model.headers.HttpEncoding;
import org.apache.pekko.http.javadsl.model.headers.HttpEncodings;
import org.apache.pekko.http.javadsl.model.headers.IfNoneMatch;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.apache.pekko.http.javadsl.testkit.TestRoute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class FileAndResourceDirectivesTest extends JUnitJupiterRouteTest {
  private static final HttpEncoding BR =
      org.apache.pekko.http.scaladsl.model.headers.HttpEncoding.custom("br");

  private static FileVariant variant(HttpEncoding encoding, Path directory, String name)
      throws IOException {
    File file = Files.writeString(directory.resolve(name), "content of " + name).toFile();
    return FileVariant.create(encoding, file, EntityTag.create(name, false));
  }

  @Test
  public void testGetFromFileVariants(@TempDir Path directory) throws IOException {
    TestRoute route =
        testRoute(
            getFromFileVariants(
                List.of(
                    variant(HttpEncodings.IDENTITY, directory, "a.txt"),
                    variant(BR, directory, "a.txt.br"),
                    variant(HttpEncodings.GZIP, directory, "a.txt.gz")),
                ContentTypes.TEXT_PLAIN_UTF8));

    route
        .run(HttpRequest.GET("/"))
        .assertStatusCode(StatusCodes.OK)
        .assertHeaderExists("Vary", "Accept-Encoding")
        .assertHeaderExists(ETag.create(EntityTag.create("a.txt", false)))
        .assertEntity("content of a.txt");

    HttpRequest gzipOnly =
        HttpRequest.GET("/").addHeader(AcceptEncoding.create(HttpEncodings.GZIP));
    HttpRequest gzipOrBr =
        HttpRequest.GET("/")
            .addHeader(AcceptEncoding.create(HttpEncodings.GZIP.toRange(), BR.toRange()));
    route
        .run(gzipOnly)
        .assertStatusCode(StatusCodes.OK)
        .assertHeaderExists("Content-Encoding", "gzip")
        .assertEntity("content of a.txt.gz");
    route
        .run(gzipOrBr)
        .assertStatusCode(StatusCodes.OK)
        .assertHeaderExists("Content-Encoding", "br")
        .assertEntity("content of a.txt.br");

    IfNoneMatch brTag =
        IfNoneMatch.create(EntityTagRange.create(EntityTag.create("a.txt.br", false)));
    route.run(gzipOnly.addHeader(brTag)).assertStatusCode(StatusCodes.OK);
    route
        .run(gzipOrBr.addHeader(brTag))
        .assertStatusCode(StatusCodes.NOT_MODIFIED)
        .assertHeaderExists("Vary", "Accept-Encoding")
        .assertEntity("");
  }

  @Test
  public void testFileVariantRequiresAStrongTag() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FileVariant.create(
                HttpEncodings.GZIP, new File("a.txt.gz"), EntityTag.create("a", true)));
  }
}
