package scbus

import scala.scalanative.unsafe.{
  CDouble,
  CInt,
  CLongLong,
  CShort,
  CSize,
  CString,
  CUnsignedChar,
  CUnsignedInt,
  CUnsignedLongLong,
  CUnsignedShort,
  Ptr,
  Zone,
  extern,
  fromCString,
  stackalloc,
  toCString
}
import scala.scalanative.unsigned.UnsignedRichInt

@extern
private[scbus] object Native:
  def g_unix_fd_list_new(): Handle = extern
  def g_unix_fd_list_append(list: Handle, fd: CInt, error: Ptr[Handle]): CInt =
    extern
  def g_unix_fd_list_get(list: Handle, index: CInt, error: Ptr[Handle]): CInt =
    extern
  def g_unix_fd_list_get_length(list: Handle): CInt = extern
  def g_object_ref(obj: Handle): Handle = extern
  def g_object_unref(obj: Handle): Unit = extern
  def g_variant_new_handle(index: CInt): Handle = extern
  def g_variant_get_handle(value: Handle): CInt = extern
  def scbus_remap_handles(
      value: Handle,
      source: Handle,
      target: Handle
  ): Handle = extern
  def scbus_parse(
      signature: CString,
      value: CString,
      message: Ptr[CString]
  ): Handle = extern
  def scbus_dict_new(): Handle = extern
  def scbus_dict_add(builder: Handle, key: CString, value: Handle): Unit =
    extern
  def g_variant_builder_end(builder: Handle): Handle = extern
  def g_variant_builder_unref(builder: Handle): Unit = extern
  def g_free(value: Handle): Unit = extern
  def g_variant_ref_sink(value: Handle): Handle = extern
  def g_variant_unref(value: Handle): Unit = extern
  def g_variant_get_type_string(value: Handle): CString = extern
  def g_variant_get_string(value: Handle, length: Ptr[CSize]): CString = extern
  def g_variant_get_size(value: Handle): CSize = extern
  def g_variant_get_data(value: Handle): Handle = extern
  def scbus_restore(signature: CString, data: Handle, size: CSize): Handle =
    extern
  def g_variant_builder_new(signature: CString): Handle = extern
  def g_variant_builder_add_value(builder: Handle, value: Handle): Unit = extern
  def g_variant_new_dict_entry(key: Handle, value: Handle): Handle = extern
  def g_variant_n_children(value: Handle): CSize = extern
  def g_variant_get_child_value(value: Handle, index: CSize): Handle = extern
  def g_variant_new_boolean(value: CInt): Handle = extern
  def g_variant_get_boolean(value: Handle): CInt = extern
  def g_variant_new_int16(value: CShort): Handle = extern
  def g_variant_get_int16(value: Handle): CShort = extern
  def g_variant_new_int32(value: CInt): Handle = extern
  def g_variant_get_int32(value: Handle): CInt = extern
  def g_variant_new_int64(value: CLongLong): Handle = extern
  def g_variant_get_int64(value: Handle): CLongLong = extern
  def g_variant_new_double(value: CDouble): Handle = extern
  def g_variant_get_double(value: Handle): CDouble = extern
  def g_variant_new_byte(value: CUnsignedChar): Handle = extern
  def g_variant_get_byte(value: Handle): CUnsignedChar = extern
  def g_variant_new_uint16(value: CUnsignedShort): Handle = extern
  def g_variant_get_uint16(value: Handle): CUnsignedShort = extern
  def g_variant_new_uint32(value: CUnsignedInt): Handle = extern
  def g_variant_get_uint32(value: Handle): CUnsignedInt = extern
  def g_variant_new_uint64(value: CUnsignedLongLong): Handle = extern
  def g_variant_get_uint64(value: Handle): CUnsignedLongLong = extern
  def g_variant_new_string(value: CString): Handle = extern
  def g_variant_new_variant(value: Handle): Handle = extern
  def g_variant_new_tuple(values: Ptr[Handle], length: CSize): Handle = extern

private[scbus] type Encoded = Handle

private[scbus] object NativeValue:
  inline def request(
      address: ObjectAddress,
      interface: String,
      method: String,
      inline withBus: (Handle => Handle) => Handle
  )(inline encode: Handle): Handle = encode
  inline def response(event: Handle)(inline encode: Handle): Handle = encode
  inline def signal(
      bus: Handle,
      path: String,
      interface: String,
      member: String
  )(inline encode: Handle): Handle = encode

  def propertyField(body: Handle, index: Int): String =
    this.child(body, index)(summon[Codec[String]].read)

  def propertyValue(body: Handle, codec: Codec[Any], lists: MessageFDs): Any =
    this.child(body, 2) { variant =>
      this.child(variant, 0)(value =>
        MessageFDs.usingLists(lists)(codec.read(value))
      )
    }

  def propertyReply(codec: Codec[Any], value: Any, lists: MessageFDs): Handle =
    this.release(MessageFDs.usingLists(lists)(codec.encode(value))) { encoded =>
      this.tuple(1)(_ => this.box(encoded))
    }

  def properties(
      fields: Vector[Property[DBusInterface]],
      service: DBusInterface,
      lists: MessageFDs
  ): Handle =
    this.tuple(1) { _ =>
      this.dictionary { builder =>
        fields.foreach { field =>
          field.get.foreach { getter =>
            val value = getter(service)
            this.release(
              MessageFDs.usingLists(lists)(field.codec.encode(value))
            ) { encoded =>
              this.addEntry(builder, field.name, encoded)
            }
          }
        }
      }
    }

  def release[A](value: Handle)(use: Handle => A): A =
    try use(value)
    finally Native.g_variant_unref(value)

  def text(value: CString): String =
    if value == null then ""
    else fromCString(value, java.nio.charset.StandardCharsets.UTF_8)

  // Signatures are ASCII. Allocate a Scala copy only for an error message.
  def checkType(value: Handle, expected: String): Unit =
    val sig = Native.g_variant_get_type_string(value)
    var i = 0
    while i < expected.length && sig(i) != 0 && sig(i).toChar == expected(i) do
      i += 1
    if i != expected.length || sig(i) != 0 then
      val actual = this.text(sig)
      throw new DecodingFailure(s"Expected $expected, received $actual")

  def cstring(value: String)(using Zone): CString =
    require(!value.contains('\u0000'), "D-Bus strings cannot contain NUL")
    toCString(value, java.nio.charset.StandardCharsets.UTF_8)

  def take(value: CString): String =
    try this.text(value)
    finally if value != null then Native.g_free(value)

  def parse(signature: String, value: String): Handle = Zone {
    val problem = stackalloc[CString]()
    !problem = null
    val parsed =
      Native.scbus_parse(this.cstring(signature), this.cstring(value), problem)
    if parsed == null then
      throw DBusException(DBusError.Encoding(this.take(!problem)))
    // g_variant_parse already returns an owned, non-floating reference.
    parsed
  }

  // The builder retains non-floating children. Drop our reference immediately,
  // and release any partially built container if an element fails to encode.
  def build(signature: String)(fill: Handle => Unit): Handle =
    val builder = Zone { Native.g_variant_builder_new(this.cstring(signature)) }
    try
      fill(builder)
      Native.g_variant_ref_sink(Native.g_variant_builder_end(builder))
    finally Native.g_variant_builder_unref(builder)

  def box(value: Handle): Handle =
    Native.g_variant_ref_sink(Native.g_variant_new_variant(value))

  def dictionary(fill: Handle => Unit): Handle =
    val builder = Native.scbus_dict_new()
    try
      fill(builder)
      Native.g_variant_ref_sink(Native.g_variant_builder_end(builder))
    finally Native.g_variant_builder_unref(builder)

  def addEntry(builder: Handle, key: String, value: Handle): Unit =
    Zone { Native.scbus_dict_add(builder, this.cstring(key), value) }

  def tuple(size: Int)(encode: Int => Handle): Handle =
    val fields = if size == 0 then null else stackalloc[Handle](size)
    var count = 0
    try
      while count < size do
        fields(count) = encode(count)
        count += 1
      Native.g_variant_ref_sink(
        Native.g_variant_new_tuple(fields, size.toUSize)
      )
    finally
      while count > 0 do
        count -= 1
        Native.g_variant_unref(fields(count))

  def child[A](value: Handle, index: Int)(read: Handle => A): A =
    this.release(Native.g_variant_get_child_value(value, index.toUSize))(read)

  def mapChildren[A](value: Handle)(read: Handle => A): Vector[A] =
    Vector.tabulate(Native.g_variant_n_children(value).toInt)(index =>
      this.child(value, index)(read)
    )
