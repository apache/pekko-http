<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# encodeResponseWithDictionary

@@@ div { .group-scala }

## Signature

@@signature [CodingDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/CodingDirectives.scala) { #encodeResponseWithDictionary }

@@@

## Description

Encodes the response with the `dcz` encoding of [RFC 9842](https://www.rfc-editor.org/rfc/rfc9842) if the `Accept-Encoding` header lists `dcz` and the given lookup finds the dictionary with the hash in the `Available-Dictionary` header.
`dcz` is ranked with the other encoders by the quality values of `Accept-Encoding`: an encoder that the client gives a higher quality is used instead, and on equal quality the dictionary wins.
The application decides how dictionaries are stored, see @ref[Compression dictionaries](../../../common/encoding.md#compression-dictionaries).

Otherwise the response is encoded like in @ref[encodeResponse](encodeResponse.md), or like in @ref[encodeResponseWith](encodeResponseWith.md) if encoders are given. If the dictionary cannot be used and the client accepts none of the encoders, the request is rejected with an `UnacceptedResponseEncodingRejection`, as it is by those directives. This includes a response with content that the message filter of the dictionary coder excludes, which could otherwise only be sent unencoded. Whether a dictionary can be used for a cross-origin request in the `cors` mode is only known once there is a response, so in that case the response is dropped and the request is rejected after the inner route has run.

All responses vary by `Accept-Encoding` and `Available-Dictionary`, so that caches do not reuse a response for another dictionary. The fields that a `Vary` header of the response does not list yet are added; nothing is added to a response with `Vary: *`.

As RFC 9842 requires, the dictionary is not used for a cross-origin request whose response cannot be read by the client, based on the `Sec-Fetch-Site`, `Sec-Fetch-Mode` and `Origin` request headers and the `Access-Control-Allow-Origin` response header. A directive that adds `Access-Control-Allow-Origin` has to be inside this one, otherwise cross-origin requests do not use the dictionary. RFC 9842 also requires HTTPS, which this directive cannot check as it may be behind a proxy that terminates TLS.

## Example

Scala
:  @@snip [CodingDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/CodingDirectivesExamplesSpec.scala) { #encodeResponseWithDictionary }

Java
:  @@snip [CodingDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/CodingDirectivesExamplesTest.java) { #encodeResponseWithDictionary }
