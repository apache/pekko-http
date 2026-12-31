<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# listDirectoryContents

@@@ div { .group-scala }

## Signature

@@signature [FileAndResourceDirectives.scala](/http/src/main/scala/org/apache/pekko/http/scaladsl/server/directives/FileAndResourceDirectives.scala) { #listDirectoryContents }

@@@

## Description

Completes `GET` requests with a unified listing of the contents of all given directories. The actual rendering of the
directory contents is performed by the in-scope @apidoc[Marshaller[DirectoryListing]].

To just serve files use @ref[getFromDirectory](getFromDirectory.md).

To serve files and provide a browseable directory listing use @ref[getFromBrowseableDirectories](getFromBrowseableDirectories.md) instead.

The rendering can be overridden by providing a custom @scala[@apidoc[Marshaller[DirectoryListing]]]@java[`DirectoryRenderer` implementation], you can read more about it in
@ref[getFromDirectory](getFromDirectory.md) 's documentation.

The default rendering shows file names as they are and percent-encodes them in the links, so that a name with
characters such as `#`, `?`, `%` or a space leads to the listed file. A custom rendering has to do the same:
`DirectoryListing.path` and the file names are not ready to be used in a link as they are.
If the request path starts with `//`, so does `DirectoryListing.path`. Links then have to start with `/.//`, because a
link that starts with `//` names another host.

Note that it's not required to wrap this directive with `get` as this directive will only respond to `GET` requests.

## Example

Scala
:  @@snip [FileAndResourceDirectivesExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/directives/FileAndResourceDirectivesExamplesSpec.scala) { #listDirectoryContents-examples }

Java
:  @@snip [FileAndResourceDirectivesExamplesTest.java](/docs/src/test/java/docs/http/javadsl/server/directives/FileAndResourceDirectivesExamplesTest.java) { #listDirectoryContents }
