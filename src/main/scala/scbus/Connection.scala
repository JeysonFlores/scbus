package scbus

import scala.collection.mutable
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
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

/** Opens connections that close with the application's ZIO scope. */
final class DBusApplication private[scbus] (
    runtime: Runtime[Any],
    scope: Scope,
    allowZIODebug: Boolean
):
  def openSession(): Connection = open(system = false)
  def openSystem(): Connection = open(system = true)

  private def open(system: Boolean): Connection =
    Unsafe.unsafe { implicit unsafe =>
      runtime.unsafe
        .run(
          ZIO
            .acquireRelease(
              ZIO
                .attempt(Connection.open(system, runtime, scope, allowZIODebug))
            )(connection => ZIO.attemptBlocking(connection.close()).ignore)
            .provideEnvironment(ZEnvironment(scope))
        )
        .getOrThrowFiberFailure()
    }

object DBusApplication:
  /** Open an application with low-overhead handler dispatch. */
  def scoped: ZIO[Scope, Nothing, DBusApplication] =
    scoped(allowZIODebug = false)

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
      .scoped(allowZIODebug)
      .flatMap(app => ZIO.attemptBlocking(start(app)) *> ZIO.never)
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
  import NativeValue.*

  private val gate = new Object
  private var open = true
  private val exports = mutable.Map.empty[(String, String), Export]
  private val subscriptions = mutable.Map.empty[CUnsignedInt, Listener[?]]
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

  private final class Listener[A](signal: Signal[A], callback: A => Unit)
      extends Registration:
    private val pending = mutable.Queue.empty[A]
    private var active = true
    private var draining = false
    var id: CUnsignedInt = 0.toUInt

    def offer(body: Handle): Unit =
      val value = signal.arguments.decode(body)
      synchronized {
        if active then
          if pending.size >= 1024 then
            System.err.println(
              s"scbus: signal subscription overflow for ${signal.name}; dropping event"
            )
          else pending.enqueue(value)
          if !draining && pending.nonEmpty then
            draining = true
            fork(ZIO.attemptBlocking(drain()).ignore)
      }

    private def drain(): Unit =
      var next = takeNext()
      while next.nonEmpty do
        try callback(next.get)
        catch
          case NonFatal(error) =>
            System.err.println(s"scbus: signal handler failed: $error")
        next = takeNext()

    // Reset the drain flag under the same lock as enqueue so an arrival can start a new drain.
    private def takeNext(): Option[A] = synchronized {
      if active && pending.nonEmpty then Some(pending.dequeue())
      else
        draining = false
        None
    }

    def deactivate(): Unit = synchronized {
      active = false
      pending.clear()
    }

    def close(): Unit =
      deactivate()
      gate.synchronized {
        if subscriptions.remove(id).isDefined && open then
          Native.scbus_unsubscribe(handle, id)
      }

  private def requireOpen(): Unit =
    if !open || Native.scbus_closed(handle) != 0 then
      throw DBusException(DBusError.Disconnected("The connection is closed"))

  private val hideDispatchRoots =
    !allowZIODebug && RuntimeFlags.fiberRoots(runtime.runtimeFlags)

  private lazy val untrackedRuntime = Runtime(
    runtime.environment,
    runtime.fiberRefs,
    RuntimeFlags.disable(runtime.runtimeFlags)(RuntimeFlag.FiberRoots)
  )

  private def forkDispatch(effect: ZIO[Any, Nothing, Unit]): Unit =
    if hideDispatchRoots then
      // Skip root registration for both the launcher and the scoped child.
      // Restore tracking inside the child for fibers started by user code.
      fork(
        effect.withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.FiberRoots)),
        untrackedRuntime
      )
    else fork(effect)

  private def fork(
      effect: ZIO[Any, Nothing, Unit],
      launcher: Runtime[Any] = runtime
  ): Unit =
    Unsafe.unsafe { implicit unsafe =>
      launcher.unsafe.fork(effect.forkIn(scope).unit)
      ()
    }

  // Retain the handle under the gate so the operation can run while close releases the owner's reference.
  private def withHandle[A](use: Handle => A): A =
    gate.synchronized {
      requireOpen()
      Native.scbus_ref(handle)
    }
    try use(handle)
    finally Native.scbus_unref(handle)

  private def startPolling(): Unit =
    // One cancelable child for the lifetime of the poller. Forking on each
    // iteration retains completed children in ZIO's Scala Native child set.
    var cancelled = false

    def pollLoop(): Unit =
      val retained = gate.synchronized {
        if open && !cancelled then
          Native.scbus_ref(handle)
          true
        else false
      }
      if retained then
        try
          while gate.synchronized(open && !cancelled) do
            try pollOnce()
            catch
              case NonFatal(error) =>
                System.err.println(s"scbus: dispatch failed: $error")
        finally Native.scbus_unref(handle)

    fork(
      ZIO
        .attemptBlockingCancelable(pollLoop())(ZIO.succeed {
          gate.synchronized {
            // A wakeup alone would let the next iteration block again.
            cancelled = true
            if open then Native.scbus_wake(handle)
          }
        })
        .orDie
    )

  private def pollOnce(): Unit =
    val event = Native.scbus_poll(handle)
    if event != null then
      val subscription = Native.scbus_event_subscription(event)
      if subscription != 0.toUInt then
        try
          gate
            .synchronized(subscriptions.get(subscription))
            .foreach(_.offer(Native.scbus_event_body(event)))
        finally Native.scbus_event_free(event)
      else
        forkDispatch(
          ZIO.scoped(
            ZIO
              .acquireRelease(ZIO.succeed(event))(value =>
                ZIO.succeed(Native.scbus_event_free(value))
              )
              .flatMap(dispatch)
          )
        )

  private def dispatch(event: Handle): ZIO[Any, Nothing, Unit] =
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
        val entry = gate
          .synchronized(exports.get((path, targetInterface)))
          .getOrElse(
            throw DBusException(
              DBusError.Remote(
                "org.freedesktop.DBus.Error.UnknownInterface",
                targetInterface
              )
            )
          )
        if isPropertyCall then
          ZIO.attemptBlocking(propertyCall(entry, member, body))
        else
          entry.definition.methods
            .find(_.name == member)
            .getOrElse(
              throw DBusException(
                DBusError
                  .Remote("org.freedesktop.DBus.Error.UnknownMethod", member)
              )
            )
            .invoke(
              entry.service,
              UniqueName.literal(text(Native.scbus_event_sender(event))),
              body
            )
      }
      .flatten
      .foldZIO(
        error => ZIO.succeed(replyError(event, error)),
        body => ZIO.succeed(release(body)(Native.scbus_reply(event, _)))
      )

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
        cstring(Names.interface(name)),
        cstring(message.replace('\u0000', ' '))
      )
    }

  private def propertyCall(
      entry: Export,
      member: String,
      body: Handle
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
        release(field.codec.encode(value)) { encoded =>
          tuple(1)(_ =>
            Native.g_variant_ref_sink(Native.g_variant_new_variant(encoded))
          )
        }
      case "Set" =>
        val field = property
        child(body, 2) { variant =>
          child(variant, 0) { value =>
            field.set.get.apply(entry.service, field.codec.read(value))
          }
        }
        Arguments.empty.encode(())
      case "GetAll" =>
        val builder = Native.scbus_dict_new()
        try
          entry.definition.properties.foreach { field =>
            field.get.foreach { getter =>
              release(field.codec.encode(getter(entry.service))) { encoded =>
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

  def claimName(name: WellKnownName): Registration =
    gate.synchronized {
      requireOpen()
      if names.contains(name.value) then
        throw DBusException(
          DBusError.Lifecycle(s"Name already claimed: ${name.value}")
        )
      val result = call(
        daemon,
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
      names += name.value
    }
    new Registration:
      def close(): Unit = gate.synchronized {
        if names.remove(name.value) && open && Native.scbus_closed(handle) == 0
        then
          call(
            daemon,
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
    exportObject(path, ExportBinding(service, definition))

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
    gate.synchronized {
      requireOpen()
      if entries.exists { (_, definition) =>
          exports.contains((path.value, definition.name))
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
                    emitSignal(path, interface, signal, payload)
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
                emitSignal(path, interface, declaration, payload)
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
                notifyProperty(path, interface, property, service)
            )
          )
          attached += service
        }
        entries.foreach { (service, definition) =>
          val id = Zone {
            val problem = stackalloc[CString]()
            !problem = null
            val registration = Native.scbus_register(
              handle,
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
          exports(key) = Export(id, service, definition, token)
        }
      catch
        case NonFatal(error) =>
          registered.foreach { (key, id) =>
            exports.remove(key)
            Native.scbus_unregister(handle, id)
          }
          attached.foreach(_.detach(token))
          throw error
    }
    new Registration:
      def close(): Unit = gate.synchronized {
        registered.foreach { (key, id) =>
          if exports.get(key).exists(_.id == id) then
            exports.remove(key)
            if open then Native.scbus_unregister(handle, id)
        }
        attached.foreach(_.detach(token))
        attached.clear()
        registered.clear()
      }

  /** Delivers signals in order for this subscription. A full queue drops new
    * arrivals. Closing discards queued signals and lets an in-flight callback
    * finish.
    */
  def subscribe[A](
      address: ObjectAddress,
      interface: String,
      signal: Signal[A]
  )(callback: A => Unit): Registration = gate.synchronized {
    requireOpen()
    Names.interface(interface)
    val listener = new Listener(signal, callback)
    listener.id = Zone {
      Native.scbus_subscribe(
        handle,
        cstring(address.destination.value),
        cstring(address.path.value),
        cstring(interface),
        cstring(signal.name)
      )
    }
    subscriptions(listener.id) = listener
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
      release(arguments.encode(value)) { body =>
        withHandle { bus =>
          Zone {
            val problem = stackalloc[CString]()
            !problem = null
            val sent = Native.scbus_emit(
              bus,
              cstring(path.value),
              cstring(interface),
              cstring(signal.name),
              body,
              problem
            )
            if sent == 0 then
              throw DBusException(DBusError.Transport(take(!problem)))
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
        emitSignal(
          path,
          standard,
          signal,
          Vector(interface, Map(property.name -> value), Vector.empty[String])
        )
      case ChangePolicy.Invalidates =>
        emitSignal(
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
    * caller to fetch the value again if needed.
    */
  def observeProperty[A: Codec](
      address: ObjectAddress,
      interface: String,
      property: String
  )(callback: PropertyChange[A] => Unit): Registration =
    subscribe(
      address,
      "org.freedesktop.DBus.Properties",
      Connection.propertiesChanged
    ) { arguments =>
      if arguments(0) == interface then
        val updated = arguments(1).asInstanceOf[Map[String, Variant]]
        val invalidated = arguments(2).asInstanceOf[Vector[String]]
        updated.get(property) match
          case Some(value) => callback(PropertyChange.Updated(value.as[A]))
          case None if invalidated.contains(property) =>
            callback(PropertyChange.Invalidated)
          case None => ()
    }

  def supportsUnixFileDescriptors: Boolean = false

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
    release(input.encode(value)) { body =>
      DecodingFailure.expose(
        release(callNative(address, interface, method, body))(output.decode)
      )
    }

  private def callNative(
      address: ObjectAddress,
      interface: String,
      method: String,
      body: Handle
  ): Handle =
    withHandle { bus =>
      Zone {
        val problem = stackalloc[CString]()
        val remote = stackalloc[CString]()
        !problem = null
        !remote = null
        val result = Native.scbus_call(
          bus,
          cstring(address.destination.value),
          cstring(address.path.value),
          cstring(interface),
          cstring(method),
          body,
          timeoutMillis,
          problem,
          remote
        )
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
    release(Arguments.pair[String, String].encode((interface, property))) {
      body =>
        release(
          callNative(address, "org.freedesktop.DBus.Properties", "Get", body)
        ) { result =>
          if text(Native.g_variant_get_type_string(result)) != "(v)" then
            throw DBusException(
              DBusError.Decoding("Expected a property variant")
            )
          DecodingFailure.expose(
            child(result, 0)(variant =>
              child(variant, 0)(summon[Codec[A]].read)
            )
          )
        }
    }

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
    call(
      address,
      "org.freedesktop.DBus.Properties",
      "Set",
      fields,
      Vector(interface, property, Variant(value)),
      Arguments.empty
    )

  def getAll(address: ObjectAddress, interface: String): Map[String, Variant] =
    call(
      address,
      "org.freedesktop.DBus.Properties",
      "GetAll",
      Arguments.one[String],
      interface,
      Arguments.one[Map[String, Variant]]
    )

  /** Calls a method with runtime-typed arguments. Each `Variant` contributes
    * its contained wire type as one argument.
    */
  def callDynamic(
      address: ObjectAddress,
      interface: String,
      method: String,
      arguments: Vector[Variant]
  ): Vector[Variant] =
    Names.interface(interface)
    Names.member(method)
    release(tuple(arguments.size)(i => arguments(i).encodeValue())) { body =>
      release(callNative(address, interface, method, body)) { reply =>
        DecodingFailure.expose(mapChildren(reply)(Variant.fromNative))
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
    fork(effect)

  def introspect(address: ObjectAddress): String =
    call(
      address,
      "org.freedesktop.DBus.Introspectable",
      "Introspect",
      Arguments.empty,
      (),
      Arguments.one[String]
    )

  override def close(): Unit = gate.synchronized {
    if open then
      open = false
      subscriptions.foreach { (id, listener) =>
        listener.deactivate()
        Native.scbus_unsubscribe(handle, id)
      }
      subscriptions.clear()
      exports.values.foreach { entry =>
        entry.service.detach(entry.token)
        Native.scbus_unregister(handle, entry.id)
      }
      exports.clear()
      names.clear()
      Native.scbus_close(handle)
  }

final case class ExportBinding[A <: DBusInterface](
    service: A,
    definition: InterfaceDef[A]
):
  private[scbus] def erased: (DBusInterface, InterfaceDef[DBusInterface]) =
    (service, definition.asInstanceOf[InterfaceDef[DBusInterface]])
