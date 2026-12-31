<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# CacheConditionDirectives

For a GET received as HTTP/2, `conditionalWithRepresentationLength` can advertise the known selected
representation length on a bodyless `304 Not Modified` response. See
@ref[Known representation size on a 304 response](../../../server-side/http2.md#known-representation-size-on-a-304-response).
Use @ref[conditional](conditional.md) when that length is unknown.

@@toc { depth=1 }

@@@ index

* [conditional](conditional.md)

@@@
