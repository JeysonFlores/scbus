package scbus.example

import scbus.*

enum MyCustomEnum:
  case Foo, Bar, Baz

@DBusInterfaceName("org.example.EnumProperties")
trait EnumProperties extends DBusInterface:
  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def MyEnumProperty: MyCustomEnum

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def MyEnumProperty_=(mode: MyCustomEnum): Unit

final class EnumPropertiesServer extends EnumProperties:
  private var myEnumProperty: MyCustomEnum = MyCustomEnum.Foo

  def MyEnumProperty: MyCustomEnum = myEnumProperty

  def MyEnumProperty_=(mode: MyCustomEnum): Unit =
    myEnumProperty = mode
