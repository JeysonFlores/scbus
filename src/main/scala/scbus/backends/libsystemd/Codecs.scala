package scbus

import scala.deriving.Mirror

/** A single D-Bus value, read or written at the current message cursor. */
trait Codec[A]:
  def signature: String
  private[scbus] def write(out: Output, value: A): Unit
  private[scbus] def decode(in: Input): A
  private[scbus] def closeResult(value: A): Unit = ()
  private[scbus] final def read(in: Input): A =
    try decode(in)
    catch
      case failure: DecodingFailure => throw failure
      case error: DBusException     => throw error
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
      def write(out: Output, value: A): Unit =
        out.container('r', arguments.signature)(arguments.encode(value)(out))
      def decode(in: Input): A =
        in.container('r', arguments.signature)(arguments.decodeFields(in))
      override def closeResult(value: A): Unit =
        if value != null then arguments.closeResult(value)

  private[scbus] def number[A](t: Char)(bits: A => Long)(
      valueOf: Long => A
  ): Codec[A] =
    new Codec[A]:
      val signature = t.toString
      def write(out: Output, value: A): Unit = out.number(t, bits(value))
      def decode(in: Input): A = valueOf(in.number(t))

  private def string[A](t: Char)(text: A => String)(
      parse: String => A
  ): Codec[A] =
    new Codec[A]:
      val signature = t.toString
      def write(out: Output, value: A): Unit = out.string(t, text(value))
      def decode(in: Input): A = parse(in.string(t))

  given Codec[String] = string[String]('s')(identity)(identity)
  given Codec[Boolean] = number[Boolean]('b')(b => if b then 1L else 0L)(_ != 0)
  given Codec[Short] = number[Short]('n')(_.toLong)(_.toShort)
  given Codec[Int] = number[Int]('i')(_.toLong)(_.toInt)
  given Codec[Long] = number[Long]('x')(identity)(identity)
  given Codec[Double] = number[Double]('d')(
    java.lang.Double.doubleToRawLongBits
  )(java.lang.Double.longBitsToDouble)
  given Codec[ObjectPath] = string[ObjectPath]('o')(_.value)(ObjectPath.literal)
  given Codec[Signature] = string[Signature]('g')(_.value)(Signature.literal)

  private[scbus] def unknownEnum(enumName: String, value: String): Nothing =
    throw new DecodingFailure(s"Unknown $enumName value '$value'")

  private[scbus] def simpleEnum[A](
      nameOf: Int => String,
      parse: String => A
  ): Codec[A] =
    string[A]('s')(v => nameOf(v.asInstanceOf[scala.reflect.Enum].ordinal))(
      parse
    )

  given [A](using item: Codec[A]): Codec[Vector[A]] with
    val signature = "a" + item.signature
    def write(out: Output, values: Vector[A]): Unit =
      out.container('a', item.signature) {
        var index = 0
        while index < values.length do
          item.write(out, values(index))
          index += 1
      }
    def decode(in: Input): Vector[A] =
      in.container('a', item.signature) {
        if in.end then Vector.empty
        else
          val result = Vector.newBuilder[A]
          while !in.end do result += item.read(in)
          result.result()
      }
    override def closeResult(values: Vector[A]): Unit =
      if values != null then values.foreach(item.closeResult)

  given [A, B](using first: Codec[A], second: Codec[B]): Codec[(A, B)] with
    private val fields = first.signature + second.signature
    val signature = s"($fields)"
    def write(out: Output, pair: (A, B)): Unit =
      out.container('r', fields) {
        first.write(out, pair._1)
        second.write(out, pair._2)
      }
    def decode(in: Input): (A, B) =
      in.container('r', fields)((first.read(in), second.read(in)))
    override def closeResult(value: (A, B)): Unit =
      if value != null then
        first.closeResult(value._1)
        second.closeResult(value._2)

  given [K, V](using key: Codec[K], item: Codec[V]): Codec[Map[K, V]] with
    private val fields = key.signature + item.signature
    private val entry = s"{$fields}"
    val signature =
      require(
        key.signature.length == 1 && Signature.basic.contains(
          key.signature.head
        ),
        s"Invalid dictionary key signature: ${key.signature}"
      )
      "a" + entry
    def write(out: Output, values: Map[K, V]): Unit =
      out.container('a', entry) {
        values.foreach { (k, v) =>
          out.container('e', fields) {
            key.write(out, k)
            item.write(out, v)
          }
        }
      }
    def decode(in: Input): Map[K, V] =
      in.container('a', entry) {
        var result = Map.empty[K, V]
        val handles =
          if key.signature == "h" then scala.collection.mutable.Set.empty[Int]
          else null
        while !in.end do
          in.container('e', fields) {
            val k =
              if handles == null then key.read(in)
              else
                val fd = in.number('h').toInt
                if !handles.add(fd) then
                  throw new DecodingFailure("Duplicate dictionary key")
                MessageFDs.read(fd).asInstanceOf[K]
            if result.contains(k) then
              throw new DecodingFailure("Duplicate dictionary key")
            result = result.updated(k, item.read(in))
          }
        result
      }
    override def closeResult(values: Map[K, V]): Unit =
      if values != null then
        values.foreach { (k, v) =>
          key.closeResult(k)
          item.closeResult(v)
        }

  private[scbus] def untyped[A](codec: Codec[A]): Codec[Any] =
    codec.asInstanceOf[Codec[Any]]

final class Arguments[A] private[scbus] (
    private[scbus] val codecs: Vector[Codec[Any]],
    private[scbus] val unpack: A => Vector[Any],
    private[scbus] val pack: Vector[Any] => A
):
  private val fieldsSignature = this.codecs.iterator.map(_.signature).mkString
  def signature: String = this.fieldsSignature
  private[scbus] def closeResult(value: A): Unit =
    if value != null then
      this.codecs.iterator.zip(this.unpack(value).iterator).foreach {
        (codec, field) => codec.closeResult(field)
      }

  private[scbus] def encode(value: A): Encoded = out =>
    val fields = this.unpack(value)
    if fields.size != this.codecs.size then
      throw DBusException(
        DBusError.Encoding(
          s"Expected ${this.codecs.size} arguments, received ${fields.size}"
        )
      )
    var i = 0
    while i < fields.size do
      codecs(i).write(out, fields(i))
      i += 1

  private[scbus] def decode(body: Handle): A =
    val in = new MessageInput(body)
    val actual = in.signature
    if actual != signature then
      throw new DecodingFailure(s"Expected ($signature), received ($actual)")
    decodeFields(in)

  private[scbus] def decodeFields(in: Input): A =
    if codecs.isEmpty then pack(Vector.empty)
    else
      val values = Vector.newBuilder[Any]
      var index = 0
      while index < codecs.length do
        values += codecs(index).read(in)
        index += 1
      pack(values.result())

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
  given Codec[UInt32] =
    Codec.number[UInt32]('u')(_.value)(v => UInt32(v & 0xffffffffL))

final case class UInt8(value: Int):
  require(this.value >= 0 && this.value <= 255, s"Out of range: ${this.value}")

object UInt8:
  given Codec[UInt8] =
    Codec.number[UInt8]('y')(_.value.toLong)(v => UInt8(v.toInt & 255))

final case class UInt16(value: Int):
  require(
    this.value >= 0 && this.value <= 65535,
    s"Out of range: ${this.value}"
  )

object UInt16:
  given Codec[UInt16] =
    Codec.number[UInt16]('q')(_.value.toLong)(v => UInt16(v.toInt & 65535))

final case class UInt64(value: BigInt):
  require(
    this.value >= 0 && this.value.bitLength <= 64,
    s"Out of range: ${this.value}"
  )

object UInt64:
  given Codec[UInt64] = Codec.number[UInt64]('t')(_.value.toLong)(v =>
    UInt64(if v >= 0 then BigInt(v) else BigInt(v & Long.MaxValue).setBit(63))
  )
