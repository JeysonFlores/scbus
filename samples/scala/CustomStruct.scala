package scbus.example

import scbus.{
  ChangePolicy,
  Codec,
  DBusInterface,
  DBusInterfaceName,
  DBusMethod,
  DBusProperty,
  PropertyAccess
}

final case class NestedStruct(
    nfield1: Map[String, Int],
    nfield2: Vector[Double]
) derives Codec

final case class MyStruct(
    field1: Int,
    field2: String,
    field3: Boolean,
    field4: Long,
    field5: NestedStruct
) derives Codec

@DBusInterfaceName("org.example.CustomStruct")
trait CustomStruct extends DBusInterface:
  @DBusProperty(
    access = PropertyAccess.ReadOnly,
    emitsChanged = ChangePolicy.Silent
  )
  def myStructProperty: MyStruct

  @DBusMethod
  def newMyStruct(struct: MyStruct): Unit

  final val myStructChanged =
    this.DBusSignal[Tuple1[MyStruct]](args = Array("struct"))

final class CustomStructServer extends CustomStruct:
  private var _myStructProperty: MyStruct =
    MyStruct(0, "", false, 0L, NestedStruct(Map.empty, Vector.empty))

  def myStructProperty: MyStruct = this.synchronized { this._myStructProperty }

  def newMyStruct(struct: MyStruct): Unit =
    this.synchronized {
      this._myStructProperty = struct
      this.myStructChanged.emit(struct)
    }
