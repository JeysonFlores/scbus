scalaVersion := "3.2.0"

name := "scbus"

enablePlugins(ScalaNativePlugin)

libraryDependencies += "dev.zio" %%% "zio" % "2.0.1"

// This is needed for the linking step
libraryDependencies += "io.github.cquiroz" %%% "scala-java-time" % "2.4.0"

// Prevent IDE issues with native compilation
nativeConfig ~= { _.withMode(scalanative.build.Mode.debug) }
