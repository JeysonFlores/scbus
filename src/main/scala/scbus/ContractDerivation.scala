package scbus

import scala.deriving.Mirror
import scala.quoted.{Expr, Quotes, Type, Varargs, quotes}
import zio.Task

private object ContractDerivation:
  def derivedCodec[A: Type](mirror: Expr[Mirror.Of[A]])(using
      Quotes
  ): Expr[Codec[A]] =
    import quotes.reflect.{Flags, TypeRepr, report}
    val product = TypeRepr.of[A].dealias
    if product.typeSymbol.flags.is(Flags.Enum) then return this.propertyCodec[A]
    if !product.typeSymbol.flags
        .is(Flags.Case) || product.typeSymbol.flags.is(Flags.Module)
    then
      report.errorAndAbort(
        "D-Bus codecs can only be derived for case classes or simple enums"
      )
    val fields = product.typeSymbol.caseFields
    if fields.isEmpty then
      report.errorAndAbort("A D-Bus struct needs at least one field")
    if fields.size > 253 then
      report.errorAndAbort("A D-Bus struct signature cannot exceed 255 bytes")
    val codecs = fields.map { field =>
      val fieldType = product.memberType(field).dealias
      fieldType.asType match
        case '[t] =>
          val codec = Expr.summon[Codec[t]].getOrElse {
            report.errorAndAbort(
              s"No D-Bus codec for struct field '${field.name}' of type ${fieldType.show}"
            )
          }
          '{ Codec.untyped($codec) }
    }
    val entries = Expr.ofSeq(codecs)
    '{
      Codec.struct($mirror.asInstanceOf[Mirror.ProductOf[A]], $entries.toVector)
    }

  private def tupleElements(using quotes: Quotes)(
      tpe: quotes.reflect.TypeRepr
  ): List[quotes.reflect.TypeRepr] =
    import quotes.reflect.{AppliedType, TypeRepr, report}
    tpe.dealias match
      case AppliedType(base, elements)
          if base.typeSymbol.fullName.matches("scala.Tuple[0-9]+") =>
        elements
      case normalized =>
        normalized.asType match
          case '[EmptyTuple] => Nil
          case '[head *: tail] =>
            TypeRepr.of[head] :: this.tupleElements(TypeRepr.of[tail])
          case _ =>
            report.errorAndAbort(
              s"Expected a concrete argument tuple, found ${tpe.show}"
            )

  private def signalFields(using quotes: Quotes)(
      service: quotes.reflect.TypeRepr
  ): List[quotes.reflect.Symbol] =
    import quotes.reflect.{Flags, TypeRepr}
    service.typeSymbol.declaredFields.filter { field =>
      !field.flags.is(Flags.Private) && !field.flags.is(Flags.Protected) &&
      (service.memberType(field).widenTermRefByName <:< TypeRepr
        .of[SignalProperty[?]])
    }

  // Named annotation arguments can arrive as references to compiler-generated locals.
  private def annotationArguments(using quotes: Quotes)(
      term: quotes.reflect.Term
  ): List[quotes.reflect.Term] =
    import quotes.reflect.{Apply, Block, Inlined, NamedArg, Term, Typed, report}
    term match
      case Apply(_, values) =>
        values.map {
          case NamedArg(_, value) => value
          case value              => value
        }
      case Block(statements, result) =>
        val locals = statements.iterator.flatMap {
          case definition: quotes.reflect.ValDef =>
            definition.rhs.map(definition.symbol -> _)
          case _ => None
        }.toMap
        def resolve(value: Term): Term =
          locals.get(value.symbol).fold(value)(resolve)
        this.annotationArguments(result).map(resolve)
      case Inlined(_, _, value) => this.annotationArguments(value)
      case Typed(value, _)      => this.annotationArguments(value)
      case _ =>
        report.errorAndAbort("Expected an annotation with arguments", term.pos)

  private def snakeCase(name: String): String =
    name
      .replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
      .replaceAll("([a-z0-9])([A-Z])", "$1_$2")
      .toLowerCase(java.util.Locale.ROOT)

  private def wireName(using quotes: Quotes)(
      annotation: quotes.reflect.Term,
      default: Option[String] = None
  ): String =
    import quotes.reflect.{Literal, StringConstant, report}
    def useDefault(): String =
      default.getOrElse(
        report.errorAndAbort("Expected a literal D-Bus name", annotation.pos)
      )
    this.annotationArguments(annotation).headOption match
      case Some(Literal(StringConstant(name))) if name.nonEmpty => name
      case Some(Literal(StringConstant(_))) | None              => useDefault()
      case Some(value) if value.symbol.name.contains("$default$") =>
        useDefault()
      case Some(value) =>
        report.errorAndAbort("Expected a literal D-Bus name", value.pos)

  private def checkedSignalName(using quotes: Quotes)(name: String): String =
    import quotes.reflect.report
    if name.length > 255 || !name.matches("[A-Za-z_][A-Za-z0-9_]*") then
      report.errorAndAbort(s"Invalid D-Bus signal name: $name")
    name

  private def signalName(using quotes: Quotes)(
      service: quotes.reflect.TypeRepr,
      field: quotes.reflect.Symbol
  ): String =
    import quotes.reflect.{ConstantType, Refinement, StringConstant, TypeRepr}
    def nameIn(tpe: TypeRepr): Option[String] = tpe.dealias match
      case Refinement(_, "WireName", bounds: quotes.reflect.TypeBounds) =>
        bounds.hi match
          case ConstantType(StringConstant(value)) => Some(value)
          case _                                   => None
      case Refinement(parent, _, _) => nameIn(parent)
      case _                        => None
    this.checkedSignalName(
      nameIn(service.memberType(field).widenTermRefByName)
        .getOrElse(this.snakeCase(field.name))
    )

  def makeSignal[Args <: Tuple: Type](
      name: Expr[Option[String]],
      make: Expr[Option[String] => SignalProperty[Args]]
  )(using quotes: Quotes): Expr[SignalProperty[Args]] =
    import quotes.reflect.{
      ConstantType,
      Refinement,
      StringConstant,
      TypeBounds,
      TypeRepr,
      asTerm,
      report
    }
    name match
      case '{ None } => '{ $make(None) }
      case _
          if name.asTerm.underlyingArgument.symbol.name == "DBusSignal$default$2" =>
        '{ $make(None) }
      case '{ Some[String]($value) } =>
        val wire = this.checkedSignalName(value.valueOrAbort)
        // Keep the override in the field's inferred type for later interface and proxy derivation.
        val constant = ConstantType(StringConstant(wire))
        val signalType = Refinement(
          TypeRepr.of[SignalProperty[Args]],
          "WireName",
          TypeBounds(constant, constant)
        )
        signalType.asType match
          case '[named] =>
            '{ $make(Some(${ Expr(wire) })).asInstanceOf[named] }
              .asExprOf[SignalProperty[Args]]
      case _ =>
        report.errorAndAbort(
          "Use None or Some with a literal D-Bus signal name",
          name
        )

  private def propertyName(scalaName: String): String =
    scalaName.stripSuffix("_=").stripSuffix("_$eq")

  def emit[Args <: Tuple: Type](
      property: Expr[SignalProperty[Args]],
      arguments: Expr[Seq[Any]]
  )(using quotes: Quotes): Expr[Unit] =
    import quotes.reflect.{TypeRepr, asTerm, report}
    val expected = this.tupleElements(TypeRepr.of[Args])
    val actual = arguments match
      case Varargs(values) => values.toList
      case _ =>
        report.errorAndAbort(
          "Use emitTuple for a preassembled signal payload",
          arguments
        )
    if actual.size != expected.size then
      report.errorAndAbort(
        s"Expected ${expected.size} signal arguments, found ${actual.size}",
        arguments
      )
    actual.zip(expected).zipWithIndex.foreach {
      case ((value, required), index) =>
        val found = value.asTerm.tpe.widen
        if !(found <:< required) then
          report.errorAndAbort(
            s"Signal argument ${index + 1} must be ${required.show}, found ${found.show}",
            value
          )
    }
    val values = Expr.ofSeq(actual)
    '{
      $property.emitTuple(Tuple.fromArray($values.toArray).asInstanceOf[Args])
    }

  private def propertyCodec[A: Type](using quotes: Quotes): Expr[Codec[A]] =
    import quotes.reflect.{
      CaseDef,
      Flags,
      IntConstant,
      Lambda,
      Literal,
      Match,
      MethodType,
      Ref,
      Select,
      StringConstant,
      Symbol,
      TypeRepr,
      Wildcard,
      asTerm,
      report
    }
    val tpe = TypeRepr.of[A].dealias
    val symbol = tpe.typeSymbol
    if !symbol.flags.is(Flags.Enum) then
      Expr
        .summon[Codec[A]]
        .getOrElse(report.errorAndAbort(s"No D-Bus codec for ${tpe.show}"))
    else
      val cases = symbol.children
      if symbol.primaryConstructor.paramSymss.exists(
          _.nonEmpty
        ) || cases.isEmpty || cases.exists(!_.isTerm)
      then
        report.errorAndAbort(
          s"D-Bus enum ${tpe.show} requires a basic enum with parameterless singleton cases"
        )

      val names = cases.map(value => this.snakeCase(value.name))
      if names.exists(name => !name.matches("[a-z0-9]+(_[a-z0-9]+)*")) then
        report.errorAndAbort(
          s"D-Bus enum ${tpe.show} has a case name that cannot be converted to snake_case"
        )
      if names.distinct.size != names.size then
        report.errorAndAbort(
          s"D-Bus enum ${tpe.show} has duplicate snake_case case names"
        )

      val enumName = Expr(symbol.name)
      val encode = Lambda(
        Symbol.spliceOwner,
        MethodType(List("ordinal"))(
          _ => List(TypeRepr.of[Int]),
          _ => TypeRepr.of[String]
        ),
        (_, inputs) =>
          val ordinal = inputs.head.asExprOf[Int]
          val entries = names.zipWithIndex.map { (name, index) =>
            CaseDef(
              Literal(IntConstant(index)),
              None,
              Literal(StringConstant(name))
            )
          }
          val invalid = '{
            throw DBusException(
              DBusError.Encoding(
                "Unknown " + $enumName + " ordinal " + $ordinal
              )
            )
          }.asTerm
          Match(ordinal.asTerm, entries :+ CaseDef(Wildcard(), None, invalid))
      ).asExprOf[Int => String]

      val decode = Lambda(
        Symbol.spliceOwner,
        MethodType(List("name"))(_ => List(TypeRepr.of[String]), _ => tpe),
        (_, inputs) =>
          val name = inputs.head.asExprOf[String]
          val entries = cases.zip(names).map { (value, wire) =>
            val singleton =
              Select.unique(Ref(symbol.companionModule), value.name)
            CaseDef(Literal(StringConstant(wire)), None, singleton)
          }
          val invalid = '{ Codec.unknownEnum($enumName, $name) }.asTerm
          Match(name.asTerm, entries :+ CaseDef(Wildcard(), None, invalid))
      ).asExprOf[String => A]

      '{ Codec.simpleEnum[A]($encode, $decode) }

  def derive[A <: DBusInterface: Type](using
      quotes: Quotes
  ): Expr[InterfaceDef[A]] =
    import quotes.reflect.{
      Apply,
      Flags,
      Lambda,
      Literal,
      MethodType,
      Select,
      StringConstant,
      Symbol,
      Term,
      TypeRepr,
      asTerm,
      report
    }

    val service = TypeRepr.of[A]
    val contract = service.typeSymbol

    def annotation[T: Type](symbol: Symbol): Option[Term] =
      symbol.getAnnotation(TypeRepr.of[T].typeSymbol)

    val interface = annotation[DBusInterfaceName](contract)
      .map(marker => this.wireName(marker))
      .getOrElse {
        report.errorAndAbort(
          s"${contract.name} needs a @DBusInterfaceName annotation"
        )
      }

    def signature(
        member: Symbol
    ): (List[(String, TypeRepr)], TypeRepr, Boolean) =
      service.memberType(member) match
        case method: MethodType =>
          val curried = method.resType match
            case _: MethodType => true
            case _             => false
          if method.isImplicit || curried then
            report.errorAndAbort(
              s"${member.name} must have one ordinary parameter list"
            )
          (method.paramNames.zip(method.paramTypes), method.resType, true)
        case _: quotes.reflect.PolyType =>
          report.errorAndAbort(s"${member.name} must be monomorphic")
        case byName: quotes.reflect.ByNameType =>
          (Nil, byName.underlying, false)
        case result => (Nil, result, false)

    def codec(tpe: TypeRepr): Expr[Codec[Any]] = tpe.asType match
      case '[t] =>
        val found = Expr.summon[Codec[t]].getOrElse {
          report.errorAndAbort(s"No D-Bus codec for ${tpe.show}")
        }
        '{ Codec.untyped($found) }

    def resultArguments[R: Type]: Expr[Arguments[R]] =
      if TypeRepr.of[R] =:= TypeRepr.of[Unit] then
        '{ Arguments.empty.asInstanceOf[Arguments[R]] }
      else
        val found = Expr.summon[Codec[R]].getOrElse {
          report.errorAndAbort(s"No D-Bus codec for ${Type.show[R]}")
        }
        '{ Arguments.one[R](using $found) }

    def invoke[R: Type](
        member: Symbol,
        parameters: List[(String, TypeRepr)],
        parens: Boolean
    ): Expr[(A, Vector[Any]) => R] =
      val lambda = MethodType(List("service", "arguments"))(
        _ => List(service, TypeRepr.of[Vector[Any]]),
        _ => TypeRepr.of[R]
      )
      Lambda(
        Symbol.spliceOwner,
        lambda,
        (_, inputs) =>
          val target = Select(inputs.head.asInstanceOf[Term], member)
          val values = inputs(1).asExprOf[Vector[Any]]
          val actual = parameters.zipWithIndex.map { case ((_, tpe), index) =>
            tpe.asType match
              case '[t] => '{ $values(${ Expr(index) }).asInstanceOf[t] }.asTerm
          }
          if parens then Apply(target, actual) else target
      ).asExprOf[(A, Vector[Any]) => R]

    def method(member: Symbol, marker: Term): Expr[Method[A]] =
      val (parameters, result, parens) = signature(member)
      val name = Expr(this.wireName(marker, Some(this.snakeCase(member.name))))
      val outName = this.annotationArguments(marker).lift(1) match
        case None => ""
        case Some(Literal(StringConstant(value))) =>
          if value.nonEmpty && (value.length > 255 || !value.matches(
              "[A-Za-z_][A-Za-z0-9_]*"
            ))
          then
            report.errorAndAbort(
              s"Invalid D-Bus output argument name: $value",
              marker.pos
            )
          value
        case Some(value) if value.symbol.name.contains("$default$") => ""
        case Some(value) =>
          report.errorAndAbort(
            "Expected a literal D-Bus output argument name",
            value.pos
          )
      val out = Expr(outName)

      def outputArguments[R: Type]: Expr[Arguments[R]] =
        if outName.nonEmpty && (TypeRepr.of[R] =:= TypeRepr.of[Unit]) then
          report.errorAndAbort(
            s"${member.name} has no D-Bus output argument to name",
            marker.pos
          )
        TypeRepr.of[R].dealias.asType match
          case '[DBusResults[fields]] =>
            val elements = this.tupleElements(TypeRepr.of[fields])
            if elements.size < 2 then
              report.errorAndAbort(
                "DBusResults requires at least two outputs",
                marker.pos
              )
            if outName.nonEmpty then
              report.errorAndAbort(
                "A single out name cannot describe multiple outputs",
                marker.pos
              )
            val codecs = Expr.ofSeq(elements.map(codec))
            '{
              Arguments
                .results[fields & Tuple]($codecs.toVector)
                .asInstanceOf[Arguments[R]]
            }
          case _ => resultArguments[R]

      // The transport supplies the sender, and the generated call inserts it at the declared position.
      val senderIndex = parameters.indexWhere(_._2 =:= TypeRepr.of[UniqueName])
      val wire = parameters.filterNot(_._2 =:= TypeRepr.of[UniqueName])
      if parameters.size - wire.size > 1 then
        report.errorAndAbort(
          s"${member.name} can have at most one UniqueName argument"
        )
      val names =
        Expr.ofList(wire.map(parameter => Expr(this.snakeCase(parameter._1))))
      val codecs = Expr.ofSeq(wire.map(parameter => codec(parameter._2)))
      val inputs = '{ Arguments.fields($codecs.toVector) }
      def withSender[R: Type](
          call: Expr[(A, Vector[Any]) => R]
      ): Expr[(A, UniqueName, Vector[Any]) => R] =
        val index = Expr(senderIndex)
        '{ (service, sender, args) =>
          $call(service, args.patch($index, Vector(sender), 0))
        }

      result.asType match
        case '[Task[r]] =>
          val call = invoke[Task[r]](member, parameters, parens)
          val output = outputArguments[r]
          if senderIndex < 0 then
            '{
              Method.async[A, Vector[Any], r](
                $name,
                $inputs,
                $output,
                $names,
                $out
              )(
                $call
              )
            }
          else
            val contextual = withSender(call)
            '{
              Method.withSender[A, Vector[Any], r](
                $name,
                $inputs,
                $output,
                $names,
                $out
              )($contextual)
            }
        case '[r] =>
          val call = invoke[r](member, parameters, parens)
          val output = outputArguments[r]
          if senderIndex < 0 then
            '{
              Method.sync[A, Vector[Any], r](
                $name,
                $inputs,
                $output,
                $names,
                $out
              )(
                $call
              )
            }
          else
            val contextual = withSender(call)
            '{
              Method.withSender[A, Vector[Any], r](
                $name,
                $inputs,
                $output,
                $names,
                $out
              )((service, sender, args) =>
                zio.ZIO.attempt($contextual(service, sender, args))
              )
            }

    def property(
        members: List[(Symbol, Term)],
        wire: String
    ): Expr[Property[A]] =
      val (getters, setters) = members.partition { (member, _) =>
        signature(member)._1.isEmpty
      }
      if getters.size > 1 || setters.size > 1 then
        report.errorAndAbort(s"Duplicate accessor for property $wire")
      val access = (getters.nonEmpty, setters.nonEmpty) match
        case (true, true)  => "readwrite"
        case (true, false) => "read"
        case (false, true) => "write"
        case _ => report.errorAndAbort(s"No accessors for property $wire")
      def metadata(marker: Term): (String, String, Expr[ChangePolicy]) =
        val args = this.annotationArguments(marker)
        val declaredAccess = args(1).symbol.name
        val change = args
          .lift(2)
          .filterNot(_.symbol.name.contains("default"))
          .fold("Value")(_.symbol.name)
        val policy = change match
          case "Value"       => '{ ChangePolicy.Value }
          case "Invalidates" => '{ ChangePolicy.Invalidates }
          case "Constant"    => '{ ChangePolicy.Constant }
          case "Silent"      => '{ ChangePolicy.Silent }
          case _ =>
            report.errorAndAbort(
              s"Unknown D-Bus property change policy for $wire"
            )
        (declaredAccess, change, policy)
      val metadataValues = members.map { (_, marker) => metadata(marker) }
      val expectedAccess = access match
        case "read"  => "ReadOnly"
        case "write" => "WriteOnly"
        case _       => "ReadWrite"
      if metadataValues.exists(_._1 != expectedAccess) || metadataValues
          .map(_._2)
          .distinct
          .size != 1
      then
        report.errorAndAbort(
          s"Inconsistent property access or change policy for $wire"
        )
      val change = metadataValues.head._3
      val get = getters.headOption.map(_._1)
      val set = setters.headOption.map(_._1)
      val input = set.map { member =>
        val (parameters, result, _) = signature(member)
        if parameters.size != 1 || !(result =:= TypeRepr.of[Unit]) then
          report.errorAndAbort(
            s"Property setter $wire needs one argument and a Unit result"
          )
        parameters.head._2
      }
      val value = get.map(signature(_)._2).orElse(input).get
      if input.exists(tpe => !(tpe =:= value)) then
        report.errorAndAbort(
          s"Property accessors disagree on the type of $wire"
        )
      value.asType match
        case '[v] =>
          val codec = this.propertyCodec[v]
          val name = Expr(wire)
          val read =
            get.map(member => invoke[v](member, Nil, signature(member)._3))
          val write =
            set.map(member => invoke[Unit](member, signature(member)._1, true))
          (read, write) match
            case (Some(getter), Some(setter)) =>
              '{
                Property.readWrite[A, v]($name, $change)(
                  service => $getter(service, Vector.empty),
                  (service, value) => $setter(service, Vector(value))
                )(using $codec)
              }
            case (Some(getter), None) =>
              '{
                Property.read[A, v]($name, $change)(service =>
                  $getter(service, Vector.empty)
                )(using $codec)
              }
            case (None, Some(setter)) =>
              '{
                Property.write[A, v]($name, $change)((service, value) =>
                  $setter(service, Vector(value))
                )(using $codec)
              }
            case _ => report.errorAndAbort(s"No accessors for property $wire")

    def signal(member: Symbol, wire: String): Expr[SignalBinding[A]] =
      if !member.flags.is(Flags.Final) || member.flags.is(Flags.Deferred) then
        report.errorAndAbort(
          s"Signal ${member.name} must be a concrete final val"
        )
      val parameters =
        service.memberType(member).widenTermRefByName.dealias.asType match
          case '[SignalProperty[args]] => this.tupleElements(TypeRepr.of[args])
          case _ =>
            report.errorAndAbort(
              s"Signal ${member.name} needs type SignalProperty[Args]"
            )
      val codecs = Expr.ofSeq(parameters.map(codec))
      val field = '{ (instance: A) =>
        ${ selectSignalField('instance, member.name) }
      }
      '{
        new SignalBinding[A](
          Signal.derived(${ Expr(wire) }, $codecs.toVector, Nil),
          $field
        )
      }

    def selectSignalField(
        instance: Expr[A],
        name: String
    ): Expr[SignalProperty[?]] =
      Select.unique(instance.asTerm, name).asExprOf[SignalProperty[?]]

    val members = contract.declaredMethods
    val methods =
      members.flatMap(member => annotation[DBusMethod](member).map(member -> _))
    val properties = members
      .flatMap(member => annotation[DBusProperty](member).map(member -> _))
      .groupBy { (member, marker) =>
        this.wireName(
          marker,
          Some(this.snakeCase(this.propertyName(member.name)))
        )
      }
      .toList
      .sortBy(_._1)
    val names = methods.map { (member, marker) =>
      this.wireName(marker, Some(this.snakeCase(member.name)))
    }
    if names.distinct.size != names.size then
      report.errorAndAbort("Duplicate D-Bus method names")
    val signals =
      this
        .signalFields(service)
        .map(field => field -> this.signalName(service, field))
    if signals.map(_._2).distinct.size != signals.size then
      report.errorAndAbort("Duplicate D-Bus signal names")
    val signalValues = Expr.ofSeq(signals.map { (field, wire) =>
      signal(field, wire)
    })
    val methodValues = Expr.ofSeq(methods.map(method))
    val propertyValues = Expr.ofSeq(properties.map { (wire, accessors) =>
      property(accessors, wire)
    })
    '{
      new InterfaceDef[A](
        ${ Expr(interface) },
        $methodValues.toVector,
        $propertyValues.toVector,
        signalProperties = $signalValues.toVector
      )
    }

  def proxy[A <: DBusInterface: Type](
      connection: Expr[Connection],
      address: Expr[ObjectAddress]
  )(using quotes: Quotes): Expr[Any] =
    import quotes.reflect.{
      AppliedType,
      Apply,
      MethodType,
      Refinement,
      Select,
      Symbol,
      Term,
      TypeRepr,
      asTerm,
      report
    }

    type Operation = (RemoteProxy, Seq[Any]) => Any
    type Callback = (Signal[?], (Any, Tuple) => Unit)

    val service = TypeRepr.of[A]
    val contract = service.typeSymbol

    def marker[T: Type](symbol: Symbol): Option[Term] =
      symbol.getAnnotation(TypeRepr.of[T].typeSymbol)

    def signature(member: Symbol): (List[(String, TypeRepr)], TypeRepr) =
      service.memberType(member) match
        case method: MethodType =>
          (method.paramNames.zip(method.paramTypes), method.resType)
        case result: quotes.reflect.ByNameType => (Nil, result.underlying)
        case result                            => (Nil, result)

    def methodType(
        parameters: List[(String, TypeRepr)],
        result: TypeRepr
    ): MethodType =
      MethodType(parameters.map(_._1))(_ => parameters.map(_._2), _ => result)

    def replyType(result: TypeRepr): TypeRepr =
      TypeRepr.of[Reply[Any]] match
        case AppliedType(base, _) => base.appliedTo(result)
        case _ => report.errorAndAbort("Could not derive a reply callback type")

    def callbackInvoker(
        parameters: List[TypeRepr],
        callbackType: TypeRepr
    ): Expr[(Any, Tuple) => Unit] =
      callbackType.asType match
        case '[f] =>
          def call(callback: Expr[Any], args: Expr[Tuple]): Expr[Unit] =
            val cast = '{ $callback.asInstanceOf[f] }
            val arguments = parameters.zipWithIndex.map { (parameter, index) =>
              parameter.asType match
                case '[p] =>
                  '{
                    $args.productElement(${ Expr(index) }).asInstanceOf[p]
                  }.asTerm
            }
            Apply(Select.unique(cast.asTerm, "apply"), arguments).asExprOf[Unit]
          '{ (callback: Any, args: Tuple) => ${ call('callback, 'args) } }

    val methods = contract.declaredMethods.flatMap { member =>
      marker[DBusMethod](member).map { annotation =>
        val (parameters, result) = signature(member)
        val output = result.asType match
          case '[Task[r]] => TypeRepr.of[r]
          case _          => result
        (
          member.name,
          this.wireName(annotation, Some(this.snakeCase(member.name))),
          parameters.filterNot(_._2 =:= TypeRepr.of[UniqueName]),
          output
        )
      }
    }
    val properties = contract.declaredMethods.flatMap { member =>
      marker[DBusProperty](member).map { annotation =>
        val (parameters, result) = signature(member)
        val accessor = this.propertyName(member.name)
        (
          member.name,
          this.wireName(annotation, Some(this.snakeCase(accessor))),
          this.wireName(annotation, Some(accessor)),
          parameters,
          result
        )
      }
    }
    val signals = this.signalFields(service).map { field =>
      val parameters =
        service.memberType(field).widenTermRefByName.dealias.asType match
          case '[SignalProperty[args]] => this.tupleElements(TypeRepr.of[args])
          case _ =>
            report.errorAndAbort(
              s"Signal ${field.name} needs type SignalProperty[Args]"
            )
      if parameters.size > 22 then
        report.errorAndAbort(
          s"Proxy signal ${field.name} supports at most 22 callback arguments"
        )
      val function = Symbol
        .requiredClass(s"scala.Function${parameters.size}")
        .typeRef
        .appliedTo(parameters :+ TypeRepr.of[Unit])
      (
        field.name,
        this.signalName(service, field),
        function,
        callbackInvoker(parameters, function)
      )
    }

    val clientMembers = methods.flatMap { (name, _, parameters, output) =>
      List(
        name -> methodType(parameters, output),
        s"${name}Async" -> methodType(
          parameters :+ ("reply" -> replyType(output)),
          TypeRepr.of[Unit]
        )
      )
    } ++ properties.flatMap { (name, _, accessor, parameters, output) =>
      if parameters.isEmpty then
        List(
          name -> output,
          s"Get${accessor}Async" -> methodType(
            List("reply" -> replyType(output)),
            TypeRepr.of[Unit]
          )
        )
      else
        List(
          name -> methodType(parameters, TypeRepr.of[Unit]),
          s"Set${accessor}Async" -> methodType(
            parameters :+ ("reply" -> replyType(TypeRepr.of[Unit])),
            TypeRepr.of[Unit]
          )
        )
    }
    def validate(members: List[String], reserved: Set[String]): Unit =
      if members.distinct.size != members.size || members.exists(
          reserved.contains
        )
      then
        report.errorAndAbort(
          s"Conflicting derived proxy members on ${contract.name}"
        )

    validate(
      clientMembers.map(_._1),
      Set("close", "selectDynamic", "applyDynamic")
    )
    validate(signals.map(_._1), Set("applyDynamic"))
    val clientType = clientMembers.foldLeft(TypeRepr.of[RemoteProxy]) {
      case (parent, (name, member)) =>
        Refinement(parent, name, member)
    }
    val listenerType = signals.foldLeft(TypeRepr.of[SignalListeners]) {
      case (parent, (name, _, callback, _)) =>
        Refinement(
          parent,
          name,
          methodType(List("callback" -> callback), TypeRepr.of[Unit])
        )
    }

    // Capture descriptors when the proxy is built so invocation only runs the generated operation.
    def builder(definition: Expr[InterfaceDef[A]]): Expr[Any] =
      val operations = methods.map { (name, wire, _, _) =>
        '{
          val method = $definition.methods.find(_.name == ${ Expr(wire) }).get
          val sync: Operation = (proxy, args) => proxy.call(method, args)
          val async: Operation = (proxy, args) =>
            proxy.async(proxy.call(method, args.dropRight(1)), args.last)
          List(${ Expr(name) } -> sync, ${ Expr(s"${name}Async") } -> async)
        }
      } ++ properties.map { (name, wire, accessor, parameters, _) =>
        if parameters.isEmpty then
          '{
            val property =
              $definition.properties.find(_.name == ${ Expr(wire) }).get
            val sync: Operation = (proxy, _) => proxy.get(property)
            val async: Operation =
              (proxy, args) => proxy.async(proxy.get(property), args.head)
            List(
              ${ Expr(name) } -> sync,
              ${ Expr(s"Get${accessor}Async") } -> async
            )
          }
        else
          '{
            val property =
              $definition.properties.find(_.name == ${ Expr(wire) }).get
            val sync: Operation =
              (proxy, args) => proxy.set(property, args.head)
            val async: Operation = (proxy, args) =>
              proxy.async(proxy.set(property, args.head), args.last)
            List(
              ${ Expr(name) } -> sync,
              // Structural assignment dispatches the encoded Scala setter name.
              ${ Expr(scala.reflect.NameTransformer.encode(name)) } -> sync,
              ${ Expr(s"Set${accessor}Async") } -> async
            )
          }
      }
      val operationEntries = Expr.ofSeq(operations)
      val callbackEntries =
        Expr.ofSeq(signals.map { (name, wire, _, callback) =>
          val nameExpr = Expr(name)
          val wireExpr = Expr(wire)
          '{
            (
              $nameExpr,
              (
                $definition.signals.find(_.name == $wireExpr).get,
                $callback
              ): Callback
            )
          }
        })
      (clientType.asType, listenerType.asType) match
        case ('[client], '[listeners]) =>
          '{
            ProxyBuilder
              .derived[client & RemoteProxy, listeners & SignalListeners](
                $connection,
                $address,
                $definition,
                $operationEntries.iterator.flatten.toMap,
                $callbackEntries.toMap
              )
          }

    '{ val definition = ${ this.derive[A] }; ${ builder('definition) } }
