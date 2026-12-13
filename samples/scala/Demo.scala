package scbus.example

import scbus.{
  ChangePolicy,
  Connection,
  DBusError,
  DBusException,
  DBusInterface,
  DBusInterfaceName,
  DBusMethod,
  DBusProperty,
  ObjectAddress,
  PropertyAccess,
  UniqueName,
  buildProxy
}
import scala.concurrent.Promise

enum DemoOutputMode:
  case NormalOutput, QuietOutput

@DBusInterfaceName("org.example.Demo")
trait Demo extends DBusInterface:
  @DBusProperty(
    access = PropertyAccess.ReadOnly,
    emitsChanged = ChangePolicy.Silent
  )
  def counter: Int

  @DBusProperty(
    access = PropertyAccess.ReadWrite,
    emitsChanged = ChangePolicy.Silent
  )
  def outputMode: DemoOutputMode

  @DBusProperty(
    access = PropertyAccess.ReadWrite,
    emitsChanged = ChangePolicy.Silent
  )
  def outputMode_=(mode: DemoOutputMode): Unit

  @DBusMethod
  def ping(msg: String): Int

  @DBusMethod(out = "reply_count")
  def pingWithSender(messageText: String, sender: UniqueName): Int

  @DBusMethod
  def pingWithSignal(msg: String): Int

  @DBusMethod
  def pingError(): Unit

  final val pong = this.DBusSignal[(Int, String)](args = Array("count", "msg"))
  final val counterMilestone = this.DBusSignal[Tuple1[Int]](
    args = Array("count"),
    name = Some("counter_multiple_of_ten")
  )

final class DemoServer extends Demo:
  private var _counter = 0
  @volatile private var _outputMode = DemoOutputMode.NormalOutput

  def counter: Int = this.synchronized { this._counter }

  def outputMode: DemoOutputMode = this._outputMode

  def outputMode_=(mode: DemoOutputMode): Unit =
    this._outputMode = mode

  private def log(message: => String): Unit =
    if this.outputMode == DemoOutputMode.NormalOutput then println(message)

  private def nextCount(): Int = this.synchronized {
    val previous = this._counter
    this._counter += 1
    if this._counter % 10 == 0 then this.counterMilestone.emit(this._counter)
    previous
  }

  def ping(msg: String): Int =
    this.log(msg)
    this.nextCount()

  def pingWithSender(messageText: String, sender: UniqueName): Int =
    this.log(s"$messageText, from: ${sender.value}")
    this.nextCount()

  def pingWithSignal(msg: String): Int =
    this.log(msg)
    val count = this.nextCount()
    this.pong.emit(count, msg)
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
