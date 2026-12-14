<h1 align="center">scbus</h1>
<h4 align="center">DBus wrapper implementation library for Scala Native</h4>

<p align="center">
  <a href="https://jeysonflores.github.io/scbus/"><span>API Reference</span></a>
</p>

<p align="center">
  <a href="https://github.com/JeysonFlores/scbus/blob/master/LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-green.svg?style=for-the-badge">
  </a>
  <a href="https://github.com/JeysonFlores/scbus/releases">
    <img src="https://img.shields.io/github/v/release/JeysonFlores/scbus?style=for-the-badge">
  </a>
</p>

### Installation

#### Requeriments

- `libglib2.0-dev`
- `pkg-config`

Since this is a Scala Native-only library, you should have the plugin added in `project/plugins.sbt`:

```scala
addSbtPlugin("org.scala-native" % "sbt-scala-native" % "0.5.8") /*Replace 0.5.8 with your latest stable Scala Native version */
```

ZIO and scala-java-time are also needed as dependencies.`build.sbt`:

```scala
import scala.sys.process._

scalaVersion := "3.3.6" /* or your latest Scala version supported by Scala Native */
enablePlugins(ScalaNativePlugin)

val scbusVersion = "1.0.1" /* Check the repo for the latest release */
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

## Memory concerns & performance

### ZIO handler diagnostics

ZIO root registration causes huge memory usage during the execution of D-Bus methods and property handlers. In a production D-Bus daemon this ZIO feature is not necessary since active debugging is not something a user would do, because of this the default behaviour of this library is to skip the root registration. However, during app development and testing, being able to perform ZIO's `Fiber.dumpAll` might be useful. In order to activate this feature, you must pass the `allowZIODebug` flag to the `DBusApplication.scoped` invocation.

```scala
import scbus.DBusApplication

val application = DBusApplication.scoped(allowZIODebug = true)
```

The setting applies to all session and system connections opened by that application. Other applications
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

```scala
enum ConnectionType:
  case HTTP, Bluetooth, USB

@DBusInterfaceName("com.mycompany.myservice.example")
trait Foo extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def connectionType: ConnectionType
```

### Case classes as DBus structs

```scala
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

```scala
final case class Task(title: String, body: String, deadline: UInt32) derives Codec /* dedaline as a Unix timestamp */

@DBusInterfaceName("com.mycompany.myservice.todo")
trait TodoService extends DBusInterface:
  @DBusMethod
  def getCompletedTasks(): Map[String, Vector[Task]] /* DBus signature: a{sa(ssu)} */

  @DBusMethod
  def getCompletedTasksPerUser(user: String): Vector[Task] /* DBus signature: a(ssu) */
```
### Multiple DBus method return values

This library treats multiple return types and tuples differently. Tuples are encoded / decoded as custom structs. For example a tuple of `[String, Boolean]` is represented with the DBus signature `(sb)`.  If you need to represent an actual tuple in an interface that returns multiple values you need to use the `DBusResults` type.

```scala
@DBusInterfaceName("com.example.service")
trait Foo extends DBusInterface:
  @DBusMethod(args = Array("name", "battery_percentage"))
  def getCurrentHeadphones(): DBusResults[(String, Int)] /* DBus signature: si */

final class FooServer extends Foo:
  def getCurrentHeadphones(): DBusResults[(String, Int)] =
    DBusResults(("JBL 800TB", 85))

def printHeadphones(bus: Connection, address: ObjectAddress): Unit =
  val proxy = bus.buildProxy[Foo](address)()
  try
    val (deviceName, batteryLevel) = proxy.getDevice().values
    println(s"$deviceName: $batteryLevel%")
  finally proxy.close()
```

### Service availability monitoring

You can also use a client connection to watch for specific bus names aquisition / release events.

```scala
def watchService(bus: Connection): Registration =
  val name = WellKnownName.literal("another.service.bus")
  bus.watchName(name) {
    case NameEvent.Appeared(owner) =>
      println(s"Bus name aquired at ${owner.value}")
    case NameEvent.Vanished =>
      println("Bus name released")
  }
```

### onDisconnected callback

You can also add a callback on the client when the bus is disconnected.

```scala
def watchConnection(bus: Connection): Registration =
  bus.onDisconnected {
    case DisconnectReason.LocalClose =>
      println("DBus connection closed locally")
    case DisconnectReason.ConnectionLost =>
      println("DBus connection lost")
  }
```

## Platform support

### Linux

If your OS has a D-Bus implementation compatible with GLib's library, this library should work as well since uses GLib under the hood.

### OSX

This library was originally drafted in a M1 machine, so although D-Bus is not an IPC protocol designed for OSX you can still use this library when installing the following brew packages:

- `dbus`
- `glib`
- `glib-networking`
- `gobject-instrospection`
- `pkgconf`

---

It's important to note that the performance and memory usage of applications built using this library differ between Linux and OSX. Of course, this library is optimized specifically for Linux.
