/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.javadsl.server.directives

import java.io.File

import scala.annotation.varargs
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.annotation.{ ApiMayChange, DoNotInherit }
import pekko.http.impl.util.Util.convertIterable
import pekko.http.javadsl.marshalling.Marshaller
import pekko.http.javadsl.model.ContentType
import pekko.http.javadsl.model.RequestEntity
import pekko.http.javadsl.model.headers.{ EntityTag, HttpEncoding }
import pekko.http.javadsl.server.{ Route, RoutingJavaMapping }
import pekko.http.scaladsl.server.{ directives => sdirectives, Directives => D }

abstract class DirectoryListing {
  def getPath: String
  def isRoot: Boolean
  def getFiles: java.util.List[File]
}

trait DirectoryRenderer {

  /** The route passes its current `renderVanityFooter` setting when requesting the listing marshaller. */
  def directoryMarshaller(renderVanityFooter: Boolean): Marshaller[DirectoryListing, RequestEntity]
}

/**
 * A file with the content of `getFromFileVariants` in one encoding.
 *
 * @since 2.1.0
 */
@ApiMayChange
@DoNotInherit
abstract class FileVariant private[http] ()

/**
 * @since 2.1.0
 */
@ApiMayChange
object FileVariant {
  import pekko.http.impl.util.JavaMapping.Implicits._

  /**
   * @param encoding the encoding of the file, `HttpEncodings.IDENTITY` for the original file
   * @param file the file, which is served as it is
   * @param entityTag a strong entity tag for the bytes of this file
   * @throws IllegalArgumentException if the entity tag is weak
   * @since 2.1.0
   */
  def create(encoding: HttpEncoding, file: File, entityTag: EntityTag): FileVariant =
    sdirectives.FileVariant(encoding.asScala, file, entityTag.asScala)
}

/**
 * Directives that load files and resources.
 *
 * For the directives in this class, the "default classloader" is defined as the classloader that has loaded
 * the pekko.actor.ActorSystem class.
 */
abstract class FileAndResourceDirectives extends ExecutionDirectives {
  import RoutingJavaMapping._

  import pekko.http.impl.util.JavaMapping.Implicits._

  /**
   * Completes GET requests with the content of the given resource loaded from the default ClassLoader,
   * using the default content type resolver.
   * If the resource cannot be found or read the Route rejects the request.
   *
   * A path that contains a `..` segment, a backslash or a NUL character is rejected, unless the
   * `pekko.http.routing.reject-unsafe-resource-names` setting is turned off. The directive does not otherwise know
   * which prefix a path was built from, so validate any request-derived part of the path, or use
   * `getFromResourceDirectory`, which serves only resources below the given directory.
   */
  def getFromResource(path: String): Route = RouteAdapter {
    D.getFromResource(path)
  }

  /**
   * Completes GET requests with the content of the given resource loaded from the default ClassLoader,
   * using the given content type resolver.
   * If the resource cannot be found or read the Route rejects the request.
   */
  def getFromResource(path: String, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromResource(path)(resolver.asScala)
  }

  /**
   * Completes GET requests with the content of the given resource loaded from the default ClassLoader,
   * with the given content type.
   * If the resource cannot be found or read the Route rejects the request.
   */
  def getFromResource(path: String, contentType: ContentType): Route = RouteAdapter {
    D.getFromResource(path, contentType.asScala)
  }

  /**
   * Completes GET requests with the content of the given resource loaded from the given ClassLoader,
   * with the given content type.
   * If the resource cannot be found or read the Route rejects the request.
   */
  def getFromResource(path: String, contentType: ContentType, classLoader: ClassLoader): Route = RouteAdapter {
    D.getFromResource(path, contentType.asScala, classLoader)
  }

  /**
   * Same as "getFromDirectory" except that the file is not fetched from the file system but rather from a
   * "resource directory", using the default ClassLoader, resolving content type using the default content type
   * resolver.
   *
   * If the requested resource is itself a directory or cannot be found or read the Route rejects the request.
   */
  def getFromResourceDirectory(directoryName: String): Route = RouteAdapter {
    D.getFromResourceDirectory(directoryName)
  }

  /**
   * Same as "getFromDirectory" except that the file is not fetched from the file system but rather from a
   * "resource directory", using the given ClassLoader, resolving content type using the default content type
   * resolver.
   *
   * If the requested resource is itself a directory or cannot be found or read the Route rejects the request.
   */
  def getFromResourceDirectory(directoryName: String, classLoader: ClassLoader): Route = RouteAdapter {
    D.getFromResourceDirectory(directoryName, classLoader)
  }

  /**
   * Same as "getFromDirectory" except that the file is not fetched from the file system but rather from a
   * "resource directory", using the default ClassLoader, resolving content type using the given content type
   * resolver.
   *
   * If the requested resource is itself a directory or cannot be found or read the Route rejects the request.
   */
  def getFromResourceDirectory(directoryName: String, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromResourceDirectory(directoryName)(resolver.asScala)
  }

  /**
   * Same as "getFromDirectory" except that the file is not fetched from the file system but rather from a
   * "resource directory", using the given ClassLoader, resolving content type using the given content type
   * resolver.
   *
   * If the requested resource is itself a directory or cannot be found or read the Route rejects the request.
   */
  def getFromResourceDirectory(directoryName: String, resolver: ContentTypeResolver, classLoader: ClassLoader): Route =
    RouteAdapter {
      D.getFromResourceDirectory(directoryName, classLoader)(resolver.asScala)
    }

  /**
   * Completes GET requests with the content of the given file, resolving the content type using the default resolver.
   * If the file cannot be found or read the request is rejected.
   */
  def getFromFile(file: File): Route = RouteAdapter {
    D.getFromFile(file)
  }

  /**
   * Completes GET requests with the content of the given file, resolving the content type using the given resolver.
   * If the file cannot be found or read the request is rejected.
   */
  def getFromFile(file: File, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromFile(file)(resolver.asScala)
  }

  /**
   * Completes GET requests with the content of the given file, using the content type.
   * If the file cannot be found or read the request is rejected.
   */
  def getFromFile(file: File, contentType: ContentType): Route = RouteAdapter {
    D.getFromFile(file, contentType.asScala)
  }

  /**
   * Completes GET requests with the content of a file or of one of its precompressed variants, depending on the
   * `Accept-Encoding` header of the request.
   *
   * Exactly one variant must have the `identity` encoding. This is the original file. It is used if the client does not
   * prefer another variant, and the request is rejected if it cannot be found or read. Other variants that cannot be
   * found or read are left out. If the client prefers several of them equally, the first one in the list is used.
   *
   * Unless `pekko.http.routing.file-get-conditional` is turned off, preconditions are evaluated with the entity tag and
   * the modification time of the selected file. The files must not change while the route uses the same entity tags.
   *
   * Byte ranges are not supported, and the files are not compressed on demand.
   *
   * @since 2.1.0
   */
  @ApiMayChange
  def getFromFileVariants(variants: java.lang.Iterable[FileVariant], contentType: ContentType): Route = RouteAdapter {
    D.getFromFileVariants(convertIterable[FileVariant, sdirectives.FileVariant](variants), contentType.asScala)
  }

  /**
   * Completes GET requests with the content of the given file, resolving the content type using the default resolver.
   * If the file cannot be found or read the request is rejected.
   */
  def getFromFile(file: String): Route = RouteAdapter {
    D.getFromFile(file)
  }

  /**
   * Completes GET requests with the content of the given file, resolving the content type using the given resolver.
   * If the file cannot be found or read the request is rejected.
   */
  def getFromFile(file: String, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromFile(file)(resolver.asScala)
  }

  /**
   * Completes GET requests with the content of a file underneath the given directory, using the default content-type resolver.
   * If the file cannot be read the Route rejects the request.
   */
  def getFromDirectory(directoryPath: String): Route = RouteAdapter {
    D.getFromDirectory(directoryPath)
  }

  /**
   * Completes GET requests with the content of a file underneath the given directory, using the given content-type resolver.
   * If the file cannot be read the Route rejects the request.
   */
  def getFromDirectory(directoryPath: String, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromDirectory(directoryPath)(resolver.asScala)
  }

  /**
   * Same as `getFromBrowseableDirectories` with only one directory.
   */
  def getFromBrowseableDirectory(directory: String, renderer: DirectoryRenderer, resolver: ContentTypeResolver): Route =
    RouteAdapter {
      D.getFromBrowseableDirectory(directory)(renderer.asScala, resolver.asScala)
    }

  /**
   * Same as `getFromBrowseableDirectories` with only one directory.
   */
  def getFromBrowseableDirectory(directory: String, renderer: DirectoryRenderer): Route = RouteAdapter {
    D.getFromBrowseableDirectory(directory)(renderer.asScala, defaultContentTypeResolver.asScala)
  }

  /**
   * Same as `getFromBrowseableDirectories` with only one directory.
   */
  def getFromBrowseableDirectory(directory: String, resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromBrowseableDirectory(directory)(defaultDirectoryRenderer.asScala, resolver.asScala)
  }

  /**
   * Same as `getFromBrowseableDirectories` with only one directory.
   */
  def getFromBrowseableDirectory(directory: String): Route = RouteAdapter {
    D.getFromBrowseableDirectory(directory)
  }

  /**
   * Serves the content of the given directories as a file system browser, i.e. files are sent and directories
   * served as browseable listings.
   */
  def getFromBrowseableDirectories(directories: java.lang.Iterable[String], renderer: DirectoryRenderer,
      resolver: ContentTypeResolver): Route = RouteAdapter {
    D.getFromBrowseableDirectories(directories.asScala.toSeq: _*)(renderer.asScala, resolver.asScala)
  }

  /**
   * Serves the content of the given directories as a file system browser, i.e. files are sent and directories
   * served as browseable listings.
   */
  def getFromBrowseableDirectories(directories: java.lang.Iterable[String], renderer: DirectoryRenderer): Route =
    RouteAdapter {
      D.getFromBrowseableDirectories(directories.asScala.toSeq: _*)(renderer.asScala,
        defaultContentTypeResolver.asScala)
    }

  /**
   * Serves the content of the given directories as a file system browser, i.e. files are sent and directories
   * served as browseable listings.
   */
  def getFromBrowseableDirectories(directories: java.lang.Iterable[String], resolver: ContentTypeResolver): Route =
    RouteAdapter {
      D.getFromBrowseableDirectories(directories.asScala.toSeq: _*)(defaultDirectoryRenderer.asScala, resolver.asScala)
    }

  /**
   * Serves the content of the given directories as a file system browser, i.e. files are sent and directories
   * served as browseable listings.
   */
  @varargs def getFromBrowseableDirectories(directories: String*): Route = RouteAdapter {
    D.getFromBrowseableDirectories(directories: _*)
  }

  /**
   * Completes GET requests with a unified listing of the contents of all given directories.
   * The actual rendering of the directory contents is performed by the in-scope `Marshaller[DirectoryListing]`.
   */
  @varargs def listDirectoryContents(directories: String*): Route = RouteAdapter {
    D.listDirectoryContents(directories: _*)(defaultDirectoryRenderer.asScala)
  }

  /**
   * Completes GET requests with a unified listing of the contents of all given directories.
   * The actual rendering of the directory contents is performed by the in-scope `Marshaller[DirectoryListing]`.
   */
  @varargs def listDirectoryContents(directoryRenderer: DirectoryRenderer, directories: String*): Route = RouteAdapter {
    D.listDirectoryContents(directories: _*)(directoryRenderer.asScala)
  }

  /** Default `DirectoryRenderer` to be used with directory listing directives. */
  def defaultDirectoryRenderer: DirectoryRenderer =
    pekko.http.scaladsl.server.directives.FileAndResourceDirectives.DirectoryRenderer.defaultDirectoryRenderer

  /** Default `ContentTypeResolver`. */
  def defaultContentTypeResolver: ContentTypeResolver =
    pekko.http.scaladsl.server.directives.ContentTypeResolver.Default
}
