<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# HTTP Model

Apache Pekko HTTP model contains a deeply structured, fully immutable, case-class based model of all the major HTTP data
structures, like HTTP requests, responses and common headers.
It lives in the *pekko-http-core* module and forms the basis for most of Apache Pekko HTTP's APIs.

## Overview

Since pekko-http-core provides the central HTTP data structures you will find the following import in quite a
few places around the code base (and probably your own code as well):

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #import-model }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #import-model }

This brings all of the most relevant types in scope, mainly:

 * @apidoc[HttpRequest] and @apidoc[HttpResponse], the central message model
 * `headers`, the package containing all the predefined HTTP header models and supporting types
 * Supporting types like @apidoc[Uri], @apidoc[HttpMethods$], @apidoc[MediaTypes$], @apidoc[StatusCodes$], etc.

A common pattern is that the model of a certain entity is represented by an immutable type (class or trait),
while the actual instances of the entity defined by the HTTP spec live in an accompanying object carrying the name of
the type plus a trailing plural 's'.

For example:

 * Defined @apidoc[HttpMethod] instances @scala[live in]@java[are defined as static fields of] the @apidoc[HttpMethods$] @scala[object]@java[class].
 * Defined @apidoc[HttpCharset] instances @scala[live in]@java[are defined as static fields of] the @apidoc[HttpCharsets$] @scala[object]@java[class].
 * Defined @apidoc[HttpEncoding] instances @scala[live in]@java[are defined as static fields of] the @apidoc[HttpEncodings$] @scala[object]@java[class].
 * Defined @apidoc[HttpProtocol] instances @scala[live in]@java[are defined as static fields of] the @apidoc[HttpProtocols$] @scala[object]@java[class].
 * Defined @apidoc[MediaType] instances @scala[live in]@java[are defined as static fields of] the @apidoc[MediaTypes$] @scala[object]@java[class].
 * Defined @apidoc[StatusCode] instances @scala[live in]@java[are defined as static fields of] the @apidoc[StatusCodes$] @scala[object]@java[class].

## HttpRequest

@apidoc[HttpRequest] and @apidoc[HttpResponse] are the basic @scala[case]@java[immutable] classes representing HTTP messages.

An @apidoc[HttpRequest] consists of

 * a method (GET, POST, etc.)
 * a URI (see @ref[URI model](uri-model.md) for more information)
 * a seq of headers
 * an entity (body data)
 * a protocol

Here are some examples how to construct an @apidoc[HttpRequest]:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #import-model #construct-request }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #import-model #construct-request }

@@@ div { .group-scala }
All parameters of `HttpRequest.apply` have default values set, so `headers` for example don't need to be specified
if there are none. Many of the parameters types (like @apidoc[HttpEntity] and @apidoc[Uri]) define implicit conversions
for common use cases to simplify the creation of request and response instances.
@@@
@@@ div { .group-java }
In its basic form `HttpRequest.create` creates an empty default GET request without headers which can then be
transformed using one of the `withX` methods, `addHeader`, or `addHeaders`. Each of those will create a
new immutable instance, so instances can be shared freely. There exist some overloads for `HttpRequest.create` that
simplify creating requests for common cases. Also, to aid readability, there are predefined alternatives for `create`
named after HTTP methods to create a request with a given method and URI directly.
@@@

@@@ note { title='String representation' }

There are certain environments where it is easy to inadvertently print, write or log entries built out of string representations of @apidoc[HttpRequest] instances. On the other hand, it is not uncommon for HTTP headers and entities to contain _Personal Identifying Information (PII)_ or _Sensitive Personal Information (SPI)_ . 

To avoid accidentally leaking such information, these fields are omitted from @apidoc[HttpRequest] `toString` output. 

If needed, it is possible to define a custom string representation including all fields as shown in the following example:

Scala
:   @@snip [HttpRequestDetailedStringExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpRequestDetailedStringExampleSpec.scala) 

Java
:   @@snip [HttpRequestDetailedStringExampleTest.java](/docs/src/test/java/docs/http/javadsl/HttpRequestDetailedStringExampleTest.java) 

@@@

<a id="synthetic-headers"></a>
### Synthetic Headers

In some cases it may be necessary to deviate from fully RFC-Compliant behavior. For instance, Amazon S3 treats
the `+` character in the path part of the URL as a space, even though the RFC specifies that this behavior should
be limited exclusively to the query portion of the URI.

In order to work around these types of edge cases, Apache Pekko HTTP provides for the ability to provide extra,
non-standard information to the request via synthetic headers. These headers are not passed to the client
but are instead consumed by the request engine and used to override default behavior.

For instance, in order to provide a raw request URI, bypassing the default URL normalization, you could do the
following:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #synthetic-header-s3 }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #synthetic-header-s3 }

The `Raw-Request-URI` header is honoured by both the HTTP/1.1 and the HTTP/2 client; over HTTP/2 its value is sent as
the `:path` pseudo-header. It is consumed by the request engine and never rendered as a header of its own, and its
value is used exactly as given — it is the caller's responsibility to supply a valid request target.

Because the value goes to the wire as it is, it has to be something that *can* be sent as a request target: non-empty,
and made of visible ASCII characters only (`0x21`–`0x7E`). The header rejects anything else on construction with an
`IllegalArgumentException` — a space, CR or LF would end the request line early and let whatever follows be read as
the protocol, a header or a second request, and a character outside ASCII cannot be rendered faithfully at all.
Percent-encode what the target needs to carry; the encoded form is sent untouched. Never build this header from
request input you have not validated: it is the one place where the client sends bytes you hand it without parsing
them first.

This is the supported way to send a request target that @apidoc[Uri] cannot reproduce on its own. `Uri` percent-decodes
path segments when parsing and re-encodes them with a keep-set that leaves sub-delims raw, so an encoded *pchar* does
not survive the round trip — `%2B` is rendered back as `+`, for instance. Callers that must reproduce the target
byte-for-byte should pass it through this header. AWS SigV4 is a typical case: the signature covers the encoded path,
so an S3 object key containing `+` or `=` must reach the wire exactly as it was signed.

## HttpResponse

An @apidoc[HttpResponse] consists of

 * a status code
 * a @scala[`Seq`]@java[list] of headers
 * an entity (body data)
 * a protocol

Here are some examples how to construct an @apidoc[HttpResponse]:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #construct-response }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #construct-response }

In addition to the simple @scala[@apidoc[HttpEntity] constructors]@java[`HttpEntities.create` methods] which create an entity from a fixed `String` or @apidoc[org.apache.pekko.util.ByteString]
as shown here the Apache Pekko HTTP model defines a number of subclasses of @apidoc[HttpEntity] which allow body data to be specified as a
stream of bytes. @java[All of these types can be created using the method on `HttpEntites`.]

@@@ note { title='String representation' }

There are certain environments where it is easy to inadvertently print, write or log entries built out of string representations of @apidoc[HttpResponse] instances. On the other hand, it is not uncommon for HTTP headers and entities to contain _Personal Identifying Information (PII)_ or _Sensitive Personal Information (SPI)_ . 

To avoid accidentally leaking such information, these fields are omitted from @apidoc[HttpResponse] `toString` output. 

If needed, it is possible to define a custom string representation including all fields as shown in the following example:

Scala
:   @@snip [HttpResponseDetailedStringExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/HttpResponseDetailedStringExampleSpec.scala) 

Java
:   @@snip [HttpResponseDetailedStringExampleTest.java](/docs/src/test/java/docs/http/javadsl/HttpResponseDetailedStringExampleTest.java) 

@@@

<a id="httpentity"></a>
## HttpEntity

An @apidoc[HttpEntity] carries the data bytes of a message together with its Content-Type and, if known, its Content-Length.
In Apache Pekko HTTP, there are five different kinds of entities which model the various ways that message content can be
received or sent:

HttpEntity.Strict
: The simplest entity, which is used when all the entity are already available in memory.
It wraps a plain @apidoc[org.apache.pekko.util.ByteString] and represents a standard, unchunked entity with a known `Content-Length`.

HttpEntity.Default
: The general, unchunked HTTP/1.1 message entity.
It has a known length and presents its data as a @apidoc[Source[ByteString, \_]] which can be only materialized once.
It is an error if the provided source doesn't produce exactly as many bytes as specified.
The distinction of @scala[`Strict`]@java[`HttpEntity.Strict`] and @scala[`Default`]@java[`HttpEntity.Default`] is an API-only one. On the wire,
both kinds of entities look the same.

HttpEntity.Chunked
: The model for HTTP/1.1 [chunked transfer coding](https://www.rfc-editor.org/rfc/rfc9112.html#section-7.1) (i.e. sent with `Transfer-Encoding: chunked`).
The content length is unknown. @scala[`chunks` has type `Source[HttpEntity.ChunkStreamPart, Any]`.]@java[`getChunks()` returns a @apidoc[Source[HttpEntity.ChunkStreamPart, Object]].]
The stream contains zero or more @scala[non-empty `HttpEntity.Chunk` values]@java[non-empty chunks].
It may end with @scala[an `HttpEntity.LastChunk`]@java[an empty last chunk] carrying optional trailer headers.
Some fields cannot be processed outside the header section
([RFC 9110 section 6.5.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-6.5.1)). Pekko HTTP does not send
these fields as trailers: `Content-Length`, `Transfer-Encoding`, `Host`, `Connection`, `Keep-Alive`,
`Proxy-Connection`, `TE`, `Upgrade`, `Trailer`, `Content-Type`, `Content-Encoding` and `Content-Range`. A trailer
with one of these names is left out with a warning, for both HTTP/1.1 and HTTP/2. The other trailers of the message
are not affected. Received trailers are passed on as they arrive.

HttpEntity.CloseDelimited
: An unchunked entity of unknown length that is implicitly delimited by closing the connection (`Connection: close`).
The content data are presented as a @apidoc[Source[ByteString, \_]].
Since the connection must be closed after sending an entity of this type it can only be used on the server-side for
sending a response.
Also, the main purpose of `CloseDelimited` entities is compatibility with HTTP/1.0 peers, which do not support
chunked transfer encoding. If you are building a new application and are not constrained by legacy requirements you
shouldn't rely on `CloseDelimited` entities, since implicit terminate-by-connection-close is not a robust way of
signaling response end, especially in the presence of proxies. Additionally this type of entity prevents connection
reuse which can seriously degrade performance. Use `HttpEntity.Chunked` instead!

HttpEntity.IndefiniteLength
: A streaming entity of unspecified length for use in a `Multipart.BodyPart`.


`HttpEntity.Strict`, `HttpEntity.Default` and `HttpEntity.Chunked` are subtypes of @apidoc[RequestEntity],
so you can use them for both requests and responses. In contrast, `HttpEntity.CloseDelimited` can only be used for responses.

Streaming entity types (i.e. all but @scala[`Strict`]@java[`HttpEntity.Strict`]) cannot be shared or serialized. To create a strict, shareable copy of an
entity or message use `HttpEntity.toStrict` or `HttpMessage.toStrict` which returns a @scala[`Future`]@java[`CompletionStage`] of the object with
the body data collected into a @apidoc[org.apache.pekko.util.ByteString].

The @scala[@apidoc[HttpEntity] companion object]@java[class `HttpEntities`] contains @scala[several helper constructors]@java[static methods] to create entities from common types easily.

You can @scala[pattern match over]@java[use] the @scala[subtypes]@java[`isX` methods] of @apidoc[HttpEntity] @java[to find out of which subclass an entity is] if you want to provide
special handling for each of the subtypes. However, in many cases a recipient of an @apidoc[HttpEntity] doesn't care about
of which subtype an entity is (and how data is transported exactly on the HTTP layer). Therefore, the general method
@scala[`HttpEntity.dataBytes`]@java[`HttpEntity.getDataBytes()`] is provided which returns a @apidoc[Source[ByteString, \_]] that allows access to the data of an
entity regardless of its concrete subtype.

@@@ note { title='When to use which subtype?' }

 * Use @scala[`Strict`]@java[`HttpEntity.Strict`] if the amount of data is "small" and already available in memory (e.g. as a `String` or @apidoc[org.apache.pekko.util.ByteString])
 * Use @scala[`Default`]@java[`HttpEntity.Default`] if the data is generated by a streaming data source and the size of the data is known
 * Use @scala[`Chunked`]@java[`HttpEntity.Chunked`] for an entity of unknown length
 * Use @scala[`CloseDelimited`]@java[`HttpEntity.CloseDelimited`] for a response as a legacy alternative to @scala[`Chunked`]@java[`HttpEntity.Chunked`] if the client
doesn't support chunked transfer encoding. Otherwise use @scala[`Chunked`]@java[`HttpEntity.Chunked`]!
 * In a `Multipart.BodyPart` use @scala[`IndefiniteLength`]@java[`HttpEntity.IndefiniteLength`] for content of unknown length.

@@@

@@@ warning { title="Caution" }

When you receive a non-strict message from a connection then additional data are only read from the network when you
request them by consuming the entity data stream. This means that, if you *don't* consume the entity stream then the
connection will effectively be stalled. In particular no subsequent message (request or response) will be read from
the connection as the entity of the current message "blocks" the stream.
Therefore you must make sure that you always consume the entity data, even in the case that you are not actually
interested in it!

@@@

### Limiting message entity length

All message entities that Apache Pekko HTTP reads from the network automatically get a length verification check attached to
them. This check makes sure that the total entity size is less than or equal to the configured
`max-content-length` <a id="^1" href="#1">[1]</a>, which is an important defense against certain Denial-of-Service attacks.
However, a single global limit for all requests (or responses) is often too inflexible for applications that need to
allow large limits for *some* requests (or responses) but want to clamp down on all messages not belonging into that
group.

In order to give you maximum flexibility in defining entity size limits according to your needs the @apidoc[HttpEntity]
features a `withSizeLimit` method, which lets you adjust the globally configured maximum size for this particular
entity, be it to increase or decrease any previously set value.
This means that your application will receive all requests (or responses) from the HTTP layer, even the ones whose
`Content-Length` exceeds the configured limit (because you might want to increase the limit yourself).
Only when the actual data stream @apidoc[Source] contained in the entity is materialized will the boundary checks be
actually applied. In case the length verification fails the respective stream will be terminated with an
`EntityStreamSizeException` either directly at materialization time (if the `Content-Length` is known) or whenever more
data bytes than allowed have been read.

When called on `Strict` entities the `withSizeLimit` method will return the entity itself if the length is within
the bound, otherwise a `Default` entity with a single element data stream. This allows for potential refinement of the
entity size limit at a later point (before materialization of the data stream).

By default all message entities produced by the HTTP layer automatically carry the limit that is defined in the
application's `max-content-length` config setting. If the entity is transformed in a way that changes the
content-length and then another limit is applied then this new limit will be evaluated against the new
content-length. If the entity is transformed in a way that changes the content-length and no new limit is applied
then the previous limit will be applied against the previous content-length.
Generally this behavior should be in line with your expectations.

Over HTTP/2 the limit is attached to the entity of a message that declares a `content-length`. The declared length
is checked against the limit when the entity data is first read, as for HTTP/1.1, and the entity stream is then
terminated with an `EntityStreamSizeException`. The `content-length` of a response to a `HEAD` request is not checked
against the limit, because it describes content that is not sent.
A server can still answer a request whose entity failed like this, with the `413` of the routing DSL for example,
even if the client has not finished sending the request: the response is sent, and the HTTP/2 stream is then reset
with `NO_ERROR` to stop the client from sending the rest. The entity of an HTTP/2 message without a `content-length`
does not carry the configured limit, because such a message is often an open-ended stream, a gRPC call for example.
Apply a limit to it yourself with `withSizeLimit` where you need one.

> <a id="1" href="#^1">[1]</a> *pekko.http.parsing.max-content-length* (applying to server- as well as client-side),
*pekko.http.server.parsing.max-content-length* (server-side only),
*pekko.http.client.parsing.max-content-length* (client-side only) or
*pekko.http.host-connection-pool.client.parsing.max-content-length* (only host-connection-pools)

### Special processing for HEAD requests

Under the [HTTP/1.1 framing rules](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3), a response to
`HEAD` or a response with status `1xx`, `204`, or `304` ends after the header section. It has no message body or
trailers.

A HEAD response can still carry [`Content-Length`](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6) or
[`Transfer-Encoding`](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.1) metadata about the corresponding GET
response. In Pekko HTTP, *HttpEntity.Default* and
*HttpEntity.Chunked* can represent these headers without sending a body.

When an HTTP/1.1 handler returns `205 Reset Content` with a chunked entity backed by `Source.empty`,
a GET response uses `Content-Length: 0`; a HEAD response omits that header. Neither sends a body.

For an incoming HTTP/1.1 `200 OK` response to HEAD, a positive `Content-Length` is available through
@scala[`entity.contentLengthOption`]@java[`entity.getContentLengthOption()`] without any body bytes.
If that header is absent or explicitly zero, both cases produce an empty entity with length zero.
An entity length of zero does not distinguish these two cases.

An *HttpEntity.CloseDelimited* entity does not, by itself, cause the connection
to close after a HEAD response. This allows a HEAD response without `Content-Length` on a persistent HTTP/1.1 connection.

### Choosing a multipart boundary

When creating a multipart entity, prefer @scala[`toEntity`]@java[`toEntity()`] without an explicit boundary
so Pekko HTTP generates one for you.

If you supply a boundary yourself or override the multipart marshaller's boundary generator, choose
a value of 1 to 70 ASCII characters from the grammar in
[RFC 2046 §5.1.1](https://www.rfc-editor.org/rfc/rfc2046.html#section-5.1.1), with no trailing space.
Pass just the boundary value, without any header quotes or the delimiter's two extra hyphens.
Choose a value that does not occur as a delimiter within any of the parts.

The boundary is written to the delimiter lines of the entity as it is. `toEntity(boundary)` throws an
`IllegalArgumentException` for a boundary that is empty, has more than 70 characters, ends with a space or contains a
character that is not in that grammar, such as `*` or a line break.

### Multipart form-data field names

When reading a form-data body part, Pekko HTTP matches the `name` parameter of `Content-Disposition`
case-insensitively. The parameter value is the form field name and retains its original case.

### Link extension attributes

A modeled `Link` preserves extension attributes such as `as=style` on a preload link. Standard attributes
such as `rel` still use their dedicated types. Extension names are normalized to lowercase, and values retain
their original case. An attribute with no value is distinct from one with an explicitly empty value.

Quote the media type in a `type` attribute, as required by [RFC 8288, section 3](https://www.rfc-editor.org/rfc/rfc8288.html#section-3).
With `type="text/css"; as=style`, `as` is a separate link attribute. Pekko HTTP also accepts the legacy unquoted form:
with `type=text/css; as=style`, it parses `as` as a media-type parameter instead.

@scala[Use `LinkParams.extension("as", "style")` or `LinkParams.extension("x-enabled")` with `LinkValue`.
Read an extension's value as an `Option[String]` with `valueOption`.]
@java[Pass `LinkParams.extension("as", "style")` or `LinkParams.extension("x-enabled")` to `LinkValue.create`.
Call `getExtensionValueOption()` directly on either a created or parsed parameter. Standard attributes also return
an empty optional; use `param instanceof LinkParam.Extension` to identify an extension.]

The untyped @scala[`value`]@java[`value()`] accessor returns an empty string for a bare extension.
Use the typed optional accessor to distinguish a bare extension from an explicit empty string.

Ordinary extension values must be representable in an HTTP quoted string, including opaque octets
`0x80` through `0xFF`. The factory rejects values outside that repertoire. An incoming field accepted by
the generic header scanner, but with a value the `Link` model cannot represent, can fall back to `RawHeader`.
The generic model keeps a `name*` extension opaque: it does not encode or decode RFC 8187 values or
choose between the plain and extended forms.

### Multipart form-data filenames

To send a file named `café.txt` to a recipient that decodes percent-encoded filenames, call
`formData.toEntity(boundary, Multipart.FormData.FilenameEncoding.PercentEncoded)` in Scala or Java.
This writes `filename="caf%C3%A9.txt"` without `filename*`. For the same file, `formData.toEntity(boundary)`
uses the `Extended` default and writes an ASCII fallback plus `filename*`.

The @scala[`filename`]@java[`getFilename`] accessor of a form-data body part returns the `filename` parameter as received.
[RFC 7578](https://www.rfc-editor.org/rfc/rfc7578#section-4.2) allows senders to percent-encode non-ASCII filenames,
e.g. `filename="caf%C3%A9.txt"`. If your clients do this, use @scala[`percentDecodedFilename`]@java[`getPercentDecodedFilename`]
to read the filename percent-decoded as UTF-8. Values that are not valid percent-encoded UTF-8 (e.g. `100%.txt`) are
returned unchanged. Decoding is opt-in because a literal `%` is also valid in a filename.

The filename is untrusted client input. Sanitize it before using it as a file system path.

<a id="header-model"></a>
## Header Model

Apache Pekko HTTP contains a rich model of the most common HTTP headers. Parsing and rendering is done automatically so that
applications don't need to care for the actual syntax of headers. Headers not modelled explicitly are represented
as a @apidoc[RawHeader], which is essentially a String/String name/value pair.

When [`Accept`](https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1) is explicitly added to the initial headers of
a response, it advertises the media types preferred for the content of a subsequent request to the same resource.
Pekko HTTP does not add this header to responses automatically.

See these examples of how to deal with headers:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #headers }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #headers }

A modeled `Content-Disposition` retains the full spelling of a valid extension type. For example,
`attachment-preview` is an extension, not the built-in `attachment` type. Complete built-in types still
match case-insensitively. See [RFC 6266, section 4.1](https://www.rfc-editor.org/rfc/rfc6266.html#section-4.1).

## HTTP Headers

A modeled `Content-Location` field can be sent in the initial headers of requests and responses.
In a `PUT` request it can identify where the enclosed content was originally obtained. It does not
change the request target or semantics. See [RFC 9110, Section 8.7](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.7).

When the Apache Pekko HTTP server receives an HTTP request it tries to parse all its headers into their respective
model classes. Independently of whether this succeeds or not, the HTTP layer will
always pass on all received headers to the application. Unknown headers as well as ones with invalid syntax (according
to the header parser) will be made available as @apidoc[RawHeader] instances. For the ones exhibiting parsing errors a
warning message is logged depending on the value of the `illegal-header-warnings` config setting.

When forwarding modeled `ETag`, `If-Match`, `If-None-Match`, and `If-Range` headers, Pekko HTTP preserves literal
backslashes in valid opaque entity tags. An opaque tag is not a quoted string with escape sequences. Origin servers
should still avoid generating tags with backslashes for compatibility with older recipients, as recommended in
[RFC 9110, Section 8.8.3](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3).

When parsing an obsolete RFC 850 HTTP date, Pekko HTTP interprets its two-digit year against the current UTC
time: if the resolved time would be more than 50 years ahead, it uses the preceding century, as specified in
[RFC 9110, Section 5.6.7](https://www.rfc-editor.org/rfc/rfc9110.html#section-5.6.7). This does not change
the two-digit year rule for `Set-Cookie` expiry dates.

Pekko HTTP reads the expiry date of a `Set-Cookie` header with the algorithm of
[RFC 6265, Section 5.1.1](https://www.rfc-editor.org/rfc/rfc6265.html#section-5.1.1). It looks for a time, a day, a month
and a year in any order and skips everything else, such as the day name and the time zone. The month is recognized by
its first three letters, case-insensitively. For example, `Sep`, `Sept`, and `September` all mean September. If the value
has no valid date, `expires` is `DateTime.MinValue`, so the cookie counts as expired. These rules do not apply to HTTP
dates. Disabling modeled header parsing (`modeled-header-parsing = off`) skips cookie modeling and exposes a raw header.

Pekko HTTP matches modeled `Cache-Control` directive names case-insensitively, as specified in
[RFC 9111, Section 5.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2).
It renders modeled names in lowercase and preserves the spelling of unmodeled directive names.

Pekko HTTP accepts quoted decimal arguments when receiving modeled `max-age`, `s-maxage`, `max-stale`, and
`min-fresh` directives for interoperability. It still renders their numeric arguments as unquoted tokens, as required
for senders by [RFC 9111, Section 5.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2).

[Content-Language](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.5) describes the intended audience
of a representation. With modeled header parsing enabled, read its ordered language tags through
@scala[`message.headers[T]`, with the modeled `Content-Language` as the type]@java[`message.getHeaders(ContentLanguage.class)`].
Each field line remains a separate header; an empty field has an empty tag list, and an absent field is not synthesized.
The original spelling of each tag is retained. It is not a language preference list like `Accept-Language`.

Some headers have special status in HTTP and are therefore treated differently from "regular" headers:

Content-Type
: The Content-Type of an HTTP message is modeled as the `contentType` field of the @apidoc[HttpEntity].
The `Content-Type` header therefore doesn't appear in the `headers` sequence of a message.
Also, a `Content-Type` header instance that is explicitly added to the `headers` of a request or response will
not be rendered onto the wire and trigger a warning being logged instead!

Transfer-Encoding
: Messages with `Transfer-Encoding: chunked` are represented @scala[via the `HttpEntity.Chunked`]@java[as a `HttpEntity.Chunked`] entity.
As such chunked messages that do not have another deeper nested transfer encoding will not have a `Transfer-Encoding`
header in their `headers` @scala[sequence]@java[list].
Similarly, a `Transfer-Encoding` header instance that is explicitly added to the `headers` of a request or
response will not be rendered onto the wire and trigger a warning being logged instead!
A `Transfer-Encoding` header that names another transfer coding is rendered. A message must not have both
`Transfer-Encoding` and `Content-Length`, so an HTTP/1.1 message with such a header is sent without `Content-Length`,
also when its entity has a known length: the chunked transfer coding is added as the final coding and frames the body.

Content-Length
: The content length of a message is modelled via its [HttpEntity](#httpentity). As such no `Content-Length` header will ever
be part of a message's `header` sequence.
Similarly, a `Content-Length` header instance that is explicitly added to the `headers` of a request or
response will not be rendered onto the wire and trigger a warning being logged instead!
For an empty HTTP/1.x `204 No Content` response, the renderer does not generate `Content-Length`, even if the
request uses a custom method that normally permits it ([RFC 9110, Section 8.6](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6)).

Server
: The `pekko.http.server.server-header` setting supplies the default `Server` response header.
A modeled `Server` header supplied by the application takes precedence. To disable only the default, set
`pekko.http.server.server-header = ""` or use the `ServerSettings` returned by
@scala[`settings.withServerHeader(None)`]@java[`settings.withServerHeader(Optional.empty())`].
This leaves an explicit `Server` header and automatic `Date` generation unchanged.

User-Agent
: A `User-Agent` header is usually added automatically to any request and its value can be configured via the
`pekko.http.client.user-agent-header` setting. Additionally an application can override the configured header with a
custom one by adding it to the request's `header` sequence.

Date
: The @apidoc[Date] response header is added automatically but can be overridden by supplying it manually.
  In HTTP/1.1 and HTTP/2 server responses, when the cached `Date` is earlier than a modeled `Last-Modified`,
  an automatically generated `Date` is sampled again at render time. An application-supplied `Date` and
  `Last-Modified` are left unchanged.

Connection
: On the server-side Apache Pekko HTTP watches for explicitly added `Connection: close` response headers and as such honors
the potential wish of the application to close the connection after the respective response has been sent out.
An explicit `Connection: close` on the request also takes precedence over a response's `Connection: keep-alive`.
The server sends the final response with `Connection: close` and then closes the connection, as described in
[RFC 9112 §9.6](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.6).
If an HTTP/1.0 request lists both `close` and `keep-alive`, `close` takes precedence.
This does not change the HTTP/1.0 behavior when the request merely has no keep-alive option and does not explicitly ask to close.
The actual logic for determining whether to close the connection is quite involved. It takes into account the
request's method, protocol and potential @apidoc[Connection] header as well as the response's protocol, entity and
potential @apidoc[Connection] header. The @github[renderer tests](/http-core/src/test/scala/org/apache/pekko/http/impl/engine/rendering/ResponseRendererSpec.scala) { #connection-header-table } cover selected combinations.

Strict-Transport-Security
: HTTP Strict Transport Security (HSTS) is a web security policy mechanism which is communicated by the
`Strict-Transport-Security` header. The most important security vulnerability that HSTS can fix is SSL-stripping
man-in-the-middle attacks. The SSL-stripping attack works by transparently converting a secure HTTPS connection into a
plain HTTP connection. The user can see that the connection is insecure, but crucially there is no way of knowing
whether the connection should be secure. HSTS addresses this problem by informing the browser that connections to the
site should always use TLS/SSL. See also [RFC 6797](https://tools.ietf.org/html/rfc6797).


### Extended Content-Disposition filenames

When parsing `Content-Disposition`, Pekko HTTP allows spaces and horizontal tabs between a complete `filename*` value
and the semicolon before the next parameter. This whitespace is not part of the filename.

### Relaying a received message

Some headers only concern the connection on which a message was received. An application that passes a received message
on, such as a reverse proxy, has to remove them first
([RFC 9110, Section 7.6.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-7.6.1)). `withoutHopByHopHeaders` does
that for a request or a response. It removes

* `Connection` and all fields that it names. The named fields are also removed from the trailer of a chunked entity
* `Keep-Alive`, `Proxy-Connection`, `TE`, `Transfer-Encoding` and `Upgrade`

Call it before you add fields of your own. Otherwise, it also removes a field that you have added if the `Connection`
header of the peer names it:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #relay-request }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #relay-request }

The entity stays the same otherwise, a chunked entity stays chunked. Other fields are only removed if `Connection` names
them. For example, remove `Proxy-Authorization` yourself if the next server must not see it. If the next server needs
`TE: trailers`, as gRPC servers do, add this header again as described in
@ref[Creating requests](../client-side/request-and-response.md#creating-requests).

The method doesn't change the `protocol` of the message. To relay a message that was received over HTTP/2 on an HTTP/1.1
connection, also set its protocol with `withProtocol`.

Pekko HTTP doesn't remove the fields that a `Connection` header names when it renders a message, neither for HTTP/1.1 nor
for HTTP/2. At that point, it can't tell the received fields from the ones that the application has added.

<a id="custom-headers"></a>
## Custom Headers

Sometimes you may need to model a custom header type which is not part of HTTP and still be able to use it
as convenient as is possible with the built-in types.

Because of the number of ways one may interact with headers (i.e. try to @scala[match]@java[convert] a @apidoc[CustomHeader] @scala[against]@java[to] a @apidoc[RawHeader]
or the other way around etc), a helper @scala[trait]@java[classes] for custom Header types @scala[and their companions classes ]are provided by Apache Pekko HTTP.
Thanks to extending @apidoc[ModeledCustomHeader] instead of the plain @apidoc[CustomHeader] @scala[such header can be matched]@java[the following methods are at your disposal]:

Scala
:   @@snip [ModeledCustomHeaderSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/server/ModeledCustomHeaderSpec.scala) { #modeled-api-key-custom-header }

Java
:   @@snip [CustomHeaderExampleTest.java](/docs/src/test/java/docs/http/javadsl/CustomHeaderExampleTest.java) { #modeled-api-key-custom-header }

Which allows this @scala[CustomHeader]@java[modeled custom header] to be used in the following scenarios:

Scala
:   @@snip [ModeledCustomHeaderSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/server/ModeledCustomHeaderSpec.scala) { #matching-examples }

Java
:   @@snip [CustomHeaderExampleTest.java](/docs/src/test/java/docs/http/javadsl/CustomHeaderExampleTest.java) { #conversion-creation-custom-header }

Including usage within the header directives like in the following @ref[headerValuePF](../routing-dsl/directives/header-directives/headerValuePF.md) example:

Scala
:   @@snip [ModeledCustomHeaderSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/server/ModeledCustomHeaderSpec.scala) { #matching-in-routes }

Java
:   @@snip [CustomHeaderExampleTest.java](/docs/src/test/java/docs/http/javadsl/CustomHeaderExampleTest.java) { #header-value-pf }

@@@ note { .group-scala }
When defining custom headers, it is better to extend @apidoc[ModeledCustomHeader] instead of its parent @apidoc[CustomHeader].
Custom headers that extend @apidoc[ModeledCustomHeader] automatically comply with the pattern matching semantics that usually apply to built-in
types (such as matching a custom header against a @apidoc[RawHeader] in routing layers of Apache Pekko HTTP applications).
@@@

@@@ note { .group-java }
Implement @apidoc[ModeledCustomHeader] and @java[@javadoc[ModeledCustomHeaderFactory](org.apache.pekko.http.javadsl.model.headers.ModeledCustomHeaderFactory)] instead of @apidoc[CustomHeader] to be
able to use the convenience methods that allow parsing the custom user-defined header from @apidoc[HttpHeader].
@@@

## Attributes

Sometimes it can be useful to keep track of some information associated with a request without
explicitly closing over it. Such information can be attached to a request or response though
message attributes:

Scala
:   @@snip [ModelSpec.scala](/docs/src/test/scala/docs/http/scaladsl/ModelSpec.scala) { #attributes }

Java
:   @@snip [ModelDocTest.java](/docs/src/test/java/docs/http/javadsl/ModelDocTest.java) { #attributes }

Message attributes are only to be used within in your application, they are not present on the wire.

## Parsing / Rendering

Parsing and rendering of HTTP data structures is heavily optimized and for most types there's currently no public API
provided to parse (or render to) Strings or byte arrays.

@@@ note
Various parsing and rendering settings are available to tweak in the configuration under `pekko.http.client[.parsing]`,
`pekko.http.server[.parsing]` and `pekko.http.host-connection-pool[.client.parsing]`, with defaults for all of these
being defined in the `pekko.http.parsing` configuration section.

For example, if you want to change a parsing setting for all components, you can set the `pekko.http.parsing.illegal-header-warnings = off`
value. However this setting can be still overridden by the more specific sections, like for example `pekko.http.server.parsing.illegal-header-warnings = on`.

In this case both `client` and `host-connection-pool` APIs will see the setting `off`, however the server will see `on`.

In the case of `pekko.http.host-connection-pool.client` settings, they default to settings set in `pekko.http.client`,
and can override them if needed. This is useful, since both `client` and `host-connection-pool` APIs,
such as the Client API @scala[`Http().outgoingConnection`]@java[`Http.get(sys).outgoingConnection`] or the Host Connection Pool APIs @scala[`Http().singleRequest`]@java[`Http.get(sys).singleRequest`]
or @scala[`Http().superPool`]@java[`Http.get(sys).superPool`], usually need the same settings, however the `server` most likely has a very different set of settings.
@@@

<a id="registeringcustommediatypes"></a>
## Registering Custom Media Types

Apache Pekko HTTP @scala[@scaladoc[predefines](org.apache.pekko.http.scaladsl.model.MediaTypes$)]@java[@javadoc[predefines](org.apache.pekko.http.javadsl.model.MediaTypes)] most commonly encountered media types and emits them in their well-typed form while parsing http messages.

Sometimes you may want to define a custom media type and inform the parser infrastructure about how to handle these custom
media types, e.g. that `application/custom` is to be treated as `NonBinary` with `WithFixedCharset`. To achieve this you
need to register the custom media type in the server's settings by configuring @apidoc[ParserSettings] like this:

Scala
:   @@snip [CustomMediaTypesSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/CustomMediaTypesSpec.scala) { #application-custom }

Java
:   @@snip [CustomMediaTypesExampleTest.java](/docs/src/test/java/docs/http/javadsl/CustomMediaTypesExampleTest.java) { #application-custom-java }

You may also want to read about MediaType [Registration trees](https://en.wikipedia.org/wiki/Media_type#Registration_trees), in order to register your vendor specific media types
in the right style / place.

<a id="fileextensionmappings"></a>
## File Extension Mappings

The default content-type resolver used by the file and resource directives picks a file's media type from its
extension, ignoring case. Some mappings worth noting:

* `.js` and `.mjs` resolve to `text/javascript`, following
  [RFC 9239](https://www.rfc-editor.org/rfc/rfc9239.html#section-6.1.1), including for precompressed files.
  The legacy `application/javascript` media type remains available for explicit use and is still accepted when
  parsing messages.
* `.webmanifest` resolves to `application/manifest+json`, which always uses UTF-8 and is rendered without a
  charset parameter.
* `.aac` (ADTS) and `.loas` (LATM/LOAS) resolve to the binary `audio/aac` media type, without a charset parameter.

<a id="registeringcustomstatuscodes"></a>
## Registering Custom Status Codes

Similarly to media types, Apache Pekko HTTP @scala[@scaladoc:[predefines](org.apache.pekko.http.scaladsl.model.StatusCodes$)]@java[@javadoc:[predefines](org.apache.pekko.http.javadsl.model.StatusCodes)]
well-known status codes, however sometimes you may need to use a custom one (or are forced to use an API which returns custom status codes).
Custom status reasons may be empty and may contain horizontal tabs, printable ASCII and ISO-8859-1
characters above DEL, as specified by RFC 9112 section 4. Other control characters, DEL and characters
outside the ISO-8859-1 range are rejected with `IllegalArgumentException` at construction, including
when copying a status code. A status code value must have exactly three digits (100 to 999), as the status line
requires (RFC 9112 section 4); other values are rejected with `IllegalArgumentException` as well.
For an unregistered status code, HTTP/1.1 drops invalid characters from the
received reason; HTTP/2 has no reason phrase and uses an empty string. Both clients preserve an unknown
three-digit code in the 100–599 range and interpret it according to its class (RFC 9110 section 15).
If a code is not predefined, both use the configured reason and entity semantics when a custom status is registered.
HTTP/2 applies custom registrations only within 100–599; a registration outside that range does not make it a valid HTTP/2 status.
For compatibility, the HTTP/1.1 parser still honors explicitly registered three-digit status values outside that range.
The HTTP/1.1 client also accepts an unregistered code in the 600–999 range. It preserves the code and processes the
response like a 5xx response, as a failure that can carry content (RFC 9110 section 15). A code below 100 is rejected.

The Scala and Java examples below use `777` and therefore demonstrate HTTP/1.1 compatibility only.
To register a custom final status for HTTP/2, use a non-predefined code in the 200–599 range.

You can register custom status codes by configuring @apidoc[ParserSettings] like this:

Scala
:   @@snip [CustomStatusCodesSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/CustomStatusCodesSpec.scala) { #application-custom }

Java
:   @@snip [CustomStatusCodesExampleTest.java](/docs/src/test/java/docs/http/javadsl/CustomStatusCodesExampleTest.java) { #application-custom-java }

<a id="registeringcustommethod"></a>
## Registering Custom HTTP Method

Apache Pekko HTTP also allows you to define custom HTTP methods, other than the well-known methods @scala[@scaladoc[predefined](org.apache.pekko.http.scaladsl.model.HttpMethods$)]@java[@javadoc[predefined](org.apache.pekko.http.javadsl.model.HttpMethods)] in Apache Pekko HTTP.
To use a custom HTTP method, you need to define it, and then add it to parser settings like below:

Scala
:   @@snip [CustomHttpMethodSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/CustomHttpMethodSpec.scala) { #application-custom }

Java
:   @@snip [CustomHttpMethodsExampleTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/CustomHttpMethodExamplesTest.java) { #customHttpMethod }

The name of a custom method must be a *token* (RFC 9110 §5.6.2): letters, digits and the characters
`` !#$%&'*+-.^_`|~ ``. Anything else — a space, a control character, a delimiter such as `/` or `:`, a character
outside ASCII — is rejected with an `IllegalArgumentException` when the method is created. The name is written into the
request line as given, ahead of the request target, so a space, CR or LF in it would end the method early and let the
rest be read as the target, the protocol or a header.
