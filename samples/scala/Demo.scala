package scbus.example

import scbus.*
import scala.concurrent.Promise

enum DemoOutputMode:
  case NormalOutput, QuietOutput

@DBusInterfaceName("org.example.Demo")
trait Demo extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def Counter: Int

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def OutputMode: DemoOutputMode

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def OutputMode_=(mode: DemoOutputMode): Unit

  @DBusMethod
  def Ping(msg: String): Int

  @DBusMethod
  def PingWithSender(msg: String, sender: UniqueName): Int

  @DBusMethod
  def PingWithSignal(msg: String): Int

  @DBusMethod
  def PingError(): Unit

  final val Pong = DBusSignal[(Int, String)](args = Array("count", "msg"))
  final val CounterMilestone = DBusSignal[Tuple1[Int]](
    args = Array("count"),
    name = Some("CounterMultipleOfTen")
  )

final class DemoServer extends Demo:
  private var counter = 0
  @volatile private var outputMode = DemoOutputMode.NormalOutput

  def Counter: Int = synchronized { counter }

  def OutputMode: DemoOutputMode = outputMode

  def OutputMode_=(mode: DemoOutputMode): Unit =
    outputMode = mode

  private def log(message: => String): Unit =
    if outputMode == DemoOutputMode.NormalOutput then println(message)

  private def nextCount(): Int = synchronized {
    val previous = counter
    counter += 1
    if counter % 10 == 0 then CounterMilestone.emit(counter)
    previous
  }

  def Ping(msg: String): Int =
    log(msg)
    nextCount()

  def PingWithSender(msg: String, sender: UniqueName): Int =
    log(s"$msg, from: ${sender.value}")
    nextCount()

  def PingWithSignal(msg: String): Int =
    log(msg)
    val count = nextCount()
    Pong.emit(count, msg)
    count

  def PingError(): Unit =
    throw DBusException(
      DBusError.Remote("org.example.DemoError.SomeError", "There was an error!")
    )

def demoProxy(
    bus: Connection,
    address: ObjectAddress,
    expectedPong: String,
    pong: Promise[(Int, String)],
    showMultipleOfTen: Boolean
) =
  object callbacks:
    def Pong(count: Int, msg: String): Unit =
      if msg == expectedPong then
        val _ = pong.trySuccess((count, msg))

    def CounterMilestone(count: Int): Unit =
      println(s"Counter reached $count")

  val demo = bus.buildProxy[Demo](address) { on =>
    on.Pong(callbacks.Pong)
    if showMultipleOfTen then on.CounterMilestone(callbacks.CounterMilestone)
  }

  /*
  val demo = bus.buildProxy[Demo](address) { on =>
    on.Pong { (count, msg) =>
      if msg == expectedPong then
        val _ = pong.trySuccess((count, msg))
    }
    if showMultipleOfTen then
      on.CounterMilestone { count =>
        println(s"Counter reached $count")
      }
  }
   */

  demo
