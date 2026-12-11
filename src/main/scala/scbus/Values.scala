package scbus

import scala.deriving.Mirror
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

final case class ObjectPath private (value: String)
object ObjectPath:
  def literal(value: String): ObjectPath =
    require(
      value == "/" || value.matches("(/[A-Za-z0-9_]+)+"),
      s"Invalid object path: $value"
    )
    new ObjectPath(value)

sealed trait BusName:
  def value: String

final case class WellKnownName private (value: String) extends BusName
object WellKnownName:
  def literal(value: String): WellKnownName =
    require(
      value.length <= 255 && value.matches(
        "[A-Za-z_-][A-Za-z0-9_-]*(\\.[A-Za-z_-][A-Za-z0-9_-]*)+"
      ),
      s"Invalid well-known bus name: $value"
    )
    new WellKnownName(value)

final case class UniqueName private (value: String) extends BusName
object UniqueName:
  def literal(value: String): UniqueName =
    require(
      value.length <= 255 && value.matches(
        ":[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)+"
      ),
      s"Invalid unique bus name: $value"
    )
    new UniqueName(value)

final case class ObjectAddress(destination: BusName, path: ObjectPath)

enum DBusError:
  case Remote(name: String, message: String)
  case Encoding(message: String)
  case Decoding(message: String)
  case Timeout(message: String)
  case Disconnected(message: String)
  case Lifecycle(message: String)
  case Transport(message: String)

final class DBusException(val error: DBusError)
    extends RuntimeException(error.toString)

enum PropertyChange[+A]:
  case Updated(value: A)
  case Invalidated

trait Reply[-A]:
  def succeeded(value: A): Unit
  def failed(error: DBusError): Unit

/** Maps a Scala value to one complete D-Bus type. Encoding returns an owned
  * native reference. Decoding borrows the input for the duration of the call.
  */
trait Codec[A]:
  def signature: String
  private[scbus] def encode(value: A): Handle
  private[scbus] def decode(value: Handle): A

  private[scbus] final def read(value: Handle): A =
    val actual = NativeValue.text(Native.g_variant_get_type_string(value))
    if actual != signature then
      throw DBusException(
        DBusError.Decoding(s"Expected $signature, received $actual")
      )
    try decode(value)
    catch
      case error: DBusException => throw error
      case scala.util.control.NonFatal(error) =>
        throw DBusException(DBusError.Decoding(error.toString))

object Codec:
  /** Derives a positional D-Bus struct in case-class field order. Each field
    * must have a codec available at compile time.
    */
  inline def derived[A](using mirror: Mirror.ProductOf[A]): Codec[A] =
    ${ ContractDerivation.structCodec[A]('mirror) }

  private[scbus] def struct[A](
      mirror: Mirror.ProductOf[A],
      codecs: Vector[Codec[Any]]
  ): Codec[A] =
    val arguments = new Arguments[A](
      codecs,
      value => value.asInstanceOf[Product].productIterator.toVector,
      values => mirror.fromProduct(Tuple.fromArray(values.toArray))
    )
    new Codec[A]:
      val signature = Signature.literal(s"(${arguments.signature})").value
      def encode(value: A): Handle = arguments.encode(value)
      def decode(value: Handle): A = arguments.decodeFields(value)

  private def scalar[A](code: String)(construct: A => Handle)(
      get: Handle => A
  ): Codec[A] =
    new Codec[A]:
      val signature = code
      def encode(value: A): Handle = Native.g_variant_ref_sink(construct(value))
      def decode(value: Handle): A = get(value)

  given Codec[String] with
    val signature = "s"
    def encode(value: String): Handle = Zone {
      Native.g_variant_ref_sink(
        Native.g_variant_new_string(NativeValue.cstring(value))
      )
    }
    def decode(value: Handle): String =
      NativeValue.text(Native.g_variant_get_string(value, null))

  private[scbus] def enumProperty[A](
      nameOf: Int => String,
      parse: String => A
  ): Codec[A] =
    new Codec[A]:
      private val strings = summon[Codec[String]]
      val signature = "s"
      def encode(value: A): Handle =
        strings.encode(nameOf(value.asInstanceOf[scala.reflect.Enum].ordinal))
      def decode(value: Handle): A = parse(strings.decode(value))

  given Codec[Boolean] = scalar[Boolean]("b")(value =>
    Native.g_variant_new_boolean(if value then 1 else 0)
  )(value => Native.g_variant_get_boolean(value) != 0)
  given Codec[Short] =
    scalar[Short]("n")(Native.g_variant_new_int16)(Native.g_variant_get_int16)
  given Codec[Int] =
    scalar[Int]("i")(Native.g_variant_new_int32)(Native.g_variant_get_int32)
  given Codec[Long] =
    scalar[Long]("x")(Native.g_variant_new_int64)(Native.g_variant_get_int64)
  given Codec[Double] = scalar[Double]("d")(Native.g_variant_new_double)(
    Native.g_variant_get_double
  )

  given Codec[ObjectPath] with
    val signature = "o"
    def encode(value: ObjectPath): Handle =
      NativeValue.parse(signature, s"'${value.value}'")
    def decode(value: Handle): ObjectPath =
      ObjectPath.literal(
        NativeValue.text(Native.g_variant_get_string(value, null))
      )

  given Codec[Signature] with
    val signature = "g"
    def encode(value: Signature): Handle =
      NativeValue.parse(signature, s"'${value.value}'")
    def decode(value: Handle): Signature =
      Signature.literal(
        NativeValue.text(Native.g_variant_get_string(value, null))
      )

  given [A](using item: Codec[A]): Codec[Vector[A]] with
    val signature = "a" + item.signature
    def encode(values: Vector[A]): Handle =
      NativeValue.parse(
        signature,
        values.map(print(item, _)).mkString("[", ", ", "]")
      )
    def decode(value: Handle): Vector[A] =
      NativeValue.children(value)(_.map(item.read))

  given [A, B](using first: Codec[A], second: Codec[B]): Codec[(A, B)] with
    val signature = s"(${first.signature}${second.signature})"
    def encode(value: (A, B)): Handle =
      NativeValue.parse(
        signature,
        s"(${print(first, value._1)}, ${print(second, value._2)})"
      )
    def decode(value: Handle): (A, B) =
      NativeValue.children(value)(items =>
        (first.read(items(0)), second.read(items(1)))
      )

  given [K, V](using key: Codec[K], item: Codec[V]): Codec[Map[K, V]] with
    val signature =
      require(
        key.signature.length == 1 && Signature.basic.contains(
          key.signature.head
        ),
        s"Invalid dictionary key signature: ${key.signature}"
      )
      s"a{${key.signature}${item.signature}}"
    def encode(values: Map[K, V]): Handle =
      val entries =
        values.iterator.map((k, v) => s"${print(key, k)}: ${print(item, v)}")
      NativeValue.parse(signature, entries.mkString("{", ", ", "}"))
    def decode(value: Handle): Map[K, V] = NativeValue.children(value) {
      entries =>
        entries.map { entry =>
          NativeValue.children(entry)(fields =>
            key.read(fields(0)) -> item.read(fields(1))
          )
        }.toMap
    }

  private def print[A](codec: Codec[A], value: A): String =
    NativeValue.release(codec.encode(value))(encoded =>
      NativeValue.take(Native.g_variant_print(encoded, 1))
    )

  private[scbus] def untyped[A](codec: Codec[A]): Codec[Any] =
    codec.asInstanceOf[Codec[Any]]

/** Describes a sequence of message fields. The signature concatenates their
  * wire types, while the native message body wraps them in a GLib tuple.
  */
final class Arguments[A] private[scbus] (
    private[scbus] val codecs: Vector[Codec[Any]],
    private[scbus] val unpack: A => Vector[Any],
    private[scbus] val pack: Vector[Any] => A
):
  def signature: String = codecs.map(_.signature).mkString

  private[scbus] def encode(value: A): Handle =
    val encoded = scala.collection.mutable.ArrayBuffer.empty[Handle]
    try
      codecs.zip(unpack(value)).foreach { (codec, argument) =>
        encoded += codec.encode(argument)
      }
      NativeValue.tuple(encoded.toVector)
    finally encoded.foreach(Native.g_variant_unref)

  private[scbus] def decode(body: Handle): A =
    val expected = s"($signature)"
    val actual = NativeValue.text(Native.g_variant_get_type_string(body))
    if expected != actual then
      throw DBusException(
        DBusError.Decoding(s"Expected $expected, received $actual")
      )
    decodeFields(body)

  private[scbus] def decodeFields(body: Handle): A =
    NativeValue.children(body) { values =>
      pack(codecs.zip(values).map { (codec, value) => codec.read(value) })
    }

object Arguments:
  def fields(codecs: Vector[Codec[Any]]): Arguments[Vector[Any]] =
    new Arguments(codecs, identity, identity)

  val empty: Arguments[Unit] =
    new Arguments(Vector.empty, _ => Vector.empty, _ => ())
  def one[A](using codec: Codec[A]): Arguments[A] =
    new Arguments(
      Vector(Codec.untyped(codec)),
      value => Vector(value),
      _.head.asInstanceOf[A]
    )

  def pair[A, B](using a: Codec[A], b: Codec[B]): Arguments[(A, B)] =
    new Arguments(
      Vector(Codec.untyped(a), Codec.untyped(b)),
      (value: (A, B)) => Vector(value._1, value._2),
      values => (values(0).asInstanceOf[A], values(1).asInstanceOf[B])
    )

final case class UInt32(value: Long):
  require(value >= 0 && value <= 0xffffffffL, s"Out of range: $value")

object UInt32:
  given Codec[UInt32] with
    val signature = "u"
    def encode(value: UInt32): Handle =
      Native.g_variant_ref_sink(Native.g_variant_new_uint32(value.value.toUInt))
    def decode(value: Handle): UInt32 = UInt32(
      Native.g_variant_get_uint32(value).toLong
    )

final case class UInt8(value: Int):
  require(value >= 0 && value <= 255, s"Out of range: $value")

object UInt8:
  given Codec[UInt8] with
    val signature = "y"
    def encode(value: UInt8): Handle =
      Native.g_variant_ref_sink(Native.g_variant_new_byte(value.value.toUByte))
    def decode(value: Handle): UInt8 = UInt8(
      Native.g_variant_get_byte(value).toInt
    )

final case class UInt16(value: Int):
  require(value >= 0 && value <= 65535, s"Out of range: $value")

object UInt16:
  given Codec[UInt16] with
    val signature = "q"
    def encode(value: UInt16): Handle =
      Native.g_variant_ref_sink(
        Native.g_variant_new_uint16(value.value.toUShort)
      )
    def decode(value: Handle): UInt16 = UInt16(
      Native.g_variant_get_uint16(value).toInt
    )

final case class UInt64(value: BigInt):
  require(value >= 0 && value.bitLength <= 64, s"Out of range: $value")

object UInt64:
  given Codec[UInt64] with
    val signature = "t"
    def encode(value: UInt64): Handle =
      Native.g_variant_ref_sink(
        Native.g_variant_new_uint64(value.value.toLong.toULong)
      )
    def decode(value: Handle): UInt64 =
      val bits = Native.g_variant_get_uint64(value).toLong
      UInt64(
        if bits >= 0 then BigInt(bits)
        else BigInt(bits & Long.MaxValue).setBit(63)
      )

final case class Signature private (value: String)

object Signature:
  private[scbus] val basic = "ybnqiuxtdsogh"

  def literal(value: String): Signature =
    require(value.length <= 255, "D-Bus signatures are limited to 255 bytes")
    split(value)
    new Signature(value)

  private[scbus] def split(value: String): Vector[String] =
    def fail(): Nothing = throw new IllegalArgumentException(
      s"Invalid D-Bus signature: $value"
    )
    def complete(index: Int, arrays: Int, structs: Int): Int =
      if index >= value.length || arrays > 32 || structs > 32 then fail()
      value(index) match
        case code if basic.contains(code) || code == 'v' => index + 1
        case 'a' if value.lift(index + 1).contains('{') =>
          val key = index + 2
          if !value.lift(key).exists(basic.contains(_)) || arrays >= 32 then
            fail()
          val end = complete(key + 1, arrays + 1, structs + 1)
          if !value.lift(end).contains('}') then fail()
          end + 1
        case 'a' => complete(index + 1, arrays + 1, structs)
        case '(' =>
          var end = complete(index + 1, arrays, structs + 1)
          while !value.lift(end).contains(')') do
            end = complete(end, arrays, structs + 1)
          end + 1
        case _ => fail()
    val result = Vector.newBuilder[String]
    var index = 0
    while index < value.length do
      val end = complete(index, 0, 0)
      result += value.substring(index, end)
      index = end
    result.result()

/** Holds a runtime-typed D-Bus value without retaining a native reference. */
final class Variant private (
    val signature: Signature,
    private val contents: String
):
  def as[A](using codec: Codec[A]): A =
    NativeValue.release(encodeValue())(codec.read)

  private[scbus] def encodeValue(): Handle =
    if signature.value.contains('h') then
      throw DBusException(
        DBusError.Encoding("Unix file descriptor transfer is unavailable")
      )
    NativeValue.parse(signature.value, contents)

object Variant:
  def apply[A](value: A)(using codec: Codec[A]): Variant =
    NativeValue.release(codec.encode(value))(fromNative)

  private[scbus] def fromNative(value: Handle): Variant =
    val signature = Signature.literal(
      NativeValue.text(Native.g_variant_get_type_string(value))
    )
    if signature.value.contains('h') then
      throw DBusException(
        DBusError.Decoding("Unix file descriptor transfer is unavailable")
      )
    new Variant(signature, NativeValue.take(Native.g_variant_print(value, 1)))

  given Codec[Variant] with
    val signature = "v"
    def encode(value: Variant): Handle =
      NativeValue.release(value.encodeValue())(child =>
        Native.g_variant_ref_sink(Native.g_variant_new_variant(child))
      )
    def decode(value: Handle): Variant =
      NativeValue.children(value)(items => fromNative(items.head))
