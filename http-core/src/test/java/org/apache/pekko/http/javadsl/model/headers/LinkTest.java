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

package org.apache.pekko.http.javadsl.model.headers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Map;
import java.util.Optional;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.MediaType;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.Uri;
import org.junit.jupiter.api.Test;

public class LinkTest {

  @Test
  public void linkExtensionCanBeConstructedAndReadFromJava() {
    LinkParam as = LinkParams.extension("As", "style");
    LinkParam enabled = LinkParams.extension("x-enabled");
    LinkParam empty = LinkParams.extension("x-empty", "");
    assertEquals("as", as.key());
    assertEquals(Optional.of("style"), as.getExtensionValueOption());
    assertEquals(Optional.empty(), enabled.getExtensionValueOption());
    assertEquals(Optional.of(""), empty.getExtensionValueOption());
    assertEquals("", enabled.value());
    assertEquals("", empty.value());
    assertEquals(Optional.empty(), LinkParams.rel("preload").getExtensionValueOption());

    var link =
        Link.create(
            LinkValue.create(
                Uri.create("/site.css"),
                LinkParams.rel("preload"),
                LinkParams.anchor(Uri.create("chapter")),
                as,
                enabled,
                empty));
    var expected =
        "</site.css>; rel=preload; anchor=\"chapter\"; as=style; x-enabled; x-empty=\"\"";
    assertEquals(expected, link.value());
    var constructedParams = link.getValues().iterator().next().getParams().iterator();
    assertEquals(LinkParams.rel("preload"), constructedParams.next());
    assertEquals(LinkParams.anchor(Uri.create("chapter")), constructedParams.next());
    assertSame(as, constructedParams.next());
    assertSame(enabled, constructedParams.next());
    assertSame(empty, constructedParams.next());
    assertFalse(constructedParams.hasNext());
    var parsed =
        assertInstanceOf(
            Link.class,
            HttpHeader.parse(
                "Link",
                "</site.css>; REL=preload; ANCHOR=chapter; as=style; x-enabled; x-empty=\"\""));
    assertEquals(expected, parsed.value());
    var params = parsed.getValues().iterator().next().getParams().iterator();
    assertEquals(LinkParams.rel("preload"), params.next());
    assertEquals(LinkParams.anchor(Uri.create("chapter")), params.next());
    assertExtension(params.next(), "as", Optional.of("style"));
    assertExtension(params.next(), "x-enabled", Optional.empty());
    assertExtension(params.next(), "x-empty", Optional.of(""));
    assertFalse(params.hasNext());
  }

  @Test
  public void linkRoundTripKeepsValuedExtensionAfterMediaType() {
    var link =
        Link.create(
            LinkValue.create(
                Uri.create("/site.css"),
                LinkParams.rel("preload"),
                LinkParams.type(MediaTypes.TEXT_CSS),
                LinkParams.extension("as", "style")));

    var parsed = assertInstanceOf(Link.class, HttpHeader.parse("Link", link.value()));
    var values = parsed.getValues().iterator();
    var params = values.next().getParams().iterator();
    assertFalse(values.hasNext());
    var relation = params.next();
    assertEquals("rel", relation.key());
    assertEquals("preload", relation.value());
    var type = params.next();
    assertEquals("type", type.key());
    assertEquals("text/css", assertInstanceOf(MediaType.class, type.value()).value());
    assertExtension(params.next(), "as", Optional.of("style"));
    assertFalse(params.hasNext());

    assertEquals("</site.css>; rel=preload; type=\"text/css\"; as=style", link.value());
  }

  @Test
  public void nestedQuotedMediaParameterRoundTripsWithOrWithoutAFollowingExtension() {
    var mediaType = MediaTypes.customMultipart("mixed", Map.of("boundary", "spring fair"));
    var target = Uri.create("/calendar");
    var rel = LinkParams.rel("alternate");
    var type = LinkParams.type(mediaType);
    var literal =
        "</calendar>; rel=alternate; type=\"multipart/mixed; boundary=\\\"spring fair\\\"\"";

    var withoutFollowing = Link.create(LinkValue.create(target, rel, type));
    assertEquals(literal, withoutFollowing.value());
    var parsedWithout =
        assertInstanceOf(Link.class, HttpHeader.parse("Link", withoutFollowing.value()));
    assertEquals(literal, parsedWithout.value());
    var parsedWithoutParams = parsedWithout.getValues().iterator().next().getParams().iterator();
    assertEquals(rel, parsedWithoutParams.next());
    var parsedWithoutType = parsedWithoutParams.next();
    assertEquals("type", parsedWithoutType.key());
    assertEquals(mediaType, assertInstanceOf(MediaType.class, parsedWithoutType.value()));
    assertEquals(
        "multipart/mixed; boundary=\"spring fair\"",
        assertInstanceOf(MediaType.class, parsedWithoutType.value()).value());
    assertFalse(parsedWithoutParams.hasNext());

    var withFollowing =
        Link.create(LinkValue.create(target, rel, type, LinkParams.extension("as", "fetch")));
    assertEquals(literal + "; as=fetch", withFollowing.value());
    var parsedWith = assertInstanceOf(Link.class, HttpHeader.parse("Link", withFollowing.value()));
    assertEquals(literal + "; as=fetch", parsedWith.value());
    var parsedWithParams = parsedWith.getValues().iterator().next().getParams().iterator();
    assertEquals(rel, parsedWithParams.next());
    var parsedWithType = parsedWithParams.next();
    assertEquals("type", parsedWithType.key());
    assertEquals(mediaType, assertInstanceOf(MediaType.class, parsedWithType.value()));
    assertExtension(parsedWithParams.next(), "as", Optional.of("fetch"));
    assertFalse(parsedWithParams.hasNext());
  }

  private static void assertExtension(LinkParam param, String key, Optional<String> value) {
    assertEquals(key, param.key());
    assertInstanceOf(LinkParam.Extension.class, param);
    assertEquals(value, param.getExtensionValueOption());
    assertEquals(value.orElse(""), param.value());
  }
}
