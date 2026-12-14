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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.pekko.http.javadsl.marshalling.Marshaller;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.settings.RoutingSettings;
import org.apache.pekko.http.javadsl.testkit.JUnitJupiterRouteTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class DirectoryRendererTest extends JUnitJupiterRouteTest {
  @Test
  public void useJavaRendererWithCurrentFooterSetting(@TempDir Path directory) throws IOException {
    Files.createFile(directory.resolve("notes.txt"));
    Files.createFile(directory.resolve("index.txt"));
    String root = directory.toString();
    DirectoryRenderer renderer =
        renderVanityFooter ->
            Marshaller.stringToEntity()
                .compose(
                    listing ->
                        listing.getFiles().stream()
                                .map(File::getName)
                                .sorted()
                                .collect(Collectors.joining("\n"))
                            + (renderVanityFooter ? "\nfooter" : ""));

    RoutingSettings settings = RoutingSettings.create(system());
    for (Route route :
        List.of(
            listDirectoryContents(renderer, root),
            getFromBrowseableDirectory(root, renderer),
            getFromBrowseableDirectory(root, renderer, defaultContentTypeResolver()),
            getFromBrowseableDirectories(List.of(root), renderer),
            getFromBrowseableDirectories(List.of(root), renderer, defaultContentTypeResolver()))) {
      assertListing(route, settings.withRenderVanityFooter(false), "index.txt\nnotes.txt");
      assertListing(route, settings.withRenderVanityFooter(true), "index.txt\nnotes.txt\nfooter");
    }
  }

  private void assertListing(Route route, RoutingSettings settings, String expected) {
    testRoute(withSettings(settings, () -> route))
        .run(HttpRequest.GET("/"))
        .assertStatusCode(StatusCodes.OK)
        .assertContentType(ContentTypes.TEXT_PLAIN_UTF8)
        .assertEntity(expected);
  }
}
