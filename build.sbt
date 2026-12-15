import scala.sys.process.Process

scalaVersion := "3.3.6"

name := (if (busBackend == "glib") "scbus" else "scbus-sdbus")
organization := "io.github.jeysonflores"
version := "1.1.0-SNAPSHOT"
description := "A typed D-Bus library for Scala Native"
homepage := Some(url("https://github.com/JeysonFlores/scbus"))
licenses := Seq("MIT" -> url("https://opensource.org/license/mit"))
scmInfo := Some(
  ScmInfo(
    url("https://github.com/JeysonFlores/scbus"),
    "scm:git:https://github.com/JeysonFlores/scbus.git",
    Some("scm:git:ssh://git@github.com/JeysonFlores/scbus.git")
  )
)
developers := List(
  Developer(
    "jeysonflores",
    "Jeyson Flores",
    "",
    url("https://github.com/JeysonFlores")
  )
)

publishMavenStyle := true
pomIncludeRepository := (_ => false)
ThisBuild / publishTo := localStaging.value

enablePlugins(ScalaNativePlugin)

Compile / unmanagedSourceDirectories += baseDirectory.value / "samples" / "scala"

Compile / packageBin / mappings ~= (_.filterNot(
  _._2.startsWith("scbus/example/")
))
Compile / packageBin / mappings += ((baseDirectory.value / "LICENSE") -> "META-INF/LICENSE")
Compile / packageSrc / mappings := {
  val sampleDirectory = baseDirectory.value.toPath.resolve("samples")
  (Compile / packageSrc / mappings).value
    .filterNot(_._1.toPath.startsWith(sampleDirectory))
}
Compile / packageSrc / mappings += ((baseDirectory.value / "LICENSE") -> "META-INF/LICENSE")

lazy val ApiDoc = config("apiDoc").extend(Compile).hide

ivyConfigurations += ApiDoc

inConfig(ApiDoc)(Defaults.compileSettings)

ApiDoc / sourceDirectory := (Compile / sourceDirectory).value
ApiDoc / unmanagedSources := (Compile / unmanagedSources).value.filterNot(
  _.toPath.startsWith(baseDirectory.value.toPath.resolve("samples"))
)
ApiDoc / dependencyClasspath := (Compile / dependencyClasspath).value
ApiDoc / doc / scalacOptions := Seq("-project", name.value)
ApiDoc / doc / target := baseDirectory.value / "docs"
Compile / doc := (ApiDoc / doc).value

libraryDependencies += "dev.zio" %%% "zio" % "2.1.21"
libraryDependencies += "io.github.cquiroz" %%% "scala-java-time" % "2.6.0"

lazy val busBackend = sys.props.getOrElse("scbus.backend", "glib") match {
  case "glib" => "glib"
  case "sdbus" =>
    require(sys.props("os.name") == "Linux", "sd-bus requires Linux")
    "libsystemd"
  case other =>
    sys.error(s"Unknown scbus.backend '$other'. Choose glib or sdbus.")
}

// Both implementations define scbus.Codec and its companion. Select the
// same backend for compilation, docs, tests and packaged native resources.
lazy val inactiveBackend = if (busBackend == "glib") "libsystemd" else "glib"
def selectedFiles(files: Seq[File]): Seq[File] =
  files.filterNot { file =>
    val parent = file.getParentFile
    parent.getName == inactiveBackend &&
    Set("scala-native", "backends").contains(parent.getParentFile.getName)
  }

// Zinc does not remove every .nir when swapping identically named classes.
Compile / classDirectory := crossTarget.value / s"classes-$busBackend"
Test / classDirectory := crossTarget.value / s"test-classes-$busBackend"

Compile / unmanagedSources ~= selectedFiles
Test / unmanagedSources ~= selectedFiles
Compile / unmanagedResources ~= selectedFiles

nativeConfig ~= { config =>
  val sdBus = busBackend == "libsystemd"
  val packages = if (sdBus) Seq("libsystemd") else Seq("gio-2.0")
  def flags(option: String) =
    Process(Seq("pkg-config", option) ++ packages).!!.trim
      .split("\\s+")
      .filter(_.nonEmpty)
  config
    .withCompileOptions(config.compileOptions ++ flags("--cflags"))
    .withLinkingOptions(config.linkingOptions ++ flags("--libs"))
}
