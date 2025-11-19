package com.github.jeysonflores.scbus
package domain

import scala.collection.immutable.HashMap

class DBusContainer(open_char: Char, close_char: Char)

object arrayContainer {
  val open_char = 'a'
}

object DBusTypes {
  val structContainer = new DBusContainer('(', ')')
  val dictContainer = new DBusContainer('{', '}')

  val datatypeToDBusAnnotation: HashMap[Class[_], String] = HashMap(
    classOf[Byte] -> "y",
    classOf[Boolean] -> "b",
    classOf[Short] -> "n", // int16
    classOf[Int] -> "i", // int32
    classOf[Long] -> "x", // int64
    classOf[Double] -> "d", // double
    classOf[Float] -> "d", // also double
    classOf[String] -> "s"
  )

  val DBusAnnotationToDatatype: HashMap[String, Class[_]] = HashMap(
    "b" -> classOf[Boolean], // Boolean to Boolean
    "y" -> classOf[Byte], // Byte to Byte
    "n" -> classOf[Short], // Int16 to Short
    "q" -> classOf[Short], // Uint16 to Short
    "i" -> classOf[Int], // Int32 to Int
    "u" -> classOf[Int], // Uint32 to Int
    "x" -> classOf[Long], // Int64 to Long
    "t" -> classOf[Long], // Uint64 to Long
    "d" -> classOf[Double], // Double to Double
    "s" -> classOf[String], // String to String
    "o" -> classOf[String], // ObjectPath to String
    "g" -> classOf[String], // Signature to String
    "h" -> classOf[String] // UnixFd to String
  )
}
