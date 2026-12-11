import scala.sys.process._

scalaVersion := "3.3.6"

name := "scbus"

enablePlugins(ScalaNativePlugin)

Compile / unmanagedSourceDirectories += baseDirectory.value / "samples" / "scala"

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
