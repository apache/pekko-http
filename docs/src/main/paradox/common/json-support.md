<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# JSON Support

Apache Pekko HTTP's @ref[marshalling](marshalling.md) and @ref[unmarshalling](unmarshalling.md) infrastructure makes it rather easy to seamlessly convert application-domain objects from and to JSON.
Integration with @scala[[spray-json]]@java[[Jackson]] is provided out of the box through the @scala[`pekko-http-spray-json`]@java[`pekko-http-jackson`] module.
Integration with other JSON libraries are supported by the community.
See @ref[the list of current community extensions for Apache Pekko HTTP](../examples-and-extensions.md#extensions).

@@@ div { .group-java }

## Jackson Support

To make use of the support module for (un)marshalling from and to JSON with [Jackson], add a library dependency onto:

@@dependency [sbt,Gradle,Maven] {
  bomGroup2="org.apache.pekko" bomArtifact2="pekko-http-bom_$scala.binary.version$" bomVersionSymbols2="PekkoHttpVersion"
  symbol="PekkoHttpVersion"
  value="$project.version$"
  group="org.apache.pekko"
  artifact="pekko-http-jackson_$scala.binary.version$"
  version="PekkoHttpVersion"
}

`pekko-http-jackson` supports Jackson v2 while `pekko-http-jackson3` supports Jackson v3 (see below for details).

It is recommended that you read the @extref[pekko-serialization-jackson](pekko-docs:serialization-jackson.html) docs and in particular, the Security concerns.
Pekko HTTP Jackson support also strongly discourages the use of `JsonTypeInfo` with `Id.CLASS` or `Id.MINIMAL_CLASS`. Use `Id.NAME` or another of the safe options.

The Pet Store example uses `Jackson.unmarshaller(Pet.class)` to read a JSON request body as a `Pet`.
The resulting @apidoc[Unmarshaller[HttpEntity, Pet]] expects the content type `application/json`.

@@snip [PetStoreExample.java](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/petstore/PetStoreExample.java) { #imports #unmarshall }

To write JSON with either Jackson module, call `Jackson.marshaller()` without a class argument.
It returns a @apidoc[Marshaller[T, RequestEntity]]. The `complete` directive below takes the status code,
the value and this entity marshaller as separate arguments.

@@snip [PetStoreExample.java](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/petstore/PetStoreExample.java) { #imports #marshall }

`RequestContext.complete` and the two-argument `complete(value, marshaller)` directive require a
@apidoc[Marshaller[T, HttpResponse]]. For a request context `ctx`, import
`org.apache.pekko.http.javadsl.marshalling.Marshaller` and adapt the entity marshaller with
`ctx.complete(thePet, Marshaller.entityToResponse(StatusCodes.OK, Jackson.<Pet>marshaller()))`.

`pekko-http-jackson` uses a Jackson `ObjectMapper` config that closely matches the Jackson default config.
If you want to control the setup of the `ObjectMapper` yourself, you can build your own
using the Jackson APIs. There are methods in `org.apache.pekko.http.javadsl.marshallers.jackson.Jackson`
that can take an `ObjectMapper` instance as input instead of having `pekko-http-jackson` build one for you.

A mapper that you build from scratch has none of the setup that the Jackson modules of Pekko HTTP apply to their
default mapper. That setup comes from the `pekko.http.marshallers.jackson` config (`pekko.http.marshallers.jackson3`
for `pekko-http-jackson3`): the stream constraints, the buffer recycler pool and, since 2.1.0, Jackson features.
There are two ways to change the setup without losing the rest of it.

**Jackson features in the config.** Each of these sections takes the names of the constants of a Jackson feature
enum, set to `on` or `off`. The section names are the same as in
@extref[pekko-serialization-jackson](pekko-docs:serialization-jackson.html):

| Section | Jackson enum | Module |
|---|---|---|
| `serialization-features` | `SerializationFeature` | both |
| `deserialization-features` | `DeserializationFeature` | both |
| `mapper-features` | `MapperFeature` | both |
| `enum-features` | `EnumFeature` | both |
| `datetime-features` | `DateTimeFeature` | `pekko-http-jackson3` |
| `stream-read-features` | `StreamReadFeature` | both |
| `stream-write-features` | `StreamWriteFeature` | both |
| `json-read-features` | `JsonReadFeature` | both |
| `json-write-features` | `JsonWriteFeature` | both |
| `json-parser-features` | `JsonParser.Feature` | `pekko-http-jackson` |
| `json-generator-features` | `JsonGenerator.Feature` | `pekko-http-jackson` |

Features that are not listed keep the Jackson default, and an unknown name fails the creation of the mapper. The
settings apply to the default mapper, that is to the methods that take no mapper, such as `Jackson.marshaller()` and
`Jackson.unmarshaller(MyType.class)`. They are read with `ConfigFactory.load()`, so put them in your
`application.conf`. A config that is only passed to the `ActorSystem` is not used.

`pekko-http-jackson` writes the properties of an object in alphabetical order by default, as its reference config
enables `MapperFeature.SORT_PROPERTIES_ALPHABETICALLY`. To write them without sorting them, switch the feature off in
your `application.conf`:

```
pekko.http.marshallers.jackson {
  mapper-features {
    SORT_PROPERTIES_ALPHABETICALLY = off
  }
}
```

Without sorting, a record is written in the order of its components. For other classes the order is not guaranteed,
as the JVM does not guarantee the order of the methods that Jackson finds, so use `@JsonPropertyOrder` where you need
a fixed order.

The settings of `pekko-http-jackson3` are under `pekko.http.marshallers.jackson3`. Sorting alphabetically is the
default of Jackson 3, but it writes the properties that are constructor parameters first, in the order of the
parameters. A record is therefore written in the order of its components, and switching
`SORT_PROPERTIES_ALPHABETICALLY` off does not change that. To write records in alphabetical order, as
`pekko-http-jackson` does by default, switch off `MapperFeature.SORT_CREATOR_PROPERTIES_FIRST`:

```
pekko.http.marshallers.jackson3 {
  mapper-features {
    SORT_CREATOR_PROPERTIES_FIRST = off
  }
}
```

The reference config of `pekko-http-jackson3` enables `DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES`, which you
can switch off under `deserialization-features`.

**A preconfigured mapper builder.** For a mapper that differs from the default one, or for settings that are not
features, such as registering a Jackson module, use `Jackson.mapperBuilder()` (available in both modules since 2.1.0).
It returns a new `JsonMapper.Builder` that already has the setup from the config, so what you change on it takes
precedence. Pass the builder to the methods that create a marshaller or an unmarshaller:

```java
Marshaller<Pet, RequestEntity> marshaller =
    Jackson.marshaller(
        Jackson.mapperBuilder().disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY));
```

Each of these calls creates a mapper of its own, so changing the builder afterwards does not affect a marshaller or
an unmarshaller that was created from it. To share one mapper between a marshaller and an unmarshaller, build it
yourself and pass it to the methods that take an `ObjectMapper`:

```java
JsonMapper mapper =
    Jackson.mapperBuilder().disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build();
Marshaller<Pet, RequestEntity> marshaller = Jackson.marshaller(mapper);
Unmarshaller<HttpEntity, Pet> unmarshaller = Jackson.unmarshaller(mapper, Pet.class);
```

Refer to @github[this file](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/petstore/PetStoreExample.java) in the sources for the complete Pet Store example.

We also now support Jackson v3. 

@@dependency [sbt,Gradle,Maven] {
  bomGroup2="org.apache.pekko" bomArtifact2="pekko-http-bom_$scala.binary.version$" bomVersionSymbols2="PekkoHttpVersion"
  symbol="PekkoHttpVersion"
  value="$project.version$"
  group="org.apache.pekko"
  artifact="pekko-http-jackson3_$scala.binary.version$"
  version="PekkoHttpVersion"
}

`pekko-http-jackson3` works in much the same way as `pekko-http-jackson` but uses the newer
version of Jackson libs (`tool.jackson` jars). This lib has a class called `org.apache.pekko.http.javadsl.marshallers.jackson3.Jackson`.

@@@


@@@ div { .group-scala }

## spray-json Support

The @scaladoc[SprayJsonSupport](org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport) trait provides a `FromEntityUnmarshaller[T]` and `ToEntityMarshaller[T]` for every type `T`
that an implicit `spray.json.RootJsonReader` and/or `spray.json.RootJsonWriter` (respectively) is available for.

To enable automatic support for (un)marshalling from and to JSON with [spray-json], add a library dependency onto:

@@dependency [sbt,Gradle,Maven] {
  bomGroup2="org.apache.pekko" bomArtifact2="pekko-http-bom_$scala.binary.version$" bomVersionSymbols2="PekkoHttpVersion"
  symbol="PekkoHttpVersion"
  value="$project.version$"
  group="org.apache.pekko"
  artifact="pekko-http-spray-json_$scala.binary.version$"
  version="PekkoHttpVersion"
}

Next, provide a `RootJsonFormat[T]` for your type and bring it into scope. Check out the [spray-json] documentation for more info on how to do this.

Finally, import the `FromEntityUnmarshaller[T]` and `ToEntityMarshaller[T]` implicits directly from `SprayJsonSupport` as shown in the example below or mix the `org.apache.pekko.http.scaladsl.marshallers.sprayjson.SprayJsonSupport` trait into your JSON support module.

Once you have done this (un)marshalling between JSON and your type `T` should work nicely and transparently.

@@snip [SprayJsonExampleSpec.scala](/docs/src/test/scala/docs/http/scaladsl/SprayJsonExampleSpec.scala) { #minimal-spray-json-example }

## Using Jackson from Scala

To read and write Java records with Jackson 2, add the following dependency:

@@dependency [sbt,Gradle,Maven] {
  symbol="PekkoHttpVersion"
  value="$project.version$"
  group="org.apache.pekko"
  artifact="pekko-http-jackson_$scala.binary.version$"
  version="PekkoHttpVersion"
}

You don't need a spray-json format for the record. Use `asScalaEntityMarshaller` to adapt the Java entity
marshaller and `asScala` to adapt the unmarshaller.

The example assumes the Pet Store's @github[Pet record](/http-tests/src/main/java/org/apache/pekko/http/javadsl/server/examples/petstore/Pet.java)
is in scope and an implicit actor system named `system` is available.

@@snip [UnmarshalSpec.scala](/docs/src/test/scala/docs/http/scaladsl/UnmarshalSpec.scala) { #scala-jackson }

For Jackson 3, import `org.apache.pekko.http.javadsl.marshallers.jackson3.Jackson` and use this dependency instead:

@@dependency [sbt,Gradle,Maven] {
  symbol="PekkoHttpVersion"
  value="$project.version$"
  group="org.apache.pekko"
  artifact="pekko-http-jackson3_$scala.binary.version$"
  version="PekkoHttpVersion"
}

@@@ 

<a id="json-streaming-client-side"></a>
## Consuming JSON Streaming style APIs

A popular way of implementing streaming APIs is [JSON Streaming](https://en.wikipedia.org/wiki/JSON_Streaming) (see @ref[Source Streaming](../routing-dsl/source-streaming-support.md)
for documentation on building server-side of such API).

Depending on the way the API returns the streamed JSON (newline delimited, raw sequence of objects, or "infinite array") 
you may have to apply a different framing mechanism, but the general idea remains the same: consuming the infinite entity stream
and applying a framing to it, such that the single objects can be easily deserialized using the usual marshalling infrastructure:

Scala
:   @@snip [EntityStreamingSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/server/EntityStreamingSpec.scala) { #json-streaming-client-example }
 
Java
:   @@snip [HttpClientExampleDocTest.java](/docs/src/test/java/docs/http/javadsl/server/JsonStreamingExamplesTest.java) { #json-streaming-client-example-raw }

@@@ div { .group-scala }

In the above example the marshalling is handled by the implicitly provided `JsonEntityStreamingSupport`, which is also used when building server-side streaming APIs.
You can also achieve the same more explicitly, by manually connecting the entity byte stream through a framing and then deserialization stage: 

Scala
:   @@snip [EntityStreamingSpec.scala](/http-tests/src/test/scala/org/apache/pekko/http/scaladsl/server/EntityStreamingSpec.scala) { #json-streaming-client-example-raw }
 
@@@

@@@ div { .group-java }

In the above example the `JsonEntityStreamingSupport` class is used to obtain the proper framing, though you could also
pick the framing manually by using `org.apache.pekko.stream.javadsl.Framing` or `org.apache.pekko.stream.javadsl.JsonFraming`. 
Framing stages are used to "chunk up" the pieces of incoming bytes into appropriately sized pieces of valid JSON,
which then can be handled easily by a not-streaming JSON serializer such as jackson in the example. This technique is simpler to use
and often good enough rather than writing a fully streaming JSON parser (which also is possible). 

@@@ 


@@@ div { .group-scala }

## Pretty printing

By default, spray-json marshals your types to compact printed JSON by implicit conversion using `CompactPrinter`, as defined in:

@@snip [SprayJsonSupport.scala](/http-marshallers-scala/http-spray-json/src/main/scala/org/apache/pekko/http/scaladsl/marshallers/sprayjson/SprayJsonSupport.scala) { #sprayJsonMarshallerConverter }

Alternatively to marshal your types to pretty printed JSON, bring a `PrettyPrinter` in scope to perform implicit conversion.

@@snip [SprayJsonPrettyMarshalSpec.scala](/docs/src/test/scala/docs/http/scaladsl/SprayJsonPrettyMarshalSpec.scala) { #example }

To learn more about how spray-json works please refer to its [documentation][spray-json].

@@@

[spray-json]: https://github.com/spray/spray-json
[jackson]: https://github.com/FasterXML/jackson
