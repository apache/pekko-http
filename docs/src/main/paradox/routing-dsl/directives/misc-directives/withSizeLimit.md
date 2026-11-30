<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# withSizeLimit

@@@ div { .group-scala }

## Signature

@@signature [MiscDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/MiscDirectives.scala) { #withSizeLimit }

@@@

## Description

Fails the stream with `EntityStreamSizeException` if its request entity size exceeds given limit. Limit given
as parameter overrides limit configured with `pekko.http.parsing.max-content-length`.

The whole mechanism of entity size checking is intended to prevent certain Denial-of-Service attacks.
So suggested setup is to have `pekko.http.parsing.max-content-length` relatively low and use `withSizeLimit`
directive for endpoints which expects bigger entities.

See also @ref[withoutSizeLimit](withoutSizeLimit.md) for skipping request entity size check.

## Examples

Scala
:   @@snip [MiscDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MiscDirectivesExamplesSpec.scala) { #withSizeLimit-example }

Java
:   @@snip [MiscDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/MiscDirectivesExamplesTest.java) { #withSizeLimitExample }

@@@ div { .group-scala }

Beware that request entity size check is executed when entity is consumed. Therefore in the following example
even request with entity greater than argument to `withSizeLimit` will succeed (because this route
does not consume entity):

@@snip [MiscDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MiscDirectivesExamplesSpec.scala) { #withSizeLimit-execution-moment-example }

@@@

Directive `withSizeLimit` is implemented in terms of `HttpEntity.withSizeLimit` which means that in case of
nested `withSizeLimit` directives the innermost is applied. For an entity whose size is checked by the
stream, the two scopes nest in opposite orders:

```text
Route nesting                  Stream attribute scopes, from outside in
withSizeLimit(500)             +-- limit 800 (least specific at the check)
  withSizeLimit(800)              +-- limit 500
    read the entity                  +-- original entity source
```

The outer route sets its limit first. The inner route then wraps the entity
stream with its limit. Route nesting and stream attribute specificity therefore
point in opposite directions in this example. The size check deliberately
reads the least-specific size-limit attribute (Streams' internal `getFirst`),
so the inner route's 800-byte limit wins.

Scala
:   @@snip [MiscDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/MiscDirectivesExamplesSpec.scala) { #withSizeLimit-nested-example }

Java
:   @@snip [MiscDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/MiscDirectivesExamplesTest.java) { #withSizeLimitExampleNested }
