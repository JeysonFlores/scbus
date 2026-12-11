package scbus.example

import scbus.*
import scala.concurrent.Promise

@DBusInterface("org.example.Demo")
trait Demo extends DBusObject:
  @DBusProperty(access = ReadOnly, emitsChanged = ChangePolicy.Silent)
  def Counter: Int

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
    args = Array("count"), name = Some("CounterMultipleOfTen"))

final class DemoServer extends Demo:
  private var counter = 0

  def Counter: Int = synchronized { counter }

  private def nextCount(): Int = synchronized {
    val previous = counter
    counter += 1
    if counter % 10 == 0 then CounterMilestone.emit(counter)
    previous
  }

  def Ping(msg: String): Int =
    println(msg)
    nextCount()

  def PingWithSender(msg: String, sender: UniqueName): Int =
    println(s"$msg, from: ${sender.value}")
    nextCount()

  def PingWithSignal(msg: String): Int =
    println(msg)
    val count = nextCount()
    Pong.emit(count, msg)
    count

  def PingError(): Unit =
    throw DBusException(DBusError.Remote("org.example.DemoError.SomeError", "There was an error!"))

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
