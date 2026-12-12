package scbus.example

import scbus.*

enum MyCustomEnum:
  case Foo, Bar, Baz

@DBusInterfaceName("org.example.EnumProperties")
trait EnumProperties extends DBusInterface:
  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def myEnumProperty: MyCustomEnum

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def myEnumProperty_=(mode: MyCustomEnum): Unit

final class EnumPropertiesServer extends EnumProperties:
  private var _myEnumProperty: MyCustomEnum = MyCustomEnum.Foo

  def myEnumProperty: MyCustomEnum = _myEnumProperty

  def myEnumProperty_=(mode: MyCustomEnum): Unit =
    _myEnumProperty = mode
