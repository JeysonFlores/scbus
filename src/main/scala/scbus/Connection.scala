package scbus

import scala.collection.mutable
import scala.scalanative.unsafe.{CString, CUnsignedInt, Zone, stackalloc}
import scala.scalanative.unsigned.UnsignedRichInt
import scala.util.control.NonFatal
import zio.{
  Runtime,
  RuntimeFlag,
  RuntimeFlags,
  Scope,
  Unsafe,
  ZEnvironment,
  ZIO,
  ZIOAppDefault
}

trait Registration extends AutoCloseable

enum NameEvent:
  case Appeared(owner: UniqueName)
  case Vanished

enum DisconnectReason:
  case LocalClose
  case ConnectionLost

/** Opens connections that close with the application's ZIO scope. */
final class DBusApplication private[scbus] (
    runtime: Runtime[Any],
    scope: Scope,
    allowZIODebug: Boolean
):
  def openSession(): Connection = this.open(system = false)
  def openSystem(): Connection = this.open(system = true)

  private def open(system: Boolean): Connection =
    Unsafe.unsafe { implicit unsafe =>
      this.runtime.unsafe
        .run(
          ZIO
            .acquireRelease(
              ZIO
                .attempt(
                  Connection
                    .open(system, this.runtime, this.scope, this.allowZIODebug)
                )
            )(connection => ZIO.attemptBlocking(connection.close()).ignore)
            .provideEnvironment(ZEnvironment(this.scope))
        )
        .getOrThrowFiberFailure()
    }

object DBusApplication:
  /** Open an application with low-overhead handler dispatch. */
  def scoped: ZIO[Scope, Nothing, DBusApplication] =
    this.scoped(allowZIODebug = false)

  /** Allow incoming method and property handlers on this application's
    * connections to appear in ZIO fiber dumps when root tracking is enabled.
    * Enabling this can increase heap usage under sustained traffic.
    */
  def scoped(allowZIODebug: Boolean): ZIO[Scope, Nothing, DBusApplication] =
    for
      runtime <- ZIO.runtime[Any]
      scope <- ZIO.scope
    yield new DBusApplication(runtime, scope, allowZIODebug)

trait DBusApp extends ZIOAppDefault:
  /** Override to allow ZIO fiber dumps to include D-Bus handlers. */
  protected def allowZIODebug: Boolean = false

  def start(app: DBusApplication): Unit

  final def run = ZIO.scoped {
    DBusApplication
      .scoped(this.allowZIODebug)
      .flatMap(app => ZIO.attemptBlocking(this.start(app)) *> ZIO.never)
  }

private[scbus] object Connection:
  val propertiesChanged = Signal.of(
    "PropertiesChanged",
    Arguments.fields(
      Vector(
        Codec.untyped(summon[Codec[String]]),
        Codec.untyped(summon[Codec[Map[String, Variant]]]),
        Codec.untyped(summon[Codec[Vector[String]]])
      )
    )
  )

  def open(
      system: Boolean,
      runtime: Runtime[Any],
      scope: Scope,
      allowZIODebug: Boolean = false
  ): Connection =
    val handle = Zone {
      val problem = stackalloc[CString]()
      !problem = null
      val result = Native.scbus_open(if system then 1 else 0, problem)
      if result == null then
        throw DBusException(DBusError.Transport(NativeValue.take(!problem)))
      result
    }
    val connection = new Connection(handle, runtime, scope, allowZIODebug)
    connection.startPolling()
    connection

final class Connection private (
    handle: Handle,
    runtime: Runtime[Any],
    scope: Scope,
    allowZIODebug: Boolean
) extends AutoCloseable:
  import NativeValue.{child, cstring, mapChildren, release, take, text, tuple}

  private val gate = new Object
  private var open = true
  private val exports = mutable.Map.empty[(String, String), Export]
  private val subscriptions = mutable.Map.empty[CUnsignedInt, Listener[?]]
  private val watches = mutable.Map.empty[CUnsignedInt, Listener[String]]
  private val disconnectHandlers =
    mutable.Map.empty[AnyRef, DisconnectReason => Unit]
  private val names = mutable.Set.empty[String]
  private val timeoutMillis = 5000
  private val daemon = ObjectAddress(
    WellKnownName.literal("org.freedesktop.DBus"),
    ObjectPath.literal("/org/freedesktop/DBus")
  )

  private case class Export(
      id: CUnsignedInt,
      service: DBusInterface,
      definition: InterfaceDef[DBusInterface],
      token: AnyRef
  )

  private final class Listener[A](
      signal: Signal[A],
      callback: A => Unit,
      watch: Boolean = false
  ) extends Registration:
    private val pending = mutable.Queue.empty[(A, MessageFDs)]
    private var active = true
    private var draining = false
    var id: CUnsignedInt = 0.toUInt

    def offer(event: Handle): Unit =
      val incoming = Native.scbus_event_fds(event)
      val lists = if incoming == null then null else new MessageFDs(incoming)
      var queued = false
      try
        val value = MessageFDs.usingLists(lists)(
          this.signal.arguments.decode(Native.scbus_event_body(event))
        )
        // Queue only decoded resources, not the entire sender's FD list.
        if lists != null then lists.releaseIncoming()
        this.synchronized {
          if this.active then
            if this.pending.size >= 1024 then
              System.err.println(
                s"scbus: signal subscription overflow for ${this.signal.name}; dropping event"
              )
            else
              this.pending.enqueue((value, lists))
              queued = true
            if !this.draining && this.pending.nonEmpty then
              this.draining = true
              Connection.this.fork(ZIO.attemptBlocking(this.drain()).ignore)
        }
      finally if !queued && lists != null then lists.close()

    private def drain(): Unit =
      var next = this.takeNext()
      while next.nonEmpty do
        val (value, lists) = next.get
        try this.callback(value)
        catch
          case NonFatal(error) =>
            System.err.println(s"scbus: signal handler failed: $error")
        finally if lists != null then lists.close()
        next = this.takeNext()

    // Reset the drain flag under the same lock as enqueue so an arrival can start a new drain.
    private def takeNext(): Option[(A, MessageFDs)] = this.synchronized {
      if this.active && this.pending.nonEmpty then Some(this.pending.dequeue())
      else
        this.draining = false
        None
    }

    def deactivate(): Unit = this.synchronized {
      this.active = false
      this.pending.foreach { (_, lists) => if lists != null then lists.close() }
      this.pending.clear()
    }

    def close(): Unit =
      this.deactivate()
      Connection.this.gate.synchronized {
        if this.watch then
          if Connection.this.watches.remove(this.id).isDefined then
            Native.g_bus_unwatch_name(this.id)
        else if Connection.this.subscriptions
            .remove(this.id)
            .isDefined && Connection.this.open
        then Native.scbus_unsubscribe(Connection.this.handle, this.id)
      }

  private def requireOpen(): Unit =
    if !this.open || Native.scbus_closed(this.handle) != 0 then
      throw DBusException(DBusError.Disconnected("The connection is closed"))

  private val hideDispatchRoots =
    !this.allowZIODebug && RuntimeFlags.fiberRoots(this.runtime.runtimeFlags)

  private lazy val untrackedRuntime = Runtime(
    this.runtime.environment,
    this.runtime.fiberRefs,
    RuntimeFlags.disable(this.runtime.runtimeFlags)(RuntimeFlag.FiberRoots)
  )

  private def forkDispatch(effect: ZIO[Any, Nothing, Unit]): Unit =
    if this.hideDispatchRoots then
      // Skip root registration for both the launcher and the scoped child.
      // Restore tracking inside the child for fibers started by user code.
      this.fork(
        effect.withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.FiberRoots)),
        this.untrackedRuntime
      )
    else this.fork(effect)

  private def fork(
      effect: ZIO[Any, Nothing, Unit],
      launcher: Runtime[Any] = this.runtime
  ): Unit =
    Unsafe.unsafe { implicit unsafe =>
      launcher.unsafe.fork(effect.forkIn(this.scope).unit)
      ()
    }

  // Retain the handle under the gate so the operation can run while close releases the owner's reference.
  private def withHandle[A](use: Handle => A): A =
    this.gate.synchronized {
      this.requireOpen()
      Native.scbus_ref(this.handle)
    }
    try use(this.handle)
    finally Native.scbus_unref(this.handle)

  private def startPolling(): Unit =
    // One cancelable child for the lifetime of the poller. Forking on each
    // iteration retains completed children in ZIO's Scala Native child set.
    var cancelled = false

    def pollLoop(): Unit =
      val retained = this.gate.synchronized {
        if this.open && !cancelled then
          Native.scbus_ref(this.handle)
          true
        else false
      }
      if retained then
        try
          while this.gate.synchronized(this.open && !cancelled) do
            try this.pollOnce()
            catch
              case NonFatal(error) =>
                System.err.println(s"scbus: dispatch failed: $error")
        finally Native.scbus_unref(this.handle)

    this.fork(
      ZIO
        .attemptBlockingCancelable(pollLoop())(ZIO.succeed {
          this.gate.synchronized {
            // A wakeup alone would let the next iteration block again.
            cancelled = true
            if this.open then Native.scbus_wake(this.handle)
          }
        })
        .orDie
    )

  private def pollOnce(): Unit =
    val event = Native.scbus_poll(this.handle)
    if event != null then
      val subscription = Native.scbus_event_subscription(event)
      val isWatch = Native.scbus_event_is_watch(event) != 0
      if isWatch || subscription != 0.toUInt then
        try
          val listener = this.gate.synchronized {
            if isWatch then this.watches.get(subscription)
            else this.subscriptions.get(subscription)
          }
          listener.foreach(_.offer(event))
        finally Native.scbus_event_free(event)
      else
        this.forkDispatch(
          ZIO.scoped(
            ZIO
              .acquireRelease(ZIO.succeed(event))(value =>
                ZIO.succeed(Native.scbus_event_free(value))
              )
              .flatMap(this.dispatch)
          )
        )
    else if Native.scbus_closed(this.handle) != 0 then
      this.shutdown(DisconnectReason.ConnectionLost)

  private def dispatch(event: Handle): ZIO[Any, Nothing, Unit] =
    var lists: MessageFDs = null
    ZIO
      .attempt {
        val path = text(Native.scbus_event_path(event))
        val interface = text(Native.scbus_event_interface(event))
        val member = text(Native.scbus_event_member(event))
        val body = Native.scbus_event_body(event)
        val isPropertyCall = interface == "org.freedesktop.DBus.Properties"
        val targetInterface =
          if isPropertyCall then child(body, 0)(summon[Codec[String]].read)
          else interface
        val entry = this.gate
          .synchronized(this.exports.get((path, targetInterface)))
          .getOrElse(
            throw DBusException(
              DBusError.Remote(
                "org.freedesktop.DBus.Error.UnknownInterface",
                targetInterface
              )
            )
          )
        if isPropertyCall then
          lists = new MessageFDs(Native.scbus_event_fds(event))
          ZIO.attemptBlocking(this.propertyCall(entry, member, body, lists))
        else
          val method = entry.definition.methods
            .find(_.name == member)
            .getOrElse(
              throw DBusException(
                DBusError
                  .Remote("org.freedesktop.DBus.Error.UnknownMethod", member)
              )
            )
          if MessageFDs.possible(method.input.signature) || MessageFDs.possible(
              method.output.signature
            )
          then
            lists = new MessageFDs(Native.scbus_event_fds(event), server = true)
          method.invoke(
            entry.service,
            UniqueName.literal(text(Native.scbus_event_sender(event))),
            body,
            lists
          )
      }
      .flatten
      .foldZIO(
        error => ZIO.succeed(this.replyError(event, error)),
        body =>
          ZIO.succeed {
            release(body) { value =>
              val outgoing = if lists == null then null else lists.outgoing
              if outgoing != null && !this.supportsUnixFileDescriptors then
                this.replyError(
                  event,
                  DBusException(
                    DBusError.Transport("UnixFD passing was not negotiated")
                  )
                )
              else Native.scbus_reply(event, value, outgoing)
            }
          }
      )
      .ensuring(ZIO.succeed { if lists != null then lists.close() })

  private def replyError(event: Handle, error: Throwable): Unit =
    val (name, message) = error match
      case failure: DecodingFailure =>
        ("org.freedesktop.DBus.Error.InvalidArgs", failure.getMessage)
      case dbus: DBusException =>
        dbus.error match
          case DBusError.Remote(name, message) => (name, message)
          case DBusError.Decoding(message) =>
            ("org.freedesktop.DBus.Error.InvalidArgs", message)
          case other => ("org.freedesktop.DBus.Error.Failed", other.toString)
      case other =>
        (
          "org.freedesktop.DBus.Error.Failed",
          Option(other.getMessage).getOrElse(other.toString)
        )
    Zone {
      Native.scbus_error(
        event,
        cstring(
          if Names.validInterface(name) then name
          else "org.freedesktop.DBus.Error.Failed"
        ),
        cstring(Option(message).getOrElse("").replace('\u0000', ' '))
      )
    }

  private def propertyCall(
      entry: Export,
      member: String,
      body: Handle,
      lists: MessageFDs
  ): Handle =
    def property: Property[DBusInterface] =
      val name = child(body, 1)(summon[Codec[String]].read)
      entry.definition.properties.find(_.name == name).getOrElse {
        throw DBusException(
          DBusError.Remote("org.freedesktop.DBus.Error.UnknownProperty", name)
        )
      }

    member match
      case "Get" =>
        val field = property
        val value = field.get.get.apply(entry.service)
        release(MessageFDs.usingLists(lists)(field.codec.encode(value))) {
          encoded =>
            tuple(1)(_ =>
              Native.g_variant_ref_sink(Native.g_variant_new_variant(encoded))
            )
        }
      case "Set" =>
        val field = property
        child(body, 2) { variant =>
          child(variant, 0) { value =>
            val decoded = MessageFDs.usingLists(lists)(field.codec.read(value))
            field.set.get.apply(entry.service, decoded)
            lists.transfer()
          }
        }
        Arguments.empty.encode(())
      case "GetAll" =>
        val builder = Native.scbus_dict_new()
        try
          entry.definition.properties.foreach { field =>
            field.get.foreach { getter =>
              val value = getter(entry.service)
              release(MessageFDs.usingLists(lists)(field.codec.encode(value))) {
                encoded =>
                  Zone {
                    Native.scbus_dict_add(builder, cstring(field.name), encoded)
                  }
              }
            }
          }
          tuple(1)(_ =>
            Native.g_variant_ref_sink(Native.g_variant_builder_end(builder))
          )
        finally Native.g_variant_builder_unref(builder)
      case _ =>
        throw DBusException(
          DBusError.Remote("org.freedesktop.DBus.Error.UnknownMethod", member)
        )

  /** Delivers the initial owner (or Vanished), then ordered ownership changes.
    */
  def watchName(
      name: WellKnownName
  )(callback: NameEvent => Unit): Registration =
    this.gate.synchronized {
      this.requireOpen()
      val listener = new Listener[String](
        Signal[String]("NameOwnerChanged"),
        owner =>
          callback(
            if owner.isEmpty then NameEvent.Vanished
            else NameEvent.Appeared(UniqueName.literal(owner))
          ),
        watch = true
      )
      listener.id = Zone {
        Native.scbus_watch(this.handle, cstring(name.value))
      }
      this.watches(listener.id) = listener
      listener
    }

  /** Invoked once, outside the connection lock, on local close or bus loss. */
  def onDisconnected(callback: DisconnectReason => Unit): Registration =
    this.gate.synchronized {
      this.requireOpen()
      val key = new Object
      this.disconnectHandlers(key) = callback
      new Registration:
        def close(): Unit = Connection.this.gate.synchronized {
          Connection.this.disconnectHandlers.remove(key)
          ()
        }
    }

  def claimName(name: WellKnownName): Registration =
    this.gate.synchronized {
      this.requireOpen()
      if this.names.contains(name.value) then
        throw DBusException(
          DBusError.Lifecycle(s"Name already claimed: ${name.value}")
        )
      val result = this.call(
        this.daemon,
        "org.freedesktop.DBus",
        "RequestName",
        Arguments.pair[String, UInt32],
        (name.value, UInt32(4)),
        Arguments.one[UInt32]
      )
      if result.value != 1 then
        throw DBusException(
          DBusError.Lifecycle(s"Could not claim ${name.value}")
        )
      this.names += name.value
    }
    new Registration:
      private var closed = false

      def close(): Unit = Connection.this.gate.synchronized {
        if !closed && Connection.this.names.remove(name.value) then
          closed = true
          if Connection.this.open && Native.scbus_closed(
              Connection.this.handle
            ) == 0
          then
            Connection.this.call(
              Connection.this.daemon,
              "org.freedesktop.DBus",
              "ReleaseName",
              Arguments.one[String],
              name.value,
              Arguments.one[UInt32]
            )
            ()
      }

  def `export`[A <: DBusInterface](path: ObjectPath, service: A)(using
      definition: InterfaceDef[A]
  ): Registration =
    this.exportObject(path, ExportBinding(service, definition))

  /** Exports several interfaces at one path. Closing the registration removes
    * the interfaces added by this call.
    */
  def exportObject(
      path: ObjectPath,
      bindings: ExportBinding[?]*
  ): Registration =
    require(
      bindings.nonEmpty,
      "An exported object needs at least one interface"
    )
    val entries = bindings.toVector.map(_.erased)
    require(
      entries.map(_._2.name).distinct.size == entries.size,
      "Duplicate interfaces on exported object"
    )
    // One service instance has one attachment, even when it supplies several interfaces.
    val grouped = entries.foldLeft(
      Vector.empty[
        (DBusInterface, Vector[(DBusInterface, InterfaceDef[DBusInterface])])
      ]
    ) { (groups, entry) =>
      val index = groups.indexWhere(group => group._1 eq entry._1)
      if index < 0 then groups :+ (entry._1 -> Vector(entry))
      else groups.updated(index, entry._1 -> (groups(index)._2 :+ entry))
    }
    val token = new Object
    val registered = mutable.ArrayBuffer.empty[((String, String), CUnsignedInt)]
    val attached = mutable.ArrayBuffer.empty[DBusInterface]
    this.gate.synchronized {
      this.requireOpen()
      if entries.exists { (_, definition) =>
          this.exports.contains((path.value, definition.name))
        }
      then
        throw DBusException(
          DBusError.Lifecycle(s"Interface already exported at ${path.value}")
        )
      try
        grouped.foreach { (service, interfaces) =>
          val signalEntries = interfaces.flatMap { (_, definition) =>
            definition.signals.map(signal => (definition.name, signal))
          }
          val signalProperties = interfaces.flatMap { (_, definition) =>
            definition.signalProperties.map { binding =>
              (binding.field(service), definition.name, binding.declaration)
            }
          }
          require(
            signalProperties.map(_._1).distinct.size == signalProperties.size,
            "Each signal declaration must have its own signal property"
          )
          service.attach(
            new ObjectBinding(
              token,
              (name, payload) => {
                signalEntries.filter(_._2.name == name) match
                  case Vector((interface, signal)) =>
                    this.emitSignal(path, interface, signal, payload)
                  case Vector() =>
                    throw DBusException(
                      DBusError.Encoding(s"Unknown signal $name")
                    )
                  case _ =>
                    throw DBusException(
                      DBusError.Encoding(s"Ambiguous signal $name")
                    )
              },
              (field, args) =>
                val (_, interface, declaration) = signalProperties
                  .find(_._1 eq field)
                  .getOrElse(
                    throw DBusException(
                      DBusError.Encoding("Unknown signal property")
                    )
                  )
                val payload = args.productArity match
                  case 0 => ()
                  case 1 => args.productElement(0)
                  case _ => args
                this.emitSignal(path, interface, declaration, payload)
              ,
              (interface, name) =>
                val property = interfaces
                  .find(_._2.name == interface)
                  .flatMap(_._2.properties.find(_.name == name))
                  .getOrElse(
                    throw DBusException(
                      DBusError.Encoding(s"Unknown property $interface.$name")
                    )
                  )
                this.notifyProperty(path, interface, property, service)
            )
          )
          attached += service
        }
        entries.foreach { (service, definition) =>
          val id = Zone {
            val problem = stackalloc[CString]()
            !problem = null
            val registration = Native.scbus_register(
              this.handle,
              cstring(path.value),
              cstring(definition.xml(service)),
              problem
            )
            if registration == 0.toUInt then
              throw DBusException(DBusError.Transport(take(!problem)))
            registration
          }
          val key = (path.value, definition.name)
          registered += ((key, id))
          this.exports(key) = Export(id, service, definition, token)
        }
      catch
        case NonFatal(error) =>
          registered.foreach { (key, id) =>
            this.exports.remove(key)
            Native.scbus_unregister(this.handle, id)
          }
          attached.foreach(_.detach(token))
          throw error
    }
    new Registration:
      def close(): Unit = Connection.this.gate.synchronized {
        registered.foreach { (key, id) =>
          if Connection.this.exports.get(key).exists(_.id == id) then
            Connection.this.exports.remove(key)
            if Connection.this.open then
              Native.scbus_unregister(Connection.this.handle, id)
        }
        attached.foreach(_.detach(token))
        attached.clear()
        registered.clear()
      }

  /** Delivers signals in order for this subscription. A full queue drops new
    * arrivals. Closing discards queued signals and lets an in-flight callback
    * finish. Descriptors and variants are borrowed for the callback. Duplicate
    * them before retaining them.
    */
  def subscribe[A](
      address: ObjectAddress,
      interface: String,
      signal: Signal[A]
  )(callback: A => Unit): Registration = this.gate.synchronized {
    this.requireOpen()
    Names.interface(interface)
    val listener = new Listener(signal, callback)
    listener.id = Zone {
      Native.scbus_subscribe(
        this.handle,
        cstring(address.destination.value),
        cstring(address.path.value),
        cstring(interface),
        cstring(signal.name)
      )
    }
    this.subscriptions(listener.id) = listener
    listener
  }

  private def emitSignal(
      path: ObjectPath,
      interface: String,
      signal: Signal[?],
      value: Any
  ): Unit =
    val arguments = signal.arguments.asInstanceOf[Arguments[Any]]
    try
      MessageFDs.scoped() { lists =>
        release(MessageFDs.usingLists(lists)(arguments.encode(value))) { body =>
          this.withHandle { bus =>
            Zone {
              val problem = stackalloc[CString]()
              !problem = null
              if lists.outgoing != null && Native.scbus_supports_fds(bus) == 0
              then
                throw DBusException(
                  DBusError.Transport("UnixFD passing was not negotiated")
                )
              val sent = Native.scbus_emit(
                bus,
                cstring(path.value),
                cstring(interface),
                cstring(signal.name),
                body,
                lists.outgoing,
                problem
              )
              if sent == 0 then
                throw DBusException(DBusError.Transport(take(!problem)))
            }
          }
        }
      }
    catch
      case error: DBusException => throw error
      case NonFatal(error) =>
        throw DBusException(DBusError.Encoding(error.toString))

  private def notifyProperty(
      path: ObjectPath,
      interface: String,
      property: Property[DBusInterface],
      service: DBusInterface
  ): Unit =
    val signal = Connection.propertiesChanged
    val standard = "org.freedesktop.DBus.Properties"
    property.changePolicy match
      case ChangePolicy.Value =>
        val getter = property.get.getOrElse {
          throw DBusException(
            DBusError.Lifecycle(
              s"Property ${property.name} cannot publish a value"
            )
          )
        }
        val value = Variant(getter(service))(using property.codec)
        try
          this.emitSignal(
            path,
            standard,
            signal,
            Vector(interface, Map(property.name -> value), Vector.empty[String])
          )
        finally value.close()
      case ChangePolicy.Invalidates =>
        this.emitSignal(
          path,
          standard,
          signal,
          Vector(interface, Map.empty[String, Variant], Vector(property.name))
        )
      case ChangePolicy.Silent => ()
      case ChangePolicy.Constant =>
        throw DBusException(
          DBusError.Lifecycle(s"Property ${property.name} is declared constant")
        )

  /** Observes change notifications for a property. An invalidation tells the
    * caller to fetch the value again if needed. Duplicate borrowed descriptors
    * and variants to retain them after the callback.
    */
  def observeProperty[A: Codec](
      address: ObjectAddress,
      interface: String,
      property: String
  )(callback: PropertyChange[A] => Unit): Registration =
    this.subscribe(
      address,
      "org.freedesktop.DBus.Properties",
      Connection.propertiesChanged
    ) { arguments =>
      if arguments(0) == interface then
        val updated = arguments(1).asInstanceOf[Map[String, Variant]]
        val invalidated = arguments(2).asInstanceOf[Vector[String]]
        updated.get(property) match
          case Some(value) =>
            value.decode(summon[Codec[A]], transfer = false)(result =>
              callback(PropertyChange.Updated(result))
            )
          case None if invalidated.contains(property) =>
            callback(PropertyChange.Invalidated)
          case None => ()
    }

  /** True when this connection negotiated Unix FD transport.
    */
  def supportsUnixFileDescriptors: Boolean = this.gate.synchronized {
    this.open && Native.scbus_supports_fds(this.handle) != 0
  }

  def call[In, Out](
      address: ObjectAddress,
      interface: String,
      method: String,
      input: Arguments[In],
      value: In,
      output: Arguments[Out]
  ): Out =
    Names.interface(interface)
    Names.member(method)
    val lists =
      if MessageFDs.possible(input.signature) || MessageFDs.possible(
          output.signature
        )
      then new MessageFDs(null)
      else null
    try
      release(MessageFDs.usingLists(lists)(input.encode(value))) { body =>
        DecodingFailure.expose {
          release(this.callNative(address, interface, method, body, lists)) {
            reply =>
              val result = MessageFDs.usingLists(lists)(output.decode(reply))
              if lists != null then lists.transfer()
              result
          }
        }
      }
    finally if lists != null then lists.close()

  private def callNative(
      address: ObjectAddress,
      interface: String,
      method: String,
      body: Handle,
      lists: MessageFDs
  ): Handle =
    this.withHandle { bus =>
      Zone {
        val problem = stackalloc[CString]()
        val remote = stackalloc[CString]()
        !problem = null
        !remote = null
        val incoming = if lists == null then null else stackalloc[Handle]()
        if incoming != null then !incoming = null
        if lists != null && lists.outgoing != null && Native.scbus_supports_fds(
            bus
          ) == 0
        then
          throw DBusException(
            DBusError.Transport("UnixFD passing was not negotiated")
          )
        val result = Native.scbus_call(
          bus,
          cstring(address.destination.value),
          cstring(address.path.value),
          cstring(interface),
          cstring(method),
          body,
          this.timeoutMillis,
          problem,
          remote,
          if lists == null then null else lists.outgoing,
          incoming
        )
        if lists != null then lists.incoming = !incoming
        if result == null then
          val message = take(!problem)
          val name = take(!remote)
          val error =
            if Native.scbus_closed(bus) != 0 then
              DBusError.Disconnected(message)
            else if name == "org.freedesktop.DBus.Error.NoReply" || name == "org.freedesktop.DBus.Error.Timeout"
              || message == "Timeout was reached"
            then DBusError.Timeout(message)
            else if name.nonEmpty then DBusError.Remote(name, message)
            else DBusError.Transport(message)
          throw DBusException(error)
        result
      }
    }

  def get[A: Codec](
      address: ObjectAddress,
      interface: String,
      property: String
  ): A =
    val snapshot = this.call(
      address,
      "org.freedesktop.DBus.Properties",
      "Get",
      Arguments.pair[String, String],
      (interface, property),
      Arguments.one[Variant]
    )
    try snapshot.as[A]
    finally snapshot.close()

  def set[A: Codec](
      address: ObjectAddress,
      interface: String,
      property: String,
      value: A
  ): Unit =
    val fields = Arguments.fields(
      Vector(
        Codec.untyped(summon[Codec[String]]),
        Codec.untyped(summon[Codec[String]]),
        Codec.untyped(summon[Codec[Variant]])
      )
    )
    val snapshot = Variant(value)
    try
      this.call(
        address,
        "org.freedesktop.DBus.Properties",
        "Set",
        fields,
        Vector(interface, property, snapshot),
        Arguments.empty
      )
    finally snapshot.close()

  /** The caller owns the returned snapshots. Close FD-bearing values. */
  def getAll(address: ObjectAddress, interface: String): Map[String, Variant] =
    this.call(
      address,
      "org.freedesktop.DBus.Properties",
      "GetAll",
      Arguments.one[String],
      interface,
      Arguments.one[Map[String, Variant]]
    )

  /** Calls a method with runtime-typed arguments. Each `Variant` contributes
    * its contained wire type as one argument. Close FD-bearing results.
    */
  def callDynamic(
      address: ObjectAddress,
      interface: String,
      method: String,
      arguments: Vector[Variant]
  ): Vector[Variant] =
    Names.interface(interface)
    Names.member(method)
    // Each argument contributes at least one ASCII byte to the wire signature.
    if arguments.size > Signature.maxBytes ||
        arguments.iterator.map(_.signature.value.length).sum > Signature.maxBytes
    then
      throw DBusException(
        DBusError.Encoding("D-Bus signatures are limited to 255 bytes")
      )
    MessageFDs.scoped() { lists =>
      release(
        MessageFDs.usingLists(lists)(
          tuple(arguments.size)(i => arguments(i).encodeValue())
        )
      ) { body =>
        release(this.callNative(address, interface, method, body, lists)) {
          reply =>
            val result = DecodingFailure.expose(
              MessageFDs.usingLists(lists)(
                mapChildren(reply)(Variant.fromNative)
              )
            )
            lists.transfer()
            result
        }
      }
    }

  def async[A](operation: => A, reply: Reply[A]): Unit =
    val effect = ZIO
      .attemptBlocking(operation)
      .fold(
        {
          case error: DBusException => reply.failed(error.error)
          case error => reply.failed(DBusError.Transport(error.toString))
        },
        reply.succeeded
      )
      .catchAllCause { cause =>
        ZIO.succeed(System.err.println(s"scbus: reply callback failed: $cause"))
      }
    this.fork(effect)

  def introspect(address: ObjectAddress): String =
    this.call(
      address,
      "org.freedesktop.DBus.Introspectable",
      "Introspect",
      Arguments.empty,
      (),
      Arguments.one[String]
    )

  override def close(): Unit = this.shutdown(DisconnectReason.LocalClose)

  private def shutdown(reason: DisconnectReason): Unit =
    val handlers = this.gate.synchronized {
      if !this.open then return
      this.open = false
      this.watches.foreach { (id, listener) =>
        listener.deactivate()
        Native.g_bus_unwatch_name(id)
      }
      this.watches.clear()
      this.subscriptions.foreach { (id, listener) =>
        listener.deactivate()
        Native.scbus_unsubscribe(this.handle, id)
      }
      this.subscriptions.clear()
      this.exports.values.foreach { entry =>
        entry.service.detach(entry.token)
        Native.scbus_unregister(this.handle, entry.id)
      }
      this.exports.clear()
      this.names.clear()
      Native.scbus_close(this.handle)
      val callbacks = this.disconnectHandlers.values.toVector
      this.disconnectHandlers.clear()
      callbacks
    }
    handlers.foreach { callback =>
      try callback(reason)
      catch
        case NonFatal(error) =>
          System.err.println(s"scbus: disconnect handler failed: $error")
    }

final case class ExportBinding[A <: DBusInterface](
    service: A,
    definition: InterfaceDef[A]
):
  private[scbus] def erased: (DBusInterface, InterfaceDef[DBusInterface]) =
    (this.service, this.definition.asInstanceOf[InterfaceDef[DBusInterface]])
