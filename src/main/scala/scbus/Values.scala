package scbus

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

/** Separate D-Bus output arguments. An ordinary tuple remains one struct. */
final case class DBusResults[T <: Tuple](values: T)
