package scbus

final case class Signature private (value: String)

object Signature:
  private[scbus] val maxBytes = 255
  private[scbus] val basic = "ybnqiuxtdsogh"

  def literal(value: String): Signature =
    require(
      value.length <= maxBytes,
      "D-Bus signatures are limited to 255 bytes"
    )
    this.validate(value)
    new Signature(value)

  private def validate(value: String): Unit =
    def fail(): Nothing = throw new IllegalArgumentException(
      s"Invalid D-Bus signature: $value"
    )
    def complete(index: Int, arrays: Int, structs: Int): Int =
      if index >= value.length || arrays > 32 || structs > 32 then fail()
      value(index) match
        case code if this.basic.contains(code) || code == 'v' => index + 1
        case 'a' if value.lift(index + 1).contains('{') =>
          val key = index + 2
          if !value.lift(key).exists(this.basic.contains(_)) then fail()
          val end = complete(key + 1, arrays + 1, structs + 1)
          if !value.lift(end).contains('}') then fail()
          end + 1
        case 'a' => complete(index + 1, arrays + 1, structs)
        case '(' =>
          var end = complete(index + 1, arrays, structs + 1)
          while !value.lift(end).contains(')') do
            end = complete(end, arrays, structs + 1)
          end + 1
        case _ => fail()
    var index = 0
    while index < value.length do index = complete(index, 0, 0)
