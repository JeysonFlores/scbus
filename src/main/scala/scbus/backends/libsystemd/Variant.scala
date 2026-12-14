package scbus

import scala.collection.mutable

/** Immutable snapshot of one complete value. Only descriptor-bearing snapshots
  * require closing. Ordinary calls never allocate a snapshot.
  */
final class Variant private (
    val signature: Signature,
    private val tokens: Vector[Variant.Token],
    private val descriptors: Vector[UnixFD]
) extends AutoCloseable:
  private var closed = false

  override def close(): Unit = this.synchronized {
    if !closed && descriptors.nonEmpty then
      closed = true
      descriptors.foreach(_.close())
  }

  private def requireOpen(): Unit =
    if closed then throw new IllegalStateException("Closed descriptor variant")

  def duplicate(): Variant = this.synchronized {
    requireOpen()
    if descriptors.isEmpty then new Variant(signature, tokens, Vector.empty)
    else Variant.snapshot(signature)(this.replay)
  }

  def as[A](using codec: Codec[A]): A = decode(codec, transfer = true)(identity)

  private[scbus] def decode[A, B](codec: Codec[A], transfer: Boolean)(
      use: A => B
  ): B =
    MessageFDs.scoped() { scope =>
      val result = this.synchronized {
        requireOpen()
        DecodingFailure.expose {
          if codec.signature != signature.value then
            throw new DecodingFailure(
              s"Expected ${codec.signature}, received ${signature.value}"
            )
          MessageFDs.usingLists(scope)(codec.read(new Variant.Reader(tokens)))
        }
      }
      if transfer then scope.transfer()
      use(result)
    }

  private def replay(out: Output): Unit = this.synchronized {
    requireOpen()
    tokens.foreach { token =>
      token.t match
        case 'a' | 'r' | 'e' | 'v' => out.enter(token.t, token.text)
        case '/'                   => out.exit()
        case 's' | 'g' | 'o'       => out.string(token.t, token.text)
        case _                     => out.number(token.t, token.bits)
    }
  }

  private[scbus] def encodeValue(): Encoded = out =>
    if descriptors.nonEmpty then MessageFDs.trackResult(this)
    replay(out)

object Variant:
  // Container markers preserve empty arrays, nested variants and exact
  // signatures. No pointer into a received sd_bus_message escapes dispatch.
  private case class Token(t: Char, text: String = "", bits: Long = 0L)

  private class Reader(tokens: Vector[Token]) extends Input:
    private var index = 0
    private def next(t: Char): Token =
      val token = tokens(index)
      if token.t != t then throw new DecodingFailure("Invalid snapshot type")
      index += 1
      token
    def number(t: Char): Long = next(t).bits
    def string(t: Char): String = next(t).text
    def enter(t: Char, contents: String): Unit =
      if next(t).text != contents then
        throw new DecodingFailure("Invalid container signature")
    def exit(): Unit =
      next('/')
      ()
    def end: Boolean = index == tokens.size || tokens(index).t == '/'
    def peek(): (Char, String) = (tokens(index).t, tokens(index).text)

  private[scbus] def snapshot(signature: Signature)(write: Encoded): Variant =
    val tokens = Vector.newBuilder[Token]
    val copies = mutable.Map.empty[Int, UnixFD]
    val sink = new Output:
      def number(t: Char, bits: Long): Unit =
        val saved =
          if t != 'h' then bits
          else
            copies
              .getOrElseUpdate(
                bits.toInt, {
                  val fd = Transport.scbus_dup_fd(bits.toInt)
                  if fd < 0 then
                    throw DBusException(
                      DBusError.Encoding("Cannot duplicate UnixFD")
                    )
                  UnixFD.adopt(fd)
                }
              )
              .value
              .toLong
        tokens += Token(t, bits = saved)
      def string(t: Char, value: String): Unit =
        require(!value.contains('\u0000'), "D-Bus strings cannot contain NUL")
        tokens += Token(t, value)
      def enter(t: Char, contents: String): Unit = tokens += Token(t, contents)
      def exit(): Unit = tokens += Token('/')
    var complete = false
    try
      write(sink)
      val result =
        new Variant(signature, tokens.result(), copies.values.toVector)
      complete = true
      result
    finally if !complete then copies.values.foreach(_.close())

  def apply[A](value: A)(using codec: Codec[A]): Variant =
    snapshot(Signature.literal(codec.signature))(out => codec.write(out, value))

  private def copyOne(in: Input, out: Output): Unit =
    val (t, contents) = in.peek()
    t match
      case 'a' | 'r' | 'e' | 'v' =>
        in.container(t, contents) {
          out.container(t, contents) {
            while !in.end do copyOne(in, out)
          }
        }
      case 's' | 'g' | 'o' => out.string(t, in.string(t))
      case _               => out.number(t, in.number(t))

  private[scbus] def fromNative(in: Input): Variant =
    val (t, contents) = in.peek()
    val signature = t match
      case 'a' => "a" + contents
      case 'r' => s"($contents)"
      case _   => t.toString
    val result = snapshot(Signature.literal(signature))(out => copyOne(in, out))
    if result.descriptors.nonEmpty then MessageFDs.received(result)
    result

  given Codec[Variant] with
    val signature = "v"
    override def closeResult(value: Variant): Unit =
      if value != null then value.close()
    def write(out: Output, value: Variant): Unit =
      out.container('v', value.signature.value)(value.encodeValue()(out))
    def decode(in: Input): Variant =
      val (t, contents) = in.peek()
      if t != 'v' then throw new DecodingFailure("Expected variant")
      in.container('v', contents)(fromNative(in))
