package scbus

import scala.annotation.StaticAnnotation
import zio.{Task, ZIO}

final class DBusInterfaceName(val name: String) extends StaticAnnotation

/** Marks a D-Bus method. Set `out` to name its result in introspection XML. */
final class DBusMethod(val name: String = "", val out: String = "")
    extends StaticAnnotation
final class DBusProperty(
    val name: String = "",
    val access: PropertyAccess,
    val emitsChanged: ChangePolicy = ChangePolicy.Value
) extends StaticAnnotation

enum PropertyAccess(val wire: String):
  case ReadOnly extends PropertyAccess("read")
  case WriteOnly extends PropertyAccess("write")
  case ReadWrite extends PropertyAccess("readwrite")

export PropertyAccess.{ReadOnly, ReadWrite, WriteOnly}

enum ChangePolicy(val wire: String):
  case Value extends ChangePolicy("true")
  case Invalidates extends ChangePolicy("invalidates")
  case Constant extends ChangePolicy("const")
  case Silent extends ChangePolicy("false")

private[scbus] object Names:
  private val memberPattern =
    java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*")
  private val interfacePattern = java.util.regex.Pattern
    .compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")

  def member(value: String): String =
    require(
      value.length <= 255 && memberPattern.matcher(value).matches(),
      s"Invalid D-Bus member: $value"
    )
    value

  def validInterface(value: String): Boolean =
    value != null && value.length <= 255 &&
      interfacePattern.matcher(value).matches()

  def interface(value: String): String =
    require(validInterface(value), s"Invalid D-Bus interface: $value")
    value

final class Signal[A] private (
    val name: String,
    val argumentNames: List[String],
    private[scbus] val arguments: Arguments[A]
)

object Signal:
  def apply[A: Codec](name: String, argNames: List[String] = Nil): Signal[A] =
    this.of(name, Arguments.one[A], argNames)

  def of[A](
      name: String,
      arguments: Arguments[A],
      argNames: List[String] = Nil
  ): Signal[A] =
    Names.member(name)
    require(
      argNames.isEmpty || argNames.size == arguments.codecs.size,
      s"Wrong argument names for $name"
    )
    argNames.foreach(Names.member)
    new Signal(name, argNames, arguments)

  def derived(
      name: String,
      codecs: Vector[Codec[Any]],
      argumentNames: List[String]
  ): Signal[Any] =
    val arguments = new Arguments[Any](
      codecs,
      payload => {
        codecs.size match
          case 0 if payload == () => Vector.empty
          case 1                  => Vector(payload)
          case arity =>
            payload match
              case tuple: Tuple if tuple.productArity == arity =>
                tuple.productIterator.toVector
              case _ =>
                throw DBusException(
                  DBusError.Encoding(s"$name requires $arity signal arguments")
                )
      },
      values =>
        values.size match
          case 0 => ()
          case 1 => values.head
          case _ => Tuple.fromArray(values.toArray)
    )
    this.of(name, arguments, argumentNames)

final class SignalProperty[Args <: Tuple] private[scbus] (
    private[scbus] val argumentNames: List[String],
    private[scbus] val nameOverride: Option[String],
    publish: (SignalProperty[Args], Args) => Unit
):
  type WireName <: String

  def emitTuple(args: Args): Unit = this.publish(this, args)

  inline def emit(inline arguments: Any*): Unit =
    ${ ContractDerivation.emit[Args]('{ this }, 'arguments) }

final class SignalBinding[A <: DBusInterface](
    private[scbus] val declaration: Signal[?],
    private[scbus] val field: A => SignalProperty[?]
):
  private[scbus] def describe(service: A): Signal[?] =
    val property = this.field(service)
    property.nameOverride.filter(_ != this.declaration.name).foreach { name =>
      throw DBusException(
        DBusError.Encoding(
          s"Use an inferred field type for the configured signal name $name"
        )
      )
    }
    Signal.of(
      this.declaration.name,
      this.declaration.arguments,
      property.argumentNames
    )

private[scbus] final class ObjectBinding(
    val token: AnyRef,
    val emit: (String, Any) => Unit,
    val emitProperty: (SignalProperty[?], Tuple) => Unit,
    val propertyChanged: (String, String) => Unit
)

trait DBusInterface:
  private var objectBinding: Option[ObjectBinding] = None

  private[scbus] final def attach(binding: ObjectBinding): Unit =
    this.synchronized {
      if this.objectBinding.nonEmpty then
        throw DBusException(
          DBusError.Lifecycle("The service is already exported")
        )
      this.objectBinding = Some(binding)
    }

  private[scbus] final def detach(token: AnyRef): Unit = this.synchronized {
    if this.objectBinding.exists(_.token eq token) then
      this.objectBinding = None
  }

  protected final def emit[A](name: String, payload: A): Unit =
    this.binding.emit(name, payload)

  /** Declares a signal on a concrete final field. The default wire name is the
    * field name in snake_case. `args` provides names for introspection in tuple
    * order.
    */
  protected final transparent inline def DBusSignal[Args <: Tuple](
      args: Array[String] = Array.empty[String],
      inline name: Option[String] = None
  ): SignalProperty[Args] =
    ${
      ContractDerivation.makeSignal[Args](
        'name,
        '{ selected => this.newSignalProperty[Args](args, selected) }
      )
    }

  private def newSignalProperty[Args <: Tuple](
      args: Array[String],
      name: Option[String]
  ): SignalProperty[Args] =
    new SignalProperty[Args](
      args.toList,
      name,
      (property, payload) => this.binding.emitProperty(property, payload)
    )

  /** Publishes a property change according to the property's change policy.
    * Call after updating the service state.
    */
  protected final def propertyChanged(interface: String, name: String): Unit =
    this.binding.propertyChanged(interface, name)

  private def binding: ObjectBinding = this.synchronized {
    this.objectBinding.getOrElse(
      throw DBusException(DBusError.Lifecycle("The service is not exported"))
    )
  }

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
      (service, sender, body, lists) =>
        ZIO
          .attempt(MessageFDs.usingLists(lists)(input.decode(body)))
          .flatMap(run(service, sender, _))
          .flatMap(value =>
            ZIO.attempt {
              try MessageFDs.usingLists(lists)(output.encode(value))
              catch
                case scala.util.control.NonFatal(error) =>
                  // Already visited wrappers are safe to close again at dispatch cleanup.
                  if MessageFDs.possible(output.signature) then
                    output.closeResult(value)
                  throw error
            }
          )
    )

final class Property[A <: DBusInterface] private[scbus] (
    val name: String,
    val access: PropertyAccess,
    val changePolicy: ChangePolicy,
    private[scbus] val codec: Codec[Any],
    private[scbus] val get: Option[A => Any],
    private[scbus] val set: Option[(A, Any) => Unit]
)

object Property:
  def read[A <: DBusInterface, V: Codec](name: String, change: ChangePolicy)(
      get: A => V
  ): Property[A] =
    Names.member(name)
    new Property(
      name,
      PropertyAccess.ReadOnly,
      change,
      Codec.untyped(summon[Codec[V]]),
      Some(get),
      None
    )

  def write[A <: DBusInterface, V: Codec](name: String, change: ChangePolicy)(
      set: (A, V) => Unit
  ): Property[A] =
    Names.member(name)
    new Property(
      name,
      PropertyAccess.WriteOnly,
      change,
      Codec.untyped(summon[Codec[V]]),
      None,
      Some((service, value) => set(service, value.asInstanceOf[V]))
    )

  def readWrite[A <: DBusInterface, V: Codec](
      name: String,
      change: ChangePolicy
  )(
      get: A => V,
      set: (A, V) => Unit
  ): Property[A] =
    Names.member(name)
    new Property(
      name,
      PropertyAccess.ReadWrite,
      change,
      Codec.untyped(summon[Codec[V]]),
      Some(get),
      Some((service, value) => set(service, value.asInstanceOf[V]))
    )

final class InterfaceDef[A <: DBusInterface](
    val name: String,
    val methods: Vector[Method[A]] = Vector.empty,
    val properties: Vector[Property[A]] = Vector.empty,
    declaredSignals: Vector[Signal[?]] = Vector.empty,
    private[scbus] val signalProperties: Vector[SignalBinding[A]] = Vector.empty
):
  val signals: Vector[Signal[?]] =
    this.declaredSignals ++ this.signalProperties.map(_.declaration)
  Names.interface(this.name)
  Vector(
    this.methods.map(_.name),
    this.properties.map(_.name),
    this.signals.map(_.name)
  )
    .foreach { names =>
      require(names.distinct == names, s"Duplicate members on ${this.name}")
    }

  def signal[S](name: String, arguments: Arguments[S]): Signal[S] =
    val declaration = this.signals
      .find(_.name == name)
      .getOrElse(
        throw DBusException(
          DBusError.Encoding(s"Unknown signal ${this.name}.$name")
        )
      )
    if declaration.arguments.signature != arguments.signature then
      throw DBusException(
        DBusError.Encoding(s"Wrong argument signature for ${this.name}.$name")
      )
    Signal.of(name, arguments, declaration.argumentNames)

  private[scbus] def xml(service: A): String =
    def args(
        arguments: Arguments[?],
        names: List[String],
        direction: String
    ): String =
      arguments.codecs.zipWithIndex.map { (codec, index) =>
        val name = names.lift(index).fold("")(value => s""" name="$value"""")
        val dir =
          if direction.isEmpty then "" else s""" direction="$direction""""
        s"""<arg type="${codec.signature}"$name$dir/>"""
      }.mkString
    val methodXml = this.methods.map { method =>
      s"""<method name="${method.name}">${args(
          method.input,
          method.argumentNames,
          "in"
        )}${args(method.output, method.outputName.toList, "out")}</method>"""
    }.mkString
    val propertyXml = this.properties.map { property =>
      s"""<property name="${property.name}" type="${property.codec.signature}" access="${property.access.wire}"><annotation name="org.freedesktop.DBus.Property.EmitsChangedSignal" value="${property.changePolicy.wire}"/></property>"""
    }.mkString
    val signalXml =
      (this.declaredSignals ++ this.signalProperties.map(
        _.describe(service)
      )).map { signal =>
        s"""<signal name="${signal.name}">${args(
            signal.arguments,
            signal.argumentNames,
            ""
          )}</signal>"""
      }.mkString
    s"""<node><interface name="${this.name}">$methodXml$propertyXml$signalXml</interface></node>"""

object InterfaceDef:
  inline given derivedBinding[A <: DBusInterface]: InterfaceDef[A] =
    this.derived[A]()

  /** Validates the annotated contract at compile time and builds its dispatch
    * and introspection metadata.
    */
  inline def derived[A <: DBusInterface](): InterfaceDef[A] =
    ${ ContractDerivation.derive[A] }
