package scbus.example

import scbus.*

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
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def MyStructProperty: MyStruct

  @DBusMethod
  def NewMyStruct(struct: MyStruct): Unit

  final val MyStructChanged =
    DBusSignal[Tuple1[MyStruct]](args = Array("struct"))

final class CustomStructServer extends CustomStruct:
  private var myStruct: MyStruct =
    MyStruct(0, "", false, 0L, NestedStruct(Map.empty, Vector.empty))

  def MyStructProperty: MyStruct = synchronized { myStruct }

  def NewMyStruct(struct: MyStruct): Unit =
    synchronized {
      myStruct = struct
      MyStructChanged.emit(struct)
    }
