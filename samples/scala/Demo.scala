package scbus.example

import scbus.*
import scala.concurrent.Promise

enum DemoOutputMode:
  case NormalOutput, QuietOutput

@DBusInterfaceName("org.example.Demo")
trait Demo extends DBusInterface:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def counter: Int

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def outputMode: DemoOutputMode

  @DBusProperty(access = ReadWrite, emitsChanged = ChangePolicy.Silent)
  def outputMode_=(mode: DemoOutputMode): Unit

  @DBusMethod
  def ping(msg: String): Int

  @DBusMethod(out = "reply_count")
  def pingWithSender(messageText: String, sender: UniqueName): Int

  @DBusMethod
  def pingWithSignal(msg: String): Int

  @DBusMethod
  def pingError(): Unit

  final val pong = DBusSignal[(Int, String)](args = Array("count", "msg"))
  final val counterMilestone = DBusSignal[Tuple1[Int]](
    args = Array("count"),
    name = Some("counter_multiple_of_ten")
  )

final class DemoServer extends Demo:
  private var _counter = 0
  @volatile private var _outputMode = DemoOutputMode.NormalOutput

  def counter: Int = synchronized { _counter }

  def outputMode: DemoOutputMode = _outputMode

  def outputMode_=(mode: DemoOutputMode): Unit =
    _outputMode = mode

  private def log(message: => String): Unit =
    if outputMode == DemoOutputMode.NormalOutput then println(message)

  private def nextCount(): Int = synchronized {
    val previous = _counter
    _counter += 1
    if _counter % 10 == 0 then counterMilestone.emit(_counter)
    previous
  }

  def ping(msg: String): Int =
    log(msg)
    nextCount()

  def pingWithSender(messageText: String, sender: UniqueName): Int =
    log(s"$messageText, from: ${sender.value}")
    nextCount()

  def pingWithSignal(msg: String): Int =
    log(msg)
    val count = nextCount()
    pong.emit(count, msg)
    count

  def pingError(): Unit =
    throw DBusException(
      DBusError.Remote("org.example.DemoError.SomeError", "There was an error!")
    )

def demoProxy(
    bus: Connection,
    address: ObjectAddress,
    expectedPong: String,
    pongResult: Promise[(Int, String)],
    showMultipleOfTen: Boolean
) =
  object callbacks:
    def pong(count: Int, msg: String): Unit =
      if msg == expectedPong then
        val _ = pongResult.trySuccess((count, msg))

    def counterMilestone(count: Int): Unit =
      println(s"Counter reached $count")

  val demo = bus.buildProxy[Demo](address) { on =>
    on.pong(callbacks.pong)
    if showMultipleOfTen then on.counterMilestone(callbacks.counterMilestone)
  }

  /*
  val demo = bus.buildProxy[Demo](address) { on =>
    on.pong { (count, msg) =>
      if msg == expectedPong then
        val _ = pongResult.trySuccess((count, msg))
    }
    if showMultipleOfTen then
      on.counterMilestone { count =>
        println(s"Counter reached $count")
      }
  }
   */

  demo
