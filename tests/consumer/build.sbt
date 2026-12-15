import scala.sys.process.Process

scalaVersion := "3.3.6"
enablePlugins(ScalaNativePlugin)
name := "codec-consumer"

lazy val backend = sys.props.getOrElse("scbus.backend", "glib") match {
  case "glib"  => ("scbus", "gio-2.0")
  case "sdbus" => ("scbus-sdbus", "libsystemd")
  case other   => sys.error(s"Invalid backend: $other")
}
resolvers += Resolver.mavenLocal
libraryDependencies += "io.github.jeysonflores" %%% backend._1 % sys.props
  .getOrElse("scbus.version", "1.1.0-SNAPSHOT")

nativeConfig ~= { config =>
  def flags(option: String) =
    Process(Seq("pkg-config", option, backend._2)).!!.trim
      .split("\\s+")
      .filter(_.nonEmpty)
  config
    .withCompileOptions(config.compileOptions ++ flags("--cflags"))
    .withLinkingOptions(config.linkingOptions ++ flags("--libs"))
}
