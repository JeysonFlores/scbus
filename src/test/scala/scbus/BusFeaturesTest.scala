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

/** Run with tests/bus-features.sh on an isolated session bus. */
object BusFeaturesTest extends ZIOAppDefault:
  private val name = WellKnownName.literal("org.example.Features")
  private val path = ObjectPath.literal("/org/example/features")

  private class Service extends TestFeatures:
    def user() = DBusResults(("alice", 42))
    def record() = ("alice", 42)
    def echo(fds: Vector[UnixFD]) =
      ZIO.yieldNow.as(DBusResults((fds.last.duplicate(), fds.size)))
    def reject(fd: UnixFD): Unit =
      throw DBusException(DBusError.Remote("org.example.Rejected", "rejected"))

  private def check(app: DBusApplication): Unit =
    val client = app.openSession()
    val server = app.openSession()
    val events = new LinkedBlockingQueue[NameEvent]()
    val watch = client.watchName(this.name)(event => events.put(event))
    assert(events.poll(5, TimeUnit.SECONDS) == NameEvent.Vanished)
    server.`export`[TestFeatures](this.path, new Service)
    val claim = server.claimName(this.name)
    val appeared = events.poll(5, TimeUnit.SECONDS)
    assert(appeared.isInstanceOf[NameEvent.Appeared])
    val initial = client.watchName(this.name)(event => events.put(event))
    assert(events.poll(5, TimeUnit.SECONDS) == appeared)
    initial.close()
    initial.close()

    val address = ObjectAddress(this.name, this.path)
    val proxy = client.buildProxy[TestFeatures](address)()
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
      try
        proxy.reject(writeEnd)
        assert(false)
      catch
        case e: DBusException => assert(e.error.isInstanceOf[DBusError.Remote])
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

  def run = ZIO.scoped {
    DBusApplication.scoped.flatMap(app => ZIO.attemptBlocking(this.check(app)))
  }
