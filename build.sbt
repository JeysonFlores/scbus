import scala.sys.process.Process

scalaVersion := "3.3.6"

name := "scbus"
organization := "io.github.jeysonflores"
version := "1.0.1"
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
ApiDoc / dependencyClasspath := (Compile / dependencyClasspath).value
ApiDoc / doc / scalacOptions := Seq("-project", name.value)
ApiDoc / doc / target := baseDirectory.value / "docs"
Compile / doc := (ApiDoc / doc).value

libraryDependencies += "dev.zio" %%% "zio" % "2.1.21"
libraryDependencies += "io.github.cquiroz" %%% "scala-java-time" % "2.6.0"

nativeConfig ~= { config =>
  val compileFlags = Process(Seq("pkg-config", "--cflags", "gio-2.0")).!!.trim
  val linkFlags = Process(Seq("pkg-config", "--libs", "gio-2.0")).!!.trim
  config
    .withCompileOptions(config.compileOptions ++ compileFlags.split("\\s+"))
    .withLinkingOptions(config.linkingOptions ++ linkFlags.split("\\s+"))
}
