<h1 align="center">scbus</h1>
<h4 align="center">DBus wrapper implementation library for Scala Native</h4>

<p align="center">
  <a href="https://jeysonflores.github.io/scbus/"><span>API Reference</span></a>
</p>

<p align="center">
  <a href="https://github.com/energy-nim/units/blob/master/LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-green.svg?style=for-the-badge">
  </a>
  <a href="https://github.com/energy-nim/units/releases">
    <img src="https://img.shields.io/badge/Release-%201.0.0-green.svg?style=for-the-badge">
  </a>
</p>


### Installation

TBD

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