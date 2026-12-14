package scbus

import scala.deriving.Mirror
import scala.scalanative.unsafe.{UnsafeRichArray, Zone}
import scala.scalanative.unsigned.{UnsignedRichInt, UnsignedRichLong}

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

/** Expected wire errors need no stack trace during dispatch. Only capture
  * managed values here, since native arguments may already be released when a
  * reply or a log entry requests the message.
  */
private[scbus] final class DecodingFailure(message: => String)
    extends RuntimeException(null, null, false, false):
  private lazy val detail = message
  override def getMessage(): String = this.detail

private[scbus] object DecodingFailure:
  inline def expose[A](inline decode: A): A =
    try decode
    catch
      case failure: DecodingFailure =>
        throw DBusException(DBusError.Decoding(failure.getMessage))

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

  // A failed reply may contain resources the encoder never reached.
  private[scbus] def closeResult(value: A): Unit = ()

  private[scbus] final def read(value: Handle): A =
    NativeValue.checkType(value, this.signature)
    try this.decode(value)
    catch
      case error: DecodingFailure => throw error
      case error: DBusException   => throw error
      case scala.util.control.NonFatal(error) =>
        throw new DecodingFailure(error.toString)

object Codec:
  /** Derive a positional struct for a case class, or a snake_case D-Bus string
    * for a simple enum with parameterless singleton cases.
    */
  inline def derived[A](using mirror: Mirror.Of[A]): Codec[A] =
    ${ ContractDerivation.derivedCodec[A]('mirror) }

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
      override def closeResult(value: A): Unit =
        if value != null then arguments.closeResult(value)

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

  private[scbus] def unknownEnum(enumName: String, value: String): Nothing =
    throw new DecodingFailure(s"Unknown $enumName value '$value'")

  private[scbus] def simpleEnum[A](
      nameOf: Int => String,
      parse: String => A
  ): Codec[A] =
    new Codec[A]:
      private val strings = summon[Codec[String]]
      val signature = "s"
      def encode(value: A): Handle =
        this.strings.encode(
          nameOf(value.asInstanceOf[scala.reflect.Enum].ordinal)
        )
      def decode(value: Handle): A = parse(this.strings.decode(value))

  given Codec[Boolean] = this.scalar[Boolean]("b")(value =>
    Native.g_variant_new_boolean(if value then 1 else 0)
  )(value => Native.g_variant_get_boolean(value) != 0)
  given Codec[Short] =
    this.scalar[Short]("n")(Native.g_variant_new_int16)(
      Native.g_variant_get_int16
    )
  given Codec[Int] =
    this.scalar[Int]("i")(Native.g_variant_new_int32)(
      Native.g_variant_get_int32
    )
  given Codec[Long] =
    this.scalar[Long]("x")(Native.g_variant_new_int64)(
      Native.g_variant_get_int64
    )
  given Codec[Double] = this.scalar[Double]("d")(Native.g_variant_new_double)(
    Native.g_variant_get_double
  )

  given Codec[ObjectPath] with
    val signature = "o"
    def encode(value: ObjectPath): Handle =
      NativeValue.parse(this.signature, s"'${value.value}'")
    def decode(value: Handle): ObjectPath =
      ObjectPath.literal(
        NativeValue.text(Native.g_variant_get_string(value, null))
      )

  given Codec[Signature] with
    val signature = "g"
    def encode(value: Signature): Handle =
      NativeValue.parse(this.signature, s"'${value.value}'")
    def decode(value: Handle): Signature =
      Signature.literal(
        NativeValue.text(Native.g_variant_get_string(value, null))
      )

  given [A](using item: Codec[A]): Codec[Vector[A]] with
    val signature = "a" + this.item.signature
    def encode(values: Vector[A]): Handle =
      NativeValue.build(this.signature) { builder =>
        values.foreach { value =>
          NativeValue.release(this.item.encode(value)) { encoded =>
            Native.g_variant_builder_add_value(builder, encoded)
          }
        }
      }
    def decode(value: Handle): Vector[A] =
      NativeValue.mapChildren(value)(this.item.read)
    override def closeResult(values: Vector[A]): Unit =
      if values != null then values.foreach(this.item.closeResult)

  given [A, B](using first: Codec[A], second: Codec[B]): Codec[(A, B)] with
    val signature = s"(${this.first.signature}${this.second.signature})"
    override def closeResult(value: (A, B)): Unit =
      if value != null then
        this.first.closeResult(value._1)
        this.second.closeResult(value._2)
    def encode(value: (A, B)): Handle =
      NativeValue.tuple(2)(index =>
        if index == 0 then this.first.encode(value._1)
        else this.second.encode(value._2)
      )
    def decode(value: Handle): (A, B) =
      (
        NativeValue.child(value, 0)(this.first.read),
        NativeValue.child(value, 1)(this.second.read)
      )

  given [K, V](using key: Codec[K], item: Codec[V]): Codec[Map[K, V]] with
    val signature =
      require(
        this.key.signature.length == 1 && Signature.basic.contains(
          this.key.signature.head
        ),
        s"Invalid dictionary key signature: ${this.key.signature}"
      )
      s"a{${this.key.signature}${this.item.signature}}"
    def encode(values: Map[K, V]): Handle =
      NativeValue.build(this.signature) { builder =>
        values.foreach { (k, v) =>
          NativeValue.release(this.key.encode(k)) { encodedKey =>
            NativeValue.release(this.item.encode(v)) { encodedValue =>
              // The builder sinks the floating dictionary entry.
              Native.g_variant_builder_add_value(
                builder,
                Native.g_variant_new_dict_entry(encodedKey, encodedValue)
              )
            }
          }
        }
      }
    override def closeResult(values: Map[K, V]): Unit =
      if values != null then
        values.foreach { (k, v) =>
          this.key.closeResult(k)
          this.item.closeResult(v)
        }
    def decode(value: Handle): Map[K, V] =
      var result = Map.empty[K, V]
      // Decoding the same handle twice creates distinct UnixFD wrappers.
      val handles =
        if this.key.signature == "h" then
          scala.collection.mutable.Set.empty[Int]
        else null
      val size = Native.g_variant_n_children(value).toInt
      var index = 0
      while index < size do
        NativeValue.child(value, index) { entry =>
          val key = NativeValue.child(entry, 0) { raw =>
            if handles != null && !handles.add(Native.g_variant_get_handle(raw))
            then throw new DecodingFailure("Duplicate dictionary key")
            this.key.read(raw)
          }
          if result.contains(key) then
            throw new DecodingFailure("Duplicate dictionary key")
          result =
            result.updated(key, NativeValue.child(entry, 1)(this.item.read))
        }
        index += 1
      result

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
  private lazy val fieldsSignature = this.codecs.map(_.signature).mkString
  def signature: String = this.fieldsSignature
  private lazy val expected = s"(${this.signature})"

  private[scbus] def closeResult(value: A): Unit =
    if value != null then
      this.codecs.iterator.zip(this.unpack(value).iterator).foreach {
        (codec, field) => codec.closeResult(field)
      }

  private[scbus] def encode(value: A): Handle =
    val fields = this.unpack(value)
    if fields.size != this.codecs.size then
      throw DBusException(
        DBusError.Encoding(
          s"Expected ${this.codecs.size} arguments, received ${fields.size}"
        )
      )
    NativeValue.tuple(this.codecs.size)(i => this.codecs(i).encode(fields(i)))

  private[scbus] def decode(body: Handle): A =
    NativeValue.checkType(body, this.expected)
    this.decodeFields(body)

  private[scbus] def decodeFields(body: Handle): A =
    this.pack(
      Vector.tabulate(this.codecs.size)(i =>
        NativeValue.child(body, i)(this.codecs(i).read)
      )
    )

/** Separate D-Bus output arguments. An ordinary tuple remains one struct. */
final case class DBusResults[T <: Tuple](values: T)

object Arguments:
  private[scbus] def results[T <: Tuple](
      codecs: Vector[Codec[Any]]
  ): Arguments[DBusResults[T]] =
    new Arguments[DBusResults[T]](
      codecs,
      result => result.values.productIterator.toVector,
      values => DBusResults(Tuple.fromArray(values.toArray).asInstanceOf[T])
    )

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
  require(
    this.value >= 0 && this.value <= 0xffffffffL,
    s"Out of range: ${this.value}"
  )

object UInt32:
  given Codec[UInt32] with
    val signature = "u"
    def encode(value: UInt32): Handle =
      Native.g_variant_ref_sink(Native.g_variant_new_uint32(value.value.toUInt))
    def decode(value: Handle): UInt32 = UInt32(
      Native.g_variant_get_uint32(value).toLong
    )

final case class UInt8(value: Int):
  require(this.value >= 0 && this.value <= 255, s"Out of range: ${this.value}")

object UInt8:
  given Codec[UInt8] with
    val signature = "y"
    def encode(value: UInt8): Handle =
      Native.g_variant_ref_sink(Native.g_variant_new_byte(value.value.toUByte))
    def decode(value: Handle): UInt8 = UInt8(
      Native.g_variant_get_byte(value).toInt
    )

final case class UInt16(value: Int):
  require(
    this.value >= 0 && this.value <= 65535,
    s"Out of range: ${this.value}"
  )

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
  require(
    this.value >= 0 && this.value.bitLength <= 64,
    s"Out of range: ${this.value}"
  )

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
  private[scbus] val maxBytes = 255
  private[scbus] val basic = "ybnqiuxtdsogh"

  def literal(value: String): Signature =
    require(
      value.length <= maxBytes,
      "D-Bus signatures are limited to 255 bytes"
    )
    this.validate(value)
    new Signature(value)

  private def validate(value: String): Unit =
    def fail(): Nothing = throw new IllegalArgumentException(
      s"Invalid D-Bus signature: $value"
    )
    def complete(index: Int, arrays: Int, structs: Int): Int =
      if index >= value.length || arrays > 32 || structs > 32 then fail()
      value(index) match
        case code if this.basic.contains(code) || code == 'v' => index + 1
        case 'a' if value.lift(index + 1).contains('{') =>
          val key = index + 2
          if !value.lift(key).exists(this.basic.contains(_)) then fail()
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
    var index = 0
    while index < value.length do index = complete(index, 0, 0)

/** An independent snapshot. Close snapshots containing Unix descriptors. Each
  * call to as returns independently owned descriptors.
  */
final class Variant private (
    val signature: Signature,
    private val contents: Array[Byte],
    private var descriptors: Handle
) extends AutoCloseable:
  private var closed = false

  override def close(): Unit = this.synchronized {
    if this.descriptors != null then
      Native.g_object_unref(this.descriptors)
      this.descriptors = null
      this.closed = true
  }

  def duplicate(): Variant = this.synchronized {
    this.requireOpen()
    new Variant(this.signature, this.contents, this.retainDescriptors())
  }

  private def requireOpen(): Unit =
    if this.closed then
      throw new IllegalStateException("Closed descriptor variant")

  private def retainDescriptors(): Handle =
    if this.descriptors == null then null
    else Native.g_object_ref(this.descriptors)

  def as[A](using codec: Codec[A]): A =
    this.decode(codec, transfer = true)(identity)

  private[scbus] def decode[A, B](codec: Codec[A], transfer: Boolean)(
      use: A => B
  ): B =
    val incoming = this.synchronized {
      this.requireOpen()
      this.retainDescriptors()
    }
    MessageFDs.scoped(incoming) { lists =>
      val result = DecodingFailure.expose {
        MessageFDs.usingLists(lists)(
          NativeValue.release(this.restore())(codec.read)
        )
      }
      if transfer then lists.transfer()
      use(result)
    }

  private[scbus] def encodeValue(): Handle = this.synchronized {
    this.requireOpen()
    if this.descriptors == null then this.restore()
    else
      val lists = MessageFDs.current
      if lists == null then
        throw DBusException(DBusError.Encoding("Missing descriptor context"))
      NativeValue.release(this.restore())(body =>
        lists.encodeVariant(this, body, this.descriptors)
      )
  }

  private def restore(): Handle =
    Zone {
      val data = if this.contents.isEmpty then null else this.contents.at(0)
      Native.g_variant_ref_sink(
        Native.scbus_restore(
          NativeValue.cstring(this.signature.value),
          data,
          this.contents.length.toUSize
        )
      )
    }

object Variant:
  def apply[A](value: A)(using codec: Codec[A]): Variant =
    if !MessageFDs.possible(codec.signature) then
      NativeValue.release(codec.encode(value))(body =>
        this.snapshot(body, null)
      )
    else
      MessageFDs.scoped() { lists =>
        NativeValue.release(MessageFDs.usingLists(lists)(codec.encode(value))) {
          body =>
            this.snapshot(body, lists)
        }
      }

  private[scbus] def fromNative(value: Handle): Variant =
    val signature = NativeValue.text(Native.g_variant_get_type_string(value))
    if !MessageFDs.possible(signature) then
      this.snapshot(value, null, signature)
    else
      val context = MessageFDs.current
      MessageFDs.scoped() { local =>
        val incoming = if context == null then null else context.incoming
        val copy = Native.scbus_remap_handles(value, incoming, local.outputList)
        if copy == null then
          throw new DecodingFailure("Invalid or unavailable variant descriptor")
        val result =
          NativeValue.release(copy)(body =>
            this.snapshot(body, local, signature)
          )
        if context != null && result.descriptors != null then
          context.own(result)
        result
      }

  private def snapshot(value: Handle, lists: MessageFDs): Variant =
    val signature = NativeValue.text(Native.g_variant_get_type_string(value))
    this.snapshot(value, lists, signature)

  private def snapshot(
      value: Handle,
      lists: MessageFDs,
      wireType: String
  ): Variant =
    val signature = Signature.literal(wireType)
    // Snapshot the serialized bytes while the borrowed variant is alive.
    val size = Native.g_variant_get_size(value)
    if size > Int.MaxValue.toUSize then
      throw new DecodingFailure("Variant exceeds the maximum array size")
    val contents = new Array[Byte](size.toInt)
    if contents.nonEmpty then
      val data = Native.g_variant_get_data(value)
      if data == null then throw new DecodingFailure("Missing variant data")
      scala.scalanative.libc.string.memcpy(contents.at(0), data, size)
    val descriptors =
      if lists != null && lists.outgoing != null && Native
          .g_unix_fd_list_get_length(lists.outgoing) > 0
      then lists.takeOutput()
      else null
    new Variant(signature, contents, descriptors)

  given Codec[Variant] with
    val signature = "v"
    override def closeResult(value: Variant): Unit =
      if value != null then value.close()
    def encode(value: Variant): Handle =
      NativeValue.release(value.encodeValue())(child =>
        Native.g_variant_ref_sink(Native.g_variant_new_variant(child))
      )
    def decode(value: Handle): Variant =
      NativeValue.child(value, 0)(Variant.this.fromNative)
