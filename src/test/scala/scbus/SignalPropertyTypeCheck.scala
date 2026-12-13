package scbus

import scala.compiletime.error
import scala.compiletime.testing.typeChecks

object SignalPropertyTypeCheck:
  inline def verify(): Unit =
    inline if typeChecks("""
      val signal = Option.empty[scbus.SignalProperty[(Int, String)]].get
      signal.emit("wrong", 1)
    """) then
      error("Signal arguments with reversed types should fail to compile")

    inline if typeChecks("""
      val signal = Option.empty[scbus.SignalProperty[(Int, String)]].get
      signal.emit(1)
    """) then
      error("Signal calls with missing arguments should fail to compile")

    inline if !typeChecks("""
      val signal = Option.empty[scbus.SignalProperty[(Int, String, Boolean, Long)]].get
      signal.emit(1, "ok", true, 2L)
    """) then
      error("A signal with four correctly typed arguments should compile")

  this.verify()
