package scbus.example

import scbus.{
  ChangePolicy,
  DBusInterface,
  DBusInterfaceName,
  DBusProperty,
  PropertyAccess
}

enum MyCustomEnum:
  case Foo, Bar, Baz

@DBusInterfaceName("org.example.EnumProperties")
trait EnumProperties extends DBusInterface:
  @DBusProperty(
    access = PropertyAccess.ReadWrite,
    emitsChanged = ChangePolicy.Silent
  )
  def myEnumProperty: MyCustomEnum

  @DBusProperty(
    access = PropertyAccess.ReadWrite,
    emitsChanged = ChangePolicy.Silent
  )
  def myEnumProperty_=(mode: MyCustomEnum): Unit

final class EnumPropertiesServer extends EnumProperties:
  private var _myEnumProperty: MyCustomEnum = MyCustomEnum.Foo

  def myEnumProperty: MyCustomEnum = this._myEnumProperty

  def myEnumProperty_=(mode: MyCustomEnum): Unit =
    this._myEnumProperty = mode
