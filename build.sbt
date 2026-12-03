/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

import ValidatePullRequest._
import net.bzzt.reproduciblebuilds.ReproducibleBuildsPlugin.reproducibleBuildsCheckResolver
import com.github.pjfanning.pekkobuild._
import Dependencies.{ h2specArtifactExtension, h2specAsset, h2specExe, h2specName, h2specUrl, h2specVersion }
import com.typesafe.sbt.MultiJvmPlugin.autoImport._
import java.io.OutputStream
import java.net.URI
import java.nio.file.{ Files, Path, StandardCopyOption }
import java.nio.file.attribute.{ PosixFileAttributeView, PosixFilePermission }
import java.security.{ DigestInputStream, MessageDigest }
import java.util.HexFormat
import javax.net.ssl.HttpsURLConnection

import sbtdynver.GitDescribeOutput
import spray.boilerplate.BoilerplatePlugin
import com.lightbend.paradox.apidoc.ApidocPlugin.autoImport.apidocRootPackage
import com.github.sbt.junit.jupiter.sbt.Import.JupiterKeys

sourceDistName := "apache-pekko-http"
sourceDistIncubating := false

ThisBuild / reproducibleBuildsCheckResolver := Resolver.ApacheMavenStagingRepo
// MiMa filters for changes made after 2.0.0 go in src/main/mima-filters/2.1.x.backwards.excludes (or a later 2.x directory)
ThisBuild / pekkoMimaPreviousVersion := "2.0.0"

ThisBuild / javafmtFormatterCompatibleJavaVersion := 17
ThisBuild / javafmtSortImports := false

ThisBuild / JupiterKeys.junitJupiterVersion := "6.1.3"
ThisBuild / JupiterKeys.junitPlatformVersion := "6.1.3"

// The Scalafix fixture and test projects are deliberately not in the root aggregation.
addCommandAlias(
  "checkLicenseHeaders",
  Seq(
    "http-scalafix-test-input / headerCheckAll",
    "http-scalafix-test-output / headerCheckAll",
    "http-scalafix-tests / headerCheckAll",
    "+headerCheckAll").mkString("; "))
addCommandAlias("checkCodeStyle", "scalafmtCheckAll; scalafmtSbtCheck; javafmtCheckAll; checkLicenseHeaders")
addCommandAlias("applyCodeStyle", "+headerCreateAll; scalafmtAll; scalafmtSbt; javafmtAll")
addCommandAlias(name = "sortImports", value = ";scalafixEnable; scalafixAll OrganizeImports; scalafmtAll")

inThisBuild(Def.settings(
  apiURL := {
    val apiVersion = if (isSnapshot.value) "current" else version.value
    Some(url(s"https://pekko.apache.org/api/pekko-http/$apiVersion/"))
  },
  scmInfo := Some(
    ScmInfo(url("https://github.com/apache/pekko-http"), "git@github.com:apache/pekko-http.git")),
  description := "Apache Pekko Http: Modern, fast, asynchronous, streaming-first HTTP server and client.",
  testOptions ++= Seq(
    Tests.Argument(TestFrameworks.JUnit, "-q", "-v"),
    Tests.Argument(TestFrameworks.ScalaTest, "-oDF")),
  Dependencies.Versions,
  shellPrompt := { s => Project.extract(s).currentProject.id + " > " },
  Global / concurrentRestrictions += Tags.limit(Tags.Test, 1),
  Global / onLoad := {
    sLog.value.info(
      s"Building Pekko HTTP ${version.value} against Pekko ${PekkoCoreDependency.version} on Scala ${
          (httpCore /
          scalaVersion).value
        }")
    (Global / onLoad).value
  },
  projectInfoVersion := (if (isSnapshot.value) "snapshot" else version.value),
  versionScheme := Some(VersionScheme.SemVerSpec)))

// When this is updated the set of modules in Http.allModules should also be updated
lazy val userProjects: Seq[ProjectReference] = List[ProjectReference](
  parsing,
  httpCore,
  http2Tests,
  http,
  httpCaching,
  httpCors,
  httpTestkit,
  httpTestkitMunit,
  httpMarshallersScala,
  httpMarshallersJava,
  httpSprayJson,
  httpXml,
  httpJackson,
  httpScalafixRules // don't aggregate tests for now as this will break with Scala compiler updates too easily
)
lazy val aggregatedProjects: Seq[ProjectReference] = userProjects ++ List[ProjectReference](
  httpTests,
  docs,
  compatibilityTests,
  httpJmhBench,
  billOfMaterials)
lazy val root = Project(
  id = "pekko-http",
  base = file("."))
  .enablePlugins(UnidocRoot, NoPublish, AggregatePRValidation, NoScala3)
  .disablePlugins(MimaPlugin)
  .settings(
    name := "pekko-http-root",
    // Unidoc doesn't like macro definitions
    unidocProjectExcludes := Seq(parsing, compatibilityTests, docs, httpTests, httpJmhBench, httpScalafix,
      httpScalafixRules, httpScalafixTestInput, httpScalafixTestOutput, httpScalafixTests),
    // Support applying macros in unidoc:
    scalaMacroSupport,
    Compile / headerCreate / unmanagedSources := (baseDirectory.value / "project").**("*.scala").get)
  .aggregate(aggregatedProjects: _*)

val scalaMacroSupport = Seq(
  scalacOptions ++= {
    CrossVersion.partialVersion(scalaVersion.value) match {
      case Some((2, n)) =>
        Seq("-Ymacro-annotations")
      case _ =>
        Seq.empty
    }
  })

lazy val parsing = project("parsing")
  .settings(AutomaticModuleName.settings("pekko.http.parsing"))
  .addPekkoModuleDependency("pekko-actor", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.parsing)
  .settings(scalacOptions ++= Common.onlyOnScala2(Seq("-language:_")).value)
  .settings(scalaMacroSupport)
  .enablePlugins(ScaladocNoVerificationOfDiagrams)
  .enablePlugins(ReproducibleBuildsPlugin)
  .disablePlugins(MimaPlugin)

lazy val httpCore = project("http-core")
  .settings(AutomaticModuleName.settings("pekko.http.core"))
  .settings(AddMetaInfLicenseFiles.httpCoreSettings)
  .dependsOn(parsing /*, httpScalafixRules % ScalafixConfig*/ )
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency(
    "pekko-stream-testkit",
    "test",
    PekkoCoreDependency.default)
  .settings(Dependencies.httpCore)
  .settings(VersionGenerator.versionSettings)
  .settings(scalaMacroSupport)
  .enablePlugins(BootstrapGenjavadoc)
  .enablePlugins(ReproducibleBuildsPlugin)

lazy val http = project("http")
  .settings(AutomaticModuleName.settings("pekko.http"))
  .dependsOn(httpCore)
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.http)
  .settings(
    Compile / scalacOptions ++= Common.onlyOnScala2(Seq("-language:_")).value)
  .settings(scalaMacroSupport)
  .enablePlugins(BootstrapGenjavadoc, BoilerplatePlugin)
  .enablePlugins(ReproducibleBuildsPlugin)

lazy val h2specSuite = "org.apache.pekko.http.impl.engine.http2.H2SpecIntegrationSpec"
lazy val h2specProject = LocalProject("http2-h2spec")
lazy val http2DefinedTests = taskKey[Seq[TestDefinition]]("Discover the HTTP/2 suites")
lazy val h2specPrResults = taskKey[Tests.Output]("Run the existing HTTP/2 conformance suite during PR validation")
lazy val prepareH2spec = taskKey[Unit]("Provision the pinned h2spec binary for the conformance suite")

lazy val http2Tests = project("http2-tests")
  .settings(AutomaticModuleName.settings("pekko.http.http2"))
  .dependsOn(httpCore, httpTestkit % "test", httpCore % "test->test")
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-stream-testkit", "test", PekkoCoreDependency.default)
  .settings(Dependencies.http2Tests)
  .settings(inConfig(Test)(Seq(http2DefinedTests := Defaults.detectTests.value)))
  .settings(
    Test / run / fork := true,
    Test / fork := true,
    Test / run / sbt.Keys.connectInput := true,
    Test / definedTests := (Test / http2DefinedTests).value.filterNot(_.name == h2specSuite),
    ValidatePR / definedTests := (Test / definedTests).value,
    ValidatePR / additionalTasks += h2specPrResults,
    h2specPrResults := Def.taskDyn {
      (ValidatePR / validatePRprojectBuildMode).value match {
        case _: BuildCommentForcedAll => Def.task((h2specProject / Test / executeTests).value)
        case _                        => Def.task((h2specProject / ValidatePR / executeTests).value)
      }
    }.value)
  .enablePlugins(NoPublish) // only contains tests these days
  .disablePlugins(MimaPlugin) // experimental module still

// Not aggregated: ordinary tests and benchmarks have no dependency on the native tool.
lazy val http2H2spec = project("http2-h2spec")
  .dependsOn(http2Tests % "test->compile,test")
  .enablePlugins(NoPublish)
  .disablePlugins(MimaPlugin)
  .settings {
    val h2specDirectory = Def.setting(target.value / "h2spec" / h2specVersion / h2specName)
    val h2specPath = Def.setting(h2specDirectory.value / h2specExe)

    Seq(
      Test / fork := true,
      Test / javaOptions += "-Dh2spec.path=" + h2specPath.value,
      Test / forkOptions := (Test / forkOptions).value.withWorkingDirectory((http2Tests / baseDirectory).value),
      ValidatePR / forkOptions := (Test / forkOptions).value,
      Test / definedTests := {
        val selected = (http2Tests / Test / http2DefinedTests).value.filter(_.name == h2specSuite)
        require(selected.size == 1, s"Expected one compiled suite for $h2specSuite, found ${selected.size}")
        selected
      },
      ValidatePR / definedTests := (Test / definedTests).value,
      ValidatePR / fullClasspath := (Test / fullClasspath).value,
      prepareH2spec := {
        val directory = h2specDirectory.value
        val executable = h2specPath.value
        IO.createDirectory(directory)
        val archive = locateH2specArchive(directory, offline.value, streams.value.log)
        val install = FileFunction.cached(directory / "extract-cache", FilesInfo.hash, FilesInfo.hash) { _ =>
          IO.withTemporaryDirectory { extracted =>
            if (h2specArtifactExtension == "zip") IO.unzip(archive, extracted)
            else Untar.unTarGz(archive, extracted)
            val unpacked = extracted / h2specExe
            require(unpacked.isFile, s"Expected $h2specExe in the h2spec archive")
            val staged = Files.createTempFile(directory.toPath, "h2spec-", "-" + h2specExe)
            try {
              IO.copyFile(unpacked, staged.toFile)
              markH2specExecutable(staged)
              Files.move(staged, executable.toPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally Files.deleteIfExists(staged)
          }
          Set(executable)
        }
        install(Set(archive))
        markH2specExecutable(executable.toPath)
        require(executable.isFile && executable.canExecute, s"h2spec is not executable: $executable")
      },
      Test / executeTests := checkedH2specResults((Test / executeTests).dependsOn(prepareH2spec).value),
      ValidatePR / executeTests := checkedH2specResults((ValidatePR / executeTests).dependsOn(prepareH2spec).value))
  }

def markH2specExecutable(path: Path): Unit =
  for (view <- Option(Files.getFileAttributeView(path, classOf[PosixFileAttributeView]))) {
    val permissions = view.readAttributes.permissions
    if (permissions.add(PosixFilePermission.OWNER_EXECUTE))
      view.setPermissions(permissions)
  }

def checkedH2specResults(results: Tests.Output): Tests.Output = {
  if (results.overall == TestResult.Passed)
    require(results.events.values.exists(_.passedCount > 0), s"The conformance task did not run $h2specSuite")
  results
}

def locateH2specArchive(directory: File, offlineMode: Boolean, log: Logger): File = {
  val asset = h2specAsset.getOrElse(sys.error(s"No pinned h2spec $h2specVersion release archive for $h2specName"))

  def verify(archive: File): File = {
    require(archive.isFile, s"h2spec archive does not exist: $archive")
    val badArchive = s"Discard $archive and use the official h2spec $h2specVersion release archive."
    require(archive.length() == asset.bytes, s"Unexpected h2spec archive length. $badArchive")
    val digest = MessageDigest.getInstance("SHA-256")
    val in = new DigestInputStream(Files.newInputStream(archive.toPath), digest)
    try in.transferTo(OutputStream.nullOutputStream())
    finally in.close()
    val actual = HexFormat.of().formatHex(digest.digest())
    require(actual == asset.sha256, s"h2spec archive SHA-256 mismatch. $badArchive")
    archive
  }

  sys.props.get("pekko.http.h2spec.archive") match {
    case Some(path) => verify(file(path))
    case None       =>
      val cached = directory / s"$h2specName.$h2specArtifactExtension"
      if (cached.exists) verify(cached)
      else {
        require(!offlineMode,
          s"h2spec archive is not cached at $cached; provision it once online or supply the archive")
        val download = Files.createTempFile(directory.toPath, "h2spec-", ".part")
        try {
          log.info(s"Downloading h2spec $h2specVersion from its official release")
          downloadH2specArchive(download, asset.bytes)
          verify(download.toFile)
          Files.move(download, cached.toPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
          cached
        } finally Files.deleteIfExists(download)
      }
  }
}

def downloadH2specArchive(target: Path, expectedBytes: Long): Unit = {
  // The JDK HTTPS connection verifies TLS and only follows redirects with the same scheme.
  val connection = URI.create(h2specUrl).toURL.openConnection().asInstanceOf[HttpsURLConnection]
  connection.setInstanceFollowRedirects(true)
  connection.setConnectTimeout(10000)
  connection.setReadTimeout(30000)
  try {
    val status = connection.getResponseCode
    require(status == 200, s"h2spec release download returned HTTP $status")
    val length = connection.getContentLengthLong
    require(length == -1L || length == expectedBytes, "Unexpected h2spec release archive length")
    val in = connection.getInputStream
    try {
      val out = Files.newOutputStream(target)
      try {
        val buffer = new Array[Byte](8192)
        var remaining = expectedBytes
        while (remaining > 0L) {
          val read = in.read(buffer, 0, math.min(remaining, buffer.length.toLong).toInt)
          require(read > 0, "Incomplete h2spec release archive download")
          out.write(buffer, 0, read)
          remaining -= read
        }
        require(in.read() == -1, "h2spec release archive download exceeds the pinned size")
      } finally out.close()
    } finally in.close()
  } finally connection.disconnect()
}

lazy val httpTestkit = project("http-testkit")
  .settings(AutomaticModuleName.settings("pekko.http.testkit"))
  .dependsOn(http)
  .addPekkoModuleDependency("pekko-stream-testkit", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-testkit", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.httpTestkit)
  .settings(
    // don't ignore Suites which is the default for the junit-interface
    testOptions += Tests.Argument(TestFrameworks.JUnit, "--ignore-runners="),
    Compile / scalacOptions ++= Common.onlyOnScala2(Seq("-language:_")).value,
    Test / run / mainClass := Some("org.apache.pekko.http.javadsl.SimpleServerApp"))
  .enablePlugins(BootstrapGenjavadoc, MultiNodeScalaTest, ScaladocNoVerificationOfDiagrams)
  .enablePlugins(ReproducibleBuildsPlugin)

lazy val httpTestkitMunit = project("http-testkit-munit")
  .settings(AutomaticModuleName.settings("pekko.http.testkit.munit"))
  .dependsOn(http, httpTestkit)
  .addPekkoModuleDependency("pekko-stream-testkit", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-testkit", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.httpTestkitMunit)

lazy val httpTests = project("http-tests")
  .settings(Dependencies.httpTests)
  .dependsOn(httpSprayJson, httpXml, httpJackson,
    httpTestkit % "test", httpCore % "test->test",
    httpScalafixRules % ScalafixConfig)
  .enablePlugins(NoPublish) // don't release tests
  .enablePlugins(MultiNode)
  .disablePlugins(MimaPlugin) // this is only tests
  .settings(headerSettings(MultiJvm))
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-multi-node-testkit", "test", PekkoCoreDependency.default)
  .settings(
    // following is needed by Agrona lib (PekkoHttpServerLatencyMultiNodeSpec)
    // https://github.com/aeron-io/agrona/wiki/Change-Log#200-2024-12-17
    MultiJvm / jvmOptions += "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
    // Fix to reenable scala-steward, see https://gitter.im/scala-steward-org/scala-steward?at=6183bb66d78911028a1b7cd8
    // Putting that jar file with the complicated name into the git tree directly breaks if something in the environment
    // has unicode path names configured wrongly. So, we wrap it into an extra zip file which is extracted before
    // tests are run.
    Test / unmanagedJars += {
      val targetDir = target.value / "extra-libs"
      val targetFile = targetDir / "i have späces.jar"
      if (!targetFile.exists) {
        val zipFile = (Test / sourceDirectory).value / "extra-libs.zip"
        IO.unzip(zipFile, targetDir)
      }
      targetFile
    })

lazy val httpJmhBench = project("http-bench-jmh")
  .dependsOn(http, httpCors, http2Tests % "compile->compile,test")
  .addPekkoModuleDependency("pekko-stream", "", PekkoCoreDependency.default)
  .enablePlugins(JmhPlugin)
  .enablePlugins(NoPublish) // don't release benchs
  .disablePlugins(MimaPlugin)

lazy val httpMarshallersScala = project("http-marshallers-scala")
  .enablePlugins(NoPublish /*, AggregatePRValidation*/ )
  .disablePlugins(MimaPlugin)
  .aggregate(httpSprayJson, httpXml)

lazy val httpXml =
  httpMarshallersScalaSubproject("xml")
    .settings(AutomaticModuleName.settings("pekko.http.marshallers.scalaxml"))
    .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
    .settings(Dependencies.httpXml)

lazy val httpSprayJson =
  httpMarshallersScalaSubproject("spray-json")
    .settings(AutomaticModuleName.settings("pekko.http.marshallers.sprayjson"))
    .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
    .settings(Dependencies.httpSprayJson)

lazy val httpMarshallersJava = project("http-marshallers-java")
  .enablePlugins(NoPublish /*, AggregatePRValidation*/ )
  .disablePlugins(MimaPlugin)
  .aggregate(httpJackson)
  .aggregate(httpJackson3)

lazy val httpJackson =
  httpMarshallersJavaSubproject("jackson")
    .settings(AutomaticModuleName.settings("pekko.http.marshallers.jackson"))
    .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
    .addPekkoModuleDependency("pekko-stream-testkit", "test", PekkoCoreDependency.default)
    .dependsOn(httpTestkit % "test")
    .settings(Dependencies.httpJackson)
    .enablePlugins(ScaladocNoVerificationOfDiagrams)

lazy val httpJackson3 =
  httpMarshallersJavaSubproject("jackson3")
    .settings(AutomaticModuleName.settings("pekko.http.marshallers.jackson3"))
    .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
    .addPekkoModuleDependency("pekko-stream-testkit", "test", PekkoCoreDependency.default)
    .dependsOn(httpTestkit % "test")
    .settings(Dependencies.httpJackson3)
    .enablePlugins(ScaladocNoVerificationOfDiagrams)

lazy val httpCaching = project("http-caching")
  .settings(
    name := "pekko-http-caching")
  .settings(AutomaticModuleName.settings("pekko.http.caching"))
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-stream-testkit", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.httpCaching)
  .dependsOn(http, httpCore, httpTestkit % "test")
  .enablePlugins(BootstrapGenjavadoc)

lazy val httpCors = project("http-cors")
  .settings(
    name := "pekko-http-cors")
  .settings(AutomaticModuleName.settings("pekko.http.cors"))
  .settings(AddMetaInfLicenseFiles.httpCorsSettings)
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-stream-testkit", "provided", PekkoCoreDependency.default)
  .settings(Dependencies.httpCors)
  .dependsOn(http, httpCore, httpTestkit % "test")
  .enablePlugins(BootstrapGenjavadoc)

def project(moduleName: String) =
  Project(id = moduleName, base = file(moduleName)).settings(
    name := s"pekko-$moduleName")

def httpMarshallersScalaSubproject(moduleName: String) =
  Project(
    id = s"http-$moduleName",
    base = file(s"http-marshallers-scala/http-$moduleName"))
    .dependsOn(http)
    .settings(
      name := s"pekko-http-$moduleName")
    .enablePlugins(BootstrapGenjavadoc)
    .enablePlugins(ReproducibleBuildsPlugin)

def httpMarshallersJavaSubproject(moduleName: String) =
  Project(
    id = s"http-$moduleName",
    base = file(s"http-marshallers-java/http-$moduleName"))
    .settings(
      name := s"pekko-http-$moduleName")
    .dependsOn(http)
    .enablePlugins(BootstrapGenjavadoc)
    .enablePlugins(ReproducibleBuildsPlugin)

lazy val httpScalafix = project("http-scalafix")
  .enablePlugins(NoPublish, NoScala3)
  .disablePlugins(MimaPlugin)
  .aggregate(httpScalafixRules, httpScalafixTestInput, httpScalafixTestOutput, httpScalafixTests)

lazy val httpScalafixRules =
  Project(id = "http-scalafix-rules", base = file("http-scalafix/scalafix-rules"))
    .settings(
      name := "pekko-http-scalafix-rules",
      libraryDependencies += Dependencies.Compile.scalafix,
      // scala.meta compiler plugin generates warnings that cannot be suppressed via -Wconf
      scalacOptions --= Seq("-Xfatal-warnings", "-Werror"))
    .enablePlugins(NoScala3)
    .disablePlugins(MimaPlugin) // tooling, no bin compat guaranteed

lazy val httpScalafixTestInput =
  Project(id = "http-scalafix-test-input", base = file("http-scalafix/scalafix-test-input"))
    // Put the license header before the Scalafix rule comment in each input fixture.
    // These are exact input/output fixtures for migration rules, not production imports.
    .settings(Compile / scalafix / unmanagedSources := Seq.empty)
    .dependsOn(http)
    .addPekkoModuleDependency("pekko-stream", "", PekkoCoreDependency.default)
    .enablePlugins(NoPublish, NoScala3)
    .disablePlugins(MimaPlugin)
    .settings(
      addCompilerPlugin(scalafixSemanticdb),
      scalacOptions ++= List(
        "-Yrangepos",
        "-P:semanticdb:synthetics:on"),
      scalacOptions := scalacOptions.value.filterNot(Set("-deprecation", "-Xlint").contains(_)) // we expect deprecated stuff in there
    )

lazy val httpScalafixTestOutput =
  Project(id = "http-scalafix-test-output", base = file("http-scalafix/scalafix-test-output"))
    // These are exact input/output fixtures for migration rules, not production imports.
    .settings(Compile / scalafix / unmanagedSources := Seq.empty)
    .dependsOn(http)
    .addPekkoModuleDependency("pekko-stream", "", PekkoCoreDependency.default)
    .enablePlugins(NoPublish, NoScala3)
    .disablePlugins(MimaPlugin)

lazy val httpScalafixTests =
  Project(id = "http-scalafix-tests", base = file("http-scalafix/scalafix-tests"))
    .enablePlugins(NoPublish, NoScala3)
    .disablePlugins(MimaPlugin)
    .settings(
      name := "pekko-http-scalafix-tests",
      publish / skip := true,
      libraryDependencies += ("ch.epfl.scala" % "scalafix-testkit" % Dependencies.scalafixVersion % Test).cross(
        CrossVersion.full),
      Compile / compile :=
        (Compile / compile).dependsOn(httpScalafixTestInput / Compile / compile).value,
      scalafixTestkitOutputSourceDirectories :=
        (httpScalafixTestOutput / Compile / sourceDirectories).value,
      scalafixTestkitInputSourceDirectories :=
        (httpScalafixTestInput / Compile / sourceDirectories).value,
      scalafixTestkitInputClasspath :=
        (httpScalafixTestInput / Compile / fullClasspath).value)
    .dependsOn(httpScalafixRules)
    .enablePlugins(ScalafixTestkitPlugin)

lazy val docs = project("docs")
  .enablePlugins(ParadoxPlugin, PekkoParadoxPlugin, NoPublish)
  .disablePlugins(MimaPlugin, ScalafixPlugin)
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-actor-typed", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-multi-node-testkit", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-stream-testkit", "provided", PekkoCoreDependency.default)
  .addPekkoModuleDependency("pekko-actor-testkit-typed", "provided", PekkoCoreDependency.default)
  .dependsOn(
    httpCore, http, httpXml, http2Tests, httpMarshallersJava, httpMarshallersScala, httpCaching, httpCors,
    httpTests % "compile;test->test", httpTestkit % "compile;test->test")
  .settings(Dependencies.docs)
  .settings(
    name := "pekko-http-docs",
    scalacOptions ++= (
      if (scalaVersion.value.startsWith("3")) Seq(
        "-Wconf:msg=The outer reference in this type test cannot be checked at run time:s")
      else Seq(
        // Make sure we don't accidentally keep documenting deprecated calls
        "-Xfatal-warnings",
        "-Wconf:msg=The outer reference in this type test cannot be checked at run time:s",
        // In docs adding an unused variable can be helpful, for example
        // to show its type
        "-Xlint:-unused")
    ),
    scalacOptions --= Seq(
      // Code after ??? can be considered 'dead',  but still useful for docs
      "-Ywarn-dead-code"),
    paradoxParsingTimeout := {
      import scala.concurrent.duration._
      10.seconds
    },
    paradoxGroups := Map("Language" -> Seq("Scala", "Java")),
    Compile / paradoxProperties ++= Map(
      "project.name" -> "Apache Pekko HTTP",
      "canonical.base_url" -> "https://pekko.apache.org/docs/pekko-http/current",
      "pekko.version" -> PekkoCoreDependency.version,
      "jackson.xml.version" -> Dependencies.jacksonXmlVersion,
      "scalafix.version" -> _root_.scalafix.sbt.BuildInfo.scalafixVersion, // grab from scalafix plugin directly
      "extref.pekko-docs.base_url" -> s"https://pekko.apache.org/docs/pekko/${PekkoCoreDependency.default.link}/%s",
      "javadoc.java.base_url" -> "https://docs.oracle.com/en/java/javase/11/docs/api/java.base/",
      "javadoc.java.link_style" -> "direct",
      "javadoc.org.apache.pekko.base_url" -> s"https://pekko.apache.org/japi/pekko/${PekkoCoreDependency.default.link}",
      "javadoc.org.apache.pekko.link_style" -> "direct",
      "scaladoc.org.apache.pekko.base_url" -> s"https://pekko.apache.org/api/pekko/${PekkoCoreDependency.default.link}",
      "scaladoc.org.apache.pekko.link_style" -> "direct",
      "javadoc.org.apache.pekko.http.base_url" ->
      s"https://pekko.apache.org/japi/pekko-http/${projectInfoVersion.value}",
      "scaladoc.org.apache.pekko.http.base_url" ->
      s"https://pekko.apache.org/api/pekko-http/${projectInfoVersion.value}",
      "github.base_url" -> GitHub.url(version.value, isSnapshot.value)),
    apidocRootPackage := "org.apache.pekko",
    ValidatePR / additionalTasks += Compile / paradox)
  .settings(ParadoxSupport.paradoxWithCustomDirectives)

lazy val compatibilityTests = Project("http-compatibility-tests", file("http-compatibility-tests"))
  .enablePlugins(NoPublish)
  .disablePlugins(MimaPlugin)
  .addPekkoModuleDependency("pekko-stream", "provided", PekkoCoreDependency.default)
  .settings(
    libraryDependencies ++= Seq(
      "org.apache.pekko" %% "pekko-http" % "1.0.0" % "provided"
    ),
    (Test / dependencyClasspath) := {
      // HACK: We'd like to use `dependsOn(http % "test->compile")` to upgrade the explicit dependency above to the
      //       current version but that fails. So, this is a manual `dependsOn` which works as expected.
      (Test / dependencyClasspath).value.filterNot(_.data.getName contains "pekko") ++
      (httpTests / Test / fullClasspath).value
    }
  )

lazy val billOfMaterials = Project("bill-of-materials", file("bill-of-materials"))
  .enablePlugins(BillOfMaterialsPlugin)
  .disablePlugins(MimaPlugin)
  .settings(
    name := "pekko-http-bom",
    bomIncludeProjects := userProjects)

def hasCommitsAfterTag(description: Option[GitDescribeOutput]): Boolean = description.get.commitSuffix.distance > 0
