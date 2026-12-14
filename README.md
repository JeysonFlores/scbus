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

### Overview
With this library you can build D-Bus services and clients using Scala Native. The overall purpose of this project (and the reason I decided to create it) is to use Scala's interesting type system to declare DBus interfaces, providing a really cool framework-like abstraction.

You can choose between two backends: `glib` & `libsystemd` (`sd-bus`). GLib was the original implementation, the systemd backend was added later since I was looking for ways to improve the performance of this library.

#### libsytemd
This backend has an overall better performance in both memory and CPU usage. The `Codec` layer can have slightly higher overhead than GLib's, specially for high-complex data structures (nested structs with Enums, Maps, Tuples, Arrays). Also note that this backend will only work on those Linux distros that ship with Systemd (unlike Void, Alpine or Gentoo).

I strongly suggest to use this backend as the default one if you're building an application for a specific platform that uses systemd and your application does not transport highly complex and nested data between servers and clients (if you're building D-Bus services you probably know that's not a good practice)

#### GLib backend
This backend works for non-systemd distros as well as for OSX and Windows. Although the performance is slightly worse than the one in the libsystemd backend (consumes ~20% more of memory and ~30% more CPU), the overall throughput is almost identical. If the concern of your application is platform support, this tradeoff would be negligible. 
### Installation

The [development builds](SD-BUS_BACKEND_SUPPORT.md#local-maven-packages) provide two mutually exclusive Maven modules. Choose `scbus` for GDBus or `scbus-sdbus` for Linux sd-bus. Both expose `import scbus.*` and `derives Codec`. The [standalone consumer](tests/consumer/build.sbt) shows how to select the dependency with an sbt flag.

#### Requirements for the 1.0.1 release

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
Scala Native is a work-in-progress project. It still has its challenges to overcome regarding performance and memory usage. That's why I tried to implement as many optimizations as I could, and hopefully will continue doing in future versions of the library.
However, if you're trying to build a hyper-performant D-Bus application that can run on embedded systems and low-budget/old PCs, my suggestion is to use something else. 

### ZIO handler diagnostics

ZIO root registration causes huge memory usage during the execution of D-Bus methods and property handlers. In a production D-Bus daemon this ZIO feature is not necessary since active debugging is not something a user would do, because of this the default behaviour of this library is to skip the root registration. However, during app development and testing, being able to perform ZIO's `Fiber.dumpAll` might be useful. In order to activate this feature, you must pass the `allowZIODebug` flag to the `DBusApplication.scoped` invocation.

```scala
import scbus.DBusApplication

val application = DBusApplication.scoped(allowZIODebug = true)
```

The setting applies to all session and system connections opened by that application. Other applications
and daemon fibers started by handlers retain their own ZIO tracking settings.
If you extend `DBusApp`, use `override protected def allowZIODebug: Boolean = true`.

However, I strongly suggest to keep this flag in `false` in the release version of an application.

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
### `case class` as DBus struct
You can use case classes to define custom DBus structs using `derives Codec`, you can also nest them as long as the type is either a DBus primitive, or another `Codec` derived case class.
``` scala
final case class Point(x: Int, y: Int) derives Codec /* DBus signature: (ii) */
final case class Point3D(x: Int, y: Int, z: Int) derives Codec /* DBus signature:  (iii) */
final case class Raster(point2d: Point, point3d: Point3D) derives Codec /* DBus signature: ((ii)(iii)) */

@DBusInterfaceName("com.mycompany.myservice.drawservice")
trait DrawService extends DBusInterface:
  @DBusMethod
  def draw2DPoint(point: Point): Unit

  @DBusMethod
  def draw3DPoint(point: Point3D): Unit

  @DBusMethod
  def rasterize(raster: Raster): Unit
``` 
### Scala Enums
Native Scala enums are supported in two ways, as long as they're simple enums. They're parsed / loaded as strings (DBus signature `s`) and their value is the name itself in snake_case.
#### as DBus properties
``` scala
enum ConnectionType: /* The enum doesn't need to derive anything */
  case HTTP, Bluetooth, USB

@DBusInterfaceName("com.mycompany.myservice.example")
trait Foo extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def connectionType: ConnectionType
```

#### with Custom structs

In order to use an Enum in a custom DBus struct, the Enum needs to use `derives Codec`:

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

Derivation rejects parameterized enums, cases with payloads, and duplicated names at compile time.

  final val changed = DBusSignal[Tuple1[Transport]](args = Array("mode"))
```
Derivation rejects parameterized enums, cases with payloads, and duplicated names at compile time.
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

### Client & Server

Once an interface is defined as a Trait, its declaration can be used to define a client or server.

```scala
@DBusInterfaceName("com.example.Foo")
trait Foo extends DBusInterface:
  @DBusProperty(access = PropertyAccess.ReadWrite, emitsChanged = ChangePolicy.Value)
  def counter: Int

  @DBusMethod
  def sendMsg(msg: String): Unit

  final val msgReceived = DBusSignal[Tuple1[String]](args = Array("msg"))
```

#### Server

For the server you need to create a class that implements the trait and override the methods, as well as define the getter/setter behaviour of your properties.

```scala
final class FooService extends Foo:
  private var _counter = 0

  def counter: Int = synchronized { _counter }

  def sendMsg(msg: String): Unit =
    println(msg)
    this.msgReceived.emit(msg) /* emit signal to clients */
```

Finally, you just need to create a class for your application that extends `DBusApp`, and in the `start` method override, open the session and register the interface with the server behaviour.

```scala
object MyFooApplication extends DBusApp:
  def start(app: DBusApplication): Unit =
    val bus = app.openSession()
    bus.`export`[Foo](ObjectPath.literal("/com/example/foo"), new FooService)
    bus.claimName(WellKnownName.literal("com.example.Foo"))
    println("Foo server ready")
```

#### Client

```scala
object MyFooClientApplication extends ZIOAppDefault:
  def run = ZIO.scoped {
    DBusApplication.scoped.flatMap { app =>
      ZIO.attemptBlocking {
        val bus = app.openSession()
        val address = ObjectAddress(Foo.name, Foo.path)
        val proxy = bus.buildProxy[Foo](address) { on =>
          on.msgReceived { msg =>
            println(msg)
          }
        }
        try
          proxy.sendMsg("hello world!")
          println(proxy.counter)
        finally proxy.close()
      }
    }
  }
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

The development branch also offers an experimental [sd-bus transport](SD-BUS_BACKEND_SUPPORT.md#backend-selection). Install `libsystemd-dev` and `pkg-config` and build this checkout with `sbt -Dscbus.backend=sdbus nativeLink`. GDBus remains the default and requires no libsystemd development files.

The default backend uses GLib under the hood, this means that even if you're using a non-systemd distro like Void or Alpine, this library will still work.

### OSX

This library was originally drafted in a M1 machine, so although D-Bus is not an IPC protocol designed for OSX you can still use this library due to GLib's multiplatform compatibility layer when installing the following brew packages:

- `dbus`
- `glib`
- `glib-networking`
- `gobject-instrospection`
- `pkgconf`

---

It's important to note that the performance and memory usage of applications built using this library differ between Linux and OSX. Of course, this library is optimized specifically for Linux.
