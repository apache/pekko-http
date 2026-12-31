<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# getFromFileVariants

@@@ div { .group-scala }

## Signature

@@signature [FileAndResourceDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/FileAndResourceDirectives.scala) { #getFromFileVariants }

@@@

## Description

Completes `GET` requests with the content of a file or of one of its precompressed variants, for example a `.gz` or
`.zst` file that was created together with the original file.

Each `FileVariant` consists of an encoding, a file and a strong entity tag for the bytes of this file. Exactly one
variant must have the encoding @scala[`HttpEncodings.identity`]@java[`HttpEncodings.IDENTITY`]: the original file. Use
@scala[`HttpEncoding.custom("br")`]@java[`org.apache.pekko.http.scaladsl.model.headers.HttpEncoding.custom("br")`] for
Brotli. All variants are sent with the given content type, which is that of the original file.

The directive selects a file with the `Accept-Encoding` header of the request
([RFC 9110, Section 12.5.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.3)):

 * It uses the variant with the highest quality value. If several precompressed variants have the same one, the first in
   the list is used, so put the preferred encoding first.
 * It uses the original file if the client does not prefer another variant, for example because the request has no
   `Accept-Encoding` header.
 * It ignores a precompressed variant that cannot be found or read. If the original file cannot be found or read, the
   request is rejected.
 * If the client accepts none of the variants, for example because of `identity;q=0`, the request is rejected with an
   `UnacceptedResponseEncodingRejection`, which results in a `406 Not Acceptable` response by default.

The `200 OK`, `304 Not Modified` and `412 Precondition Failed` responses of the directive have a `Vary: Accept-Encoding`
header. A response to a rejected request comes from the @ref[rejection handler](../../rejections.md), and the default one
adds no `Vary` header, also not to `406 Not Acceptable`.

## Conditional requests

After the selection, @ref[conditional](../cache-condition-directives/conditional.md) evaluates the preconditions of the
request with the entity tag and the modification time of the selected file. A tag of another variant does not match. As
for `getFromFile`, this happens only if `pekko.http.routing.file-get-conditional` is enabled. If it is disabled, the
response has no `ETag` and `Last-Modified` headers.

The entity tags are not computed from the files. The files must not change while the route uses the same tags. Take the
tags from the build that creates the files, for example from a hash of each file.

## Limitations

The directive does not support byte ranges: it ignores a `Range` header and always sends the whole file. It does not
compress files on demand. Do not put it inside of @ref[encodeResponse](../coding-directives/encodeResponse.md), which
can change the bytes that the entity tag describes.

## Example

Scala
:  @@snip [FileAndResourceDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/FileAndResourceDirectivesExamplesSpec.scala) { #getFromFileVariants }

Java
:  @@snip [FileAndResourceDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/FileAndResourceDirectivesExamplesTest.java) { #getFromFileVariants }
