package com.github.jeysonflores.scbus
import scala.quoted.*

inline def getMembersName[T](inline instance: T): List[String] = ${
  getMembersNameImpl[T]('instance)
}

def getMembersNameImpl[T: Type](instance: Expr[T])(using Quotes): Expr[List[String]] = {
  import quotes.reflect.*

  val tpe = TypeRepr.of[T]
  val methods = tpe.typeSymbol.memberMethods.map(_.name).filterNot(_.startsWith("<")).distinct
  val fields = tpe.typeSymbol.memberFields.map(_.name).distinct

  // Combine methods and fields and return as a quoted expression
  Expr(methods ++ fields)
}