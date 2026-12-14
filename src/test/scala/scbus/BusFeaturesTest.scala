package scbus

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.{CInt, stackalloc}
import scala.scalanative.unsigned.UnsignedRichInt
import zio.{Task, ZIO, ZIOAppDefault}

@DBusInterfaceName("org.example.Features")
trait TestFeatures extends DBusInterface:
  @DBusMethod def user(): DBusResults[(String, Int)]
  @DBusMethod def record(): (String, Int)
  @DBusMethod def echo(fds: Vector[UnixFD]): Task[DBusResults[(UnixFD, Int)]]
  @DBusMethod def reject(fd: UnixFD): Unit
  @DBusMethod def invalidError(): Unit
  @DBusMethod def brokenReply(fd: UnixFD): DBusResults[
    (UnixFD, String, Vector[Map[String, (UnixFD, Variant)]])
  ]
  @DBusMethod def relay(value: Variant): Variant
  @DBusProperty(access = PropertyAccess.ReadWrite)
  def writer: UnixFD
  @DBusProperty(access = PropertyAccess.ReadWrite)
  def writer_=(value: UnixFD): Unit
  @DBusProperty(access = PropertyAccess.ReadWrite)
  def boxed: Variant
  @DBusProperty(access = PropertyAccess.ReadWrite)
  def boxed_=(value: Variant): Unit
  final val delivered =
    this.DBusSignal[(UnixFD, Variant)](args = Array("direct", "boxed"))

/** Run with tests/bus-features.sh on an isolated session bus. */
object BusFeaturesTest extends ZIOAppDefault:
  private val name = WellKnownName.literal("org.example.Features")
  private val path = ObjectPath.literal("/org/example/features")

  private class Service extends TestFeatures:
    private var snapshot: Option[Variant] = None
    def boxed: Variant = this.synchronized { this.snapshot.get }
    def boxed_=(value: Variant): Unit = this.synchronized {
      this.snapshot.foreach(_.close())
      this.snapshot = Some(value)
    }
    private var stored: Option[UnixFD] = None
    def writer: UnixFD = this.synchronized { this.stored.get }
    def writer_=(value: UnixFD): Unit = this.synchronized {
      this.stored.foreach(_.close())
      this.stored = Some(value)
      this.propertyChanged("org.example.Features", "writer")
    }
    def clear(): Unit = this.synchronized {
      this.stored.foreach(_.close())
      this.stored = None
      this.snapshot.foreach(_.close())
      this.snapshot = None
    }
    def relay(value: Variant): Variant =
      this.delivered.emit(this.writer, value)
      value
    def user() = DBusResults(("alice", 42))
    def record() = ("alice", 42)
    def echo(fds: Vector[UnixFD]) =
      ZIO.yieldNow.as(DBusResults((fds.last.duplicate(), fds.size)))
    def reject(fd: UnixFD): Unit =
      throw DBusException(DBusError.Remote("org.example.Rejected", "rejected"))
    def invalidError(): Unit =
      throw DBusException(DBusError.Remote("BadName", "invalid name"))
    def brokenReply(fd: UnixFD) =
      val nested = Vector(Map("later" -> (fd.duplicate(), Variant(fd))))
      DBusResults((fd.duplicate(), "invalid\u0000string", nested))

  private def checkDuplicateKeys(writer: UnixFD): Unit =
    // Build the wire dictionary directly since a Scala Map cannot repeat keys.
    MessageFDs.scoped() { lists =>
      val index = lists.append(writer)
      for descriptorKey <- Vector(false, true) do
        val signature = if descriptorKey then "a{hh}" else "a{sh}"
        val dictionary = NativeValue.build(signature) { builder =>
          for _ <- 1 to 2 do
            val key =
              if descriptorKey then
                Native.g_variant_ref_sink(Native.g_variant_new_handle(index))
              else summon[Codec[String]].encode("same")
            NativeValue.release(key) { k =>
              Native.g_variant_builder_add_value(
                builder,
                Native.g_variant_new_dict_entry(
                  k,
                  Native.g_variant_new_handle(index)
                )
              )
            }
        }
        NativeValue.release(dictionary) { body =>
          MessageFDs.scoped(Native.g_object_ref(lists.outgoing)) { incoming =>
            val snapshot =
              MessageFDs.usingLists(incoming)(Variant.fromNative(body))
            try
              if descriptorKey then snapshot.as[Map[UnixFD, UnixFD]]
              else snapshot.as[Map[String, UnixFD]]
              assert(false, "Accepted duplicate dictionary keys")
            catch
              case e: DBusException =>
                assert(
                  e.error == DBusError.Decoding("Duplicate dictionary key")
                )
            finally snapshot.close()
          }
        }
    }

  private def checkArguments(client: Connection, address: ObjectAddress): Unit =
    def expectEncoding(operation: => Any): Unit =
      try
        operation
        assert(false, "Expected a local encoding error")
      catch
        case e: DBusException =>
          assert(e.error.isInstanceOf[DBusError.Encoding])

    val fields = Arguments.fields(Vector(Codec.untyped(summon[Codec[Int]])))
    for values <- Vector(Vector.empty[Int], Vector(1, 2)) do
      expectEncoding {
        client.call(
          address,
          this.name.value,
          "user",
          fields,
          values,
          Arguments.empty
        )
      }
    val oversized = Vector(
      Vector.fill(256)(Variant(1)),
      Vector.fill(128)(Variant(Vector(1)))
    )
    for args <- oversized do
      expectEncoding {
        client.callDynamic(address, this.name.value, "user", args)
      }

  private def check(app: DBusApplication): Unit =
    val client = app.openSession()
    val server = app.openSession()
    val events = new LinkedBlockingQueue[NameEvent]()
    val watch = client.watchName(this.name)(event => events.put(event))
    assert(events.poll(5, TimeUnit.SECONDS) == NameEvent.Vanished)
    val service = new Service
    server.`export`[TestFeatures](this.path, service)
    val claim = server.claimName(this.name)
    val appeared = events.poll(5, TimeUnit.SECONDS)
    assert(appeared.isInstanceOf[NameEvent.Appeared])
    val initial = client.watchName(this.name)(event => events.put(event))
    assert(events.poll(5, TimeUnit.SECONDS) == appeared)
    initial.close()
    initial.close()

    val address = ObjectAddress(this.name, this.path)
    val proxy = client.buildProxy[TestFeatures](address)()
    this.checkArguments(client, address)
    try
      proxy.invalidError()
      assert(false, "Expected a remote error")
    catch
      case e: DBusException =>
        e.error match
          case DBusError.Remote("org.freedesktop.DBus.Error.Failed", message) =>
            assert(message.contains("invalid name"))
          case _ => throw e
    assert(proxy.user().values == ("alice", 42))
    assert(proxy.record() == ("alice", 42))
    val replies =
      client.callDynamic(address, this.name.value, "user", Vector.empty)
    assert(replies.map(_.signature.value) == Vector("s", "i"))
    assert(
      client
        .callDynamic(address, this.name.value, "record", Vector.empty)
        .map(_.signature.value) == Vector("(si)")
    )

    assert(
      client.supportsUnixFileDescriptors && server.supportsUnixFileDescriptors
    )
    val pipe = stackalloc[CInt](2)
    assert(unistd.pipe(pipe) == 0)
    val readEnd = UnixFD.adopt(pipe(0))
    val writeEnd = UnixFD.adopt(pipe(1))
    try {
      this.checkDuplicateKeys(writeEnd)
      try
        proxy.brokenReply(writeEnd)
        assert(false, "Expected reply encoding to fail")
      catch
        case e: DBusException =>
          e.error match
            case DBusError.Remote(_, message) => assert(message.contains("NUL"))
            case _                            => throw e
      try
        proxy.reject(writeEnd)
        assert(false)
      catch
        case e: DBusException => assert(e.error.isInstanceOf[DBusError.Remote])
      this.checkDescriptors(client, address, service, readEnd, writeEnd)
      val (received, size) = proxy.echo(Vector(readEnd, writeEnd)).values
      try
        assert(size == 2)
        writeEnd.close()
        val buffer = stackalloc[Byte]()
        !buffer = 42.toByte
        assert(unistd.write(received.value, buffer, 1.toUSize) == 1)
        !buffer = 0.toByte
        assert(unistd.read(readEnd.value, buffer, 1.toUSize) == 1)
        assert(!buffer == 42.toByte)
      finally received.close()
      // EOF also proves no list or rejected request retained a writer.
      assert(unistd.read(readEnd.value, stackalloc[Byte](), 1.toUSize) == 0)
    } finally {
      writeEnd.close()
      readEnd.close()
      proxy.close()
    }

    claim.close()
    assert(events.poll(5, TimeUnit.SECONDS) == NameEvent.Vanished)
    val reclaimed = server.claimName(this.name)
    assert(events.poll(5, TimeUnit.SECONDS) == appeared)
    claim.close()
    assert(client.introspect(address).contains(this.name.value))
    reclaimed.close()
    assert(events.poll(5, TimeUnit.SECONDS) == NameEvent.Vanished)
    val replacement = app.openSession()
    replacement.claimName(this.name)
    val next = events.poll(5, TimeUnit.SECONDS)
    assert(next.isInstanceOf[NameEvent.Appeared] && next != appeared)
    watch.close()
    replacement.close()
    assert(events.poll(150, TimeUnit.MILLISECONDS) == null)
    val reasons = new LinkedBlockingQueue[DisconnectReason]()
    client.onDisconnected(reason => reasons.put(reason)).close()
    client.onDisconnected(reason => reasons.put(reason))
    client.close()
    client.close()
    assert(reasons.poll(1, TimeUnit.SECONDS) == DisconnectReason.LocalClose)
    assert(reasons.isEmpty)
    server.close()
    val idle = app.openSession()
    idle.onDisconnected(reason => reasons.put(reason))
    println("Ready for bus shutdown")
    System.out.flush()
    assert(
      reasons.poll(10, TimeUnit.SECONDS) == DisconnectReason.ConnectionLost
    )
    idle.close()
    assert(reasons.isEmpty)
    println("Bus feature checks passed")

  private def checkDescriptors(
      client: Connection,
      address: ObjectAddress,
      service: Service,
      reader: UnixFD,
      writer: UnixFD
  ): Unit =
    val changes = new LinkedBlockingQueue[UnixFD]()
    val signals = new LinkedBlockingQueue[(UnixFD, Variant)]()
    val observer =
      client.observeProperty[UnixFD](address, this.name.value, "writer") {
        case PropertyChange.Updated(value) => changes.put(value.duplicate())
        case PropertyChange.Invalidated =>
          throw new AssertionError("Unexpected invalidation")
      }
    val proxy = client.buildProxy[TestFeatures](address) { on =>
      on.delivered { (direct, boxed) =>
        signals.put((direct.duplicate(), boxed.duplicate()))
      }
    }
    def checkWriter(fd: UnixFD): Unit =
      try
        val byte = stackalloc[Byte]()
        !byte = 17.toByte
        assert(unistd.write(fd.value, byte, 1.toUSize) == 1)
        !byte = 0.toByte
        assert(unistd.read(reader.value, byte, 1.toUSize) == 1)
        assert(!byte == 17.toByte)
      finally fd.close()

    try {
      proxy.writer = writer
      val changed = changes.poll(5, TimeUnit.SECONDS)
      assert(changed != null, "Missing PropertiesChanged")
      checkWriter(changed)
      checkWriter(proxy.writer)
      val input = Variant(writer)
      try proxy.boxed = input
      finally input.close()
      def unbox(value: Variant): UnixFD =
        try value.as[UnixFD]
        finally value.close()
      checkWriter(unbox(proxy.boxed))
      val all = client.getAll(address, this.name.value)
      try
        checkWriter(all("writer").as[UnixFD])
        checkWriter(unbox(all("boxed").as[Variant]))
      finally all.values.foreach(_.close())

      // Two differently positioned descriptors inside a nested snapshot.
      val inner = Variant(writer)
      val nested =
        try Variant((reader, inner))
        finally inner.close()
      def checkNested(snapshot: Variant): Unit =
        val (first, second) =
          try snapshot.as[(UnixFD, Variant)]
          finally snapshot.close()
        first.close()
        try checkWriter(second.as[UnixFD])
        finally second.close()
      try {
        checkNested(proxy.relay(nested))
        val boxed = Variant(nested)
        val response =
          try
            client
              .callDynamic(address, this.name.value, "relay", Vector(boxed))
              .head
          finally boxed.close()
        try checkNested(response.as[Variant])
        finally response.close()
        for _ <- 1 to 2 do
          val signal = signals.poll(5, TimeUnit.SECONDS)
          assert(signal != null, "Missing delivered signal")
          checkWriter(signal._1)
          checkNested(signal._2)
      } finally nested.close()
    } finally {
      observer.close()
      proxy.close()
      service.clear()
    }

  def run = ZIO.scoped {
    DBusApplication.scoped.flatMap(app => ZIO.attemptBlocking(this.check(app)))
  }
