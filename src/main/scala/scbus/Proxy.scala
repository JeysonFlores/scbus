package scbus

import scala.collection.mutable
import scala.util.control.NonFatal

/** Library implementation of the statically derived client view. */
final class RemoteProxy private[scbus] (
    connection: Connection,
    address: ObjectAddress,
    interface: String,
    operations: Map[String, (RemoteProxy, Seq[Any]) => Any]
) extends Registration,
      Selectable:
  private val subscriptions = mutable.ArrayBuffer.empty[Registration]
  private var closed = false

  private[scbus] def add(registration: Registration): Unit = this.synchronized {
    if this.closed then
      registration.close()
      throw DBusException(DBusError.Lifecycle("The proxy is closed"))
    this.subscriptions += registration
  }

  private[scbus] def requireOpen(): Unit = this.synchronized {
    if this.closed then
      throw DBusException(DBusError.Lifecycle("The proxy is closed"))
  }

  def selectDynamic(name: String): Any = this.applyDynamic(name)()

  def applyDynamic(name: String)(arguments: Any*): Any =
    this.operations.getOrElse(
      name,
      throw DBusException(DBusError.Lifecycle(s"Unknown proxy operation $name"))
    )(this, arguments)

  private[scbus] def call(method: Method[?], arguments: Seq[Any]): Any =
    this.requireOpen()
    this.connection.call(
      this.address,
      this.interface,
      method.name,
      method.input.asInstanceOf[Arguments[Vector[Any]]],
      arguments.toVector,
      method.output.asInstanceOf[Arguments[Any]]
    )

  private[scbus] def get(property: Property[?]): Any =
    this.requireOpen()
    this.connection.get[Any](this.address, this.interface, property.name)(using
      property.codec
    )

  private[scbus] def set(property: Property[?], value: Any): Unit =
    this.requireOpen()
    this.connection
      .set[Any](this.address, this.interface, property.name, value)(using
        property.codec
      )

  private[scbus] def async(operation: => Any, callback: Any): Unit =
    this.connection.async(operation, callback.asInstanceOf[Reply[Any]])

  private[scbus] def listen(signal: Signal[?])(callback: Any => Unit): Unit =
    this.add(
      this.connection.subscribe(
        this.address,
        this.interface,
        signal.asInstanceOf[Signal[Any]]
      )(callback)
    )

  override def close(): Unit =
    val active = this.synchronized {
      this.closed = true
      val result = this.subscriptions.toVector
      this.subscriptions.clear()
      result
    }
    active.reverseIterator.foreach(_.close())

/** Library implementation of the statically derived signal registration view.
  */
final class SignalListeners private[scbus] (
    proxy: RemoteProxy,
    signals: Map[String, (Signal[?], (Any, Tuple) => Unit)]
) extends Selectable:
  def applyDynamic(name: String)(arguments: Any*): Any =
    val (signal, invoke) = this.signals(name)
    val callback = arguments.head
    this.proxy.listen(signal) { body =>
      val args = signal.arguments.codecs.size match
        case 0 => EmptyTuple
        case 1 => Tuple1(body)
        case _ => body.asInstanceOf[Tuple]
      invoke(callback, args)
    }

final class ProxyBuilder[
    Client <: RemoteProxy,
    Listeners <: SignalListeners
] private[scbus] (
    connection: Connection,
    address: ObjectAddress,
    definition: InterfaceDef[?],
    operations: Map[String, (RemoteProxy, Seq[Any]) => Any],
    callbacks: Map[String, (Signal[?], (Any, Tuple) => Unit)]
):
  def apply(configure: Listeners => Unit): Client =
    val proxy =
      new RemoteProxy(
        this.connection,
        this.address,
        this.definition.name,
        this.operations
      )
    try
      configure(
        new SignalListeners(proxy, this.callbacks).asInstanceOf[Listeners]
      )
      proxy.asInstanceOf[Client]
    catch
      case NonFatal(error) =>
        proxy.close()
        throw error

  def apply(): Client = this.apply(_ => ())

object ProxyBuilder:
  def derived[Client <: RemoteProxy, Listeners <: SignalListeners](
      connection: Connection,
      address: ObjectAddress,
      definition: InterfaceDef[?],
      operations: Map[String, (RemoteProxy, Seq[Any]) => Any],
      callbacks: Map[String, (Signal[?], (Any, Tuple) => Unit)]
  ): ProxyBuilder[Client, Listeners] =
    new ProxyBuilder(connection, address, definition, operations, callbacks)

extension (connection: Connection)
  /** Builds a typed client view from the contract. Subscriptions configured
    * through its builder are released when the resulting proxy closes.
    */
  transparent inline def buildProxy[A <: DBusInterface](
      address: ObjectAddress
  ): Any =
    ${ ContractDerivation.proxy[A]('connection, 'address) }
