<h1 align="center">scbus</h1>
<h4 align="center">DBus wrapper implementation library for Scala Native</h4>

<p align="center">
  <a href="https://jeysonflores.github.io/scbus/"><span>API Reference</span></a>
</p>

<p align="center">
  <a href="https://github.com/energy-nim/units/blob/master/LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-green.svg?style=for-the-badge">
  </a>
  <a href="https://github.com/JeysonFlores/scbus/releases">
    <img src="https://img.shields.io/github/v/release/JeysonFlores/scbus?style=for-the-badge">
  </a>
</p>


### Installation

Choose a published version from [GitHub Releases](https://github.com/JeysonFlores/scbus/releases). The example uses tag `v1.0.0`. Set `scbusVersion` without the leading `v`. The `native0.5_3` JAR targets Scala Native 0.5 and Scala 3.

On Ubuntu, install the native build dependencies with `sudo apt-get install clang libglib2.0-dev pkg-config`. The example uses JDK 21.

Add the Scala Native plugin in `project/plugins.sbt`.

```scala
addSbtPlugin("org.scala-native" % "sbt-scala-native" % "0.5.8")
```

In `build.sbt`, declare ZIO and scala-java-time explicitly because the direct JAR URL provides no transitive dependency metadata.

```scala
import scala.sys.process._

scalaVersion := "3.3.6"
enablePlugins(ScalaNativePlugin)

val scbusVersion = "1.0.0"
val release = s"https://github.com/JeysonFlores/scbus/releases/download/v$scbusVersion"

libraryDependencies ++= Seq(
  ("io.github.jeysonflores" %%% "scbus" % scbusVersion)
    .from(s"$release/scbus_native0.5_3-$scbusVersion.jar"),
  "dev.zio" %%% "zio" % "2.1.21",
  "io.github.cquiroz" %%% "scala-java-time" % "2.6.0"
)

nativeConfig ~= { config =>
  val compileFlags = Process(Seq("pkg-config", "--cflags", "gio-2.0")).!!.trim
  val linkFlags = Process(Seq("pkg-config", "--libs", "gio-2.0")).!!.trim
  config
    .withCompileOptions(config.compileOptions ++ compileFlags.split("\\s+"))
    .withLinkingOptions(config.linkingOptions ++ linkFlags.split("\\s+"))
}
```

### Publishing a release

Push a new tag in the form `vMAJOR.MINOR.PATCH` on the commit to release. For example, use `git tag v1.0.0` followed by `git push origin v1.0.0`. The Release workflow uses the tag version for packaging, runs the complex types suite, and attaches the library JAR, sources JAR, and `SHA256SUMS` to a GitHub Release. Use a new version for each release.

## ZIO handler diagnostics

By default, scbus skips ZIO root registration for incoming D-Bus method and
property handlers to reduce memory growth under load. To include active handlers
in `Fiber.roots` and `Fiber.dumpAll` when your ZIO runtime tracks roots, enable
diagnostics when creating the application.

```scala
import scbus.DBusApplication

val application = DBusApplication.scoped(allowZIODebug = true)
```

`DBusApplication.scoped` keeps the default (`false`). The setting applies to
all session and system connections opened by that application. Other applications
and daemon fibers started by handlers retain their own ZIO tracking settings.
If you extend `DBusApp`, use `override protected def allowZIODebug: Boolean = true`.

## Features & Examples
### Interface definition based on Traits
```scala
@DBusInterfaceName("com.mycompany.myservice.myiface")
trait MyServiceIface extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def isBluetoothEnabled: Boolean

  @DBusMethod
  def ConnectToDevice(bluetoothAddr: String): Unit

  final val DeviceConnected = DBusSignal[(String, String)](args = Array("address", "device_name"))
``` 
### Scala enums

Use `derives Codec` for enums in method arguments, return values, signals, and structs. DBus properties also support simple enums without an explicit codec.

```scala
enum Transport derives Codec:
  case HTTPServer, Bluetooth, USB

final case class Request(mode: Transport) derives Codec

@DBusInterfaceName("com.mycompany.myservice.transport")
trait TransportService extends DBusInterface:
  @DBusMethod
  def connect(mode: Transport): Transport

  final val changed = DBusSignal[Tuple1[Transport]](args = Array("mode"))
```

The wire type is a DBus string (`s`). Values must match the generated snake_case names exactly (`http_server`, `bluetooth`, or `usb`). Derivation rejects parameterized enums, cases with payloads, and duplicate wire names at compile time.

An unknown value in a method argument returns `org.freedesktop.DBus.Error.InvalidArgs` before the handler runs. A malformed signal is logged and skipped. Decoding an unknown value in a reply or with `Variant.as` raises a `DBusException` with `DBusError.Decoding`.

### Scala enums as DBus properties
``` scala
enum ConnectionType:
  case HTTP, Bluetooth, USB

@DBusInterfaceName("com.mycompany.myservice.example")
trait Foo extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def connectionType: ConnectionType
``` 

### Case classes as DBus structs
``` scala
final case class Point(x: Int, y: Int) derives Codec /* DBus signature: (ii) */
final case class Point3D(x: Int, y: Int, z: Int) derives Codec /* DBus signature:  (iii) */

@DBusInterfaceName("com.mycompany.myservice.drawservice")
trait DrawService extends DBusInterface:
  @DBusMethod
  def draw2DPoint(point: Point): Unit

  @DBusMethod
  def draw3DPoint(point: Point3D): Unit
``` 

### DBus array and dicts mapped to Scala Map & Vector types
``` scala
final case class Task(title: String, body: String, deadline: UInt32) derives Codec /* dedaline as a Unix timestamp */

@DBusInterfaceName("com.mycompany.myservice.todo")
trait TodoService extends DBusInterface:
  @DBusMethod
  def getCompletedTasks(): Map[String, Vector[Task]] /* DBus signature: a{sa(ssu)} */

  @DBusMethod
  def getCompletedTasksPerUser(user: String): Vector[Task] /* DBus signature: a(ssu) */
``` 