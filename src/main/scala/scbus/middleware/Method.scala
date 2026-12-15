package scbus

import zio.{Task, ZIO}

final class Method[A <: DBusInterface] private[scbus] (
    val name: String,
    private[scbus] val input: Arguments[?],
    private[scbus] val output: Arguments[?],
    private[scbus] val argumentNames: List[String],
    private[scbus] val outputName: Option[String],
    private[scbus] val invoke: (
        A,
        UniqueName,
        Handle,
        Handle,
        MessageFDs
    ) => Task[Handle]
)

object Method:
  def sync[A <: DBusInterface, In, Out](
      name: String,
      input: Arguments[In],
      output: Arguments[Out],
      argumentNames: List[String] = Nil,
      out: String = ""
  )(run: (A, In) => Out): Method[A] =
    this.async(name, input, output, argumentNames, out)((service, args) =>
      ZIO.attempt(run(service, args))
    )

  def async[A <: DBusInterface, In, Out](
      name: String,
      input: Arguments[In],
      output: Arguments[Out],
      argumentNames: List[String] = Nil,
      out: String = ""
  )(run: (A, In) => Task[Out]): Method[A] =
    this.withSender(name, input, output, argumentNames, out)(
      (service, _, args) => run(service, args)
    )

  def withSender[A <: DBusInterface, In, Out](
      name: String,
      input: Arguments[In],
      output: Arguments[Out],
      argumentNames: List[String],
      out: String = ""
  )(run: (A, UniqueName, In) => Task[Out]): Method[A] =
    Names.member(name)
    require(
      argumentNames.isEmpty || argumentNames.size == input.codecs.size,
      s"Wrong argument names for $name"
    )
    argumentNames.foreach(Names.member)
    val outputName = Option.when(out.nonEmpty)(out)
    outputName.foreach { value =>
      require(
        output.codecs.size == 1,
        s"A named result requires exactly one output argument for $name"
      )
      Names.member(value)
    }
    new Method(
      name,
      input,
      output,
      argumentNames,
      outputName,
      (service, sender, event, body, lists) =>
        ZIO
          .attempt(MessageFDs.usingLists(lists)(input.decode(body)))
          .flatMap(run(service, sender, _))
          .flatMap(value =>
            ZIO.attempt {
              try
                MessageFDs.usingLists(lists)(
                  NativeValue.response(event)(output.encode(value))
                )
              catch
                case scala.util.control.NonFatal(error) =>
                  // Already visited wrappers are safe to close again at dispatch cleanup.
                  if MessageFDs.possible(output.signature) then
                    output.closeResult(value)
                  throw error
            }
          )
    )
