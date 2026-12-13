package scbuschecks

import scala.compiletime.error
import scala.compiletime.testing.typeChecks
import scbus.{
  Codec,
  DBusError,
  DBusException,
  ObjectPath,
  Signature,
  UInt8,
  UInt16,
  UInt32,
  UInt64,
  Variant
}

object ComplexTypesTestSuite:
  private inline def rejectsMissingElementCodec(): Unit =
    inline if typeChecks("""
      import scbus.Codec
      case class SensorReading(rawValue: Int)
      case class MeasurementBatch(readings: Vector[SensorReading]) derives Codec
      summon[Codec[MeasurementBatch]]
    """) then
      error(
        "A measurement batch without a sensor reading codec should fail to derive"
      )

  private inline def rejectsEmptyStruct(): Unit =
    inline if typeChecks("""
      import scbus.Codec
      case class Heartbeat() derives Codec
      summon[Codec[Heartbeat]]
    """) then error("An empty D-Bus struct should fail to derive")

  private def hasSignature(value: Variant, expected: String): Unit =
    assert(
      value.signature.value == expected,
      s"Expected $expected, got ${value.signature.value}"
    )

  private def assertSignature[A: Codec](signature: String, value: A): Unit =
    val encoded = Variant(value)
    this.hasSignature(encoded, signature)
    assert(
      encoded.as[A] == value,
      s"Round trip failed for $signature with value $value"
    )

  private enum Mode derives Codec:
    case HTTPServer, Bluetooth, USB

  private def enumSignature(): Unit =
    final case class Request(mode: Mode, alternatives: Vector[Mode])
        derives Codec
    this.assertSignature(
      "(sas)",
      Request(Mode.HTTPServer, Vector(Mode.USB, Mode.Bluetooth))
    )
    assert(Variant(Mode.HTTPServer).as[String] == "http_server")
    assert(Variant("usb").as[Mode] == Mode.USB)
    this.assertSignature("a{ss}", Map("device" -> Mode.Bluetooth))
    try
      Variant(Vector("usb", "USB")).as[Vector[Mode]]
      assert(false, "Expected invalid enum spelling to fail")
    catch
      case e: DBusException =>
        assert(e.error == DBusError.Decoding("Unknown Mode value 'USB'"))
    try
      Variant(42).as[Mode]
      assert(false, "Expected non-string input to fail")
    catch
      case e: DBusException =>
        assert(e.error == DBusError.Decoding("Expected s, received i"))

  private def byteSignature(): Unit =
    this.assertSignature("y", UInt8(0))
    this.assertSignature("y", UInt8(255))

  private def booleanSignature(): Unit =
    this.assertSignature("b", false)
    this.assertSignature("b", true)

  private def int16Signature(): Unit =
    this.assertSignature("n", Short.MinValue)
    this.assertSignature("n", Short.MaxValue)

  private def uint16Signature(): Unit =
    this.assertSignature("q", UInt16(0))
    this.assertSignature("q", UInt16(65535))

  private def int32Signature(): Unit =
    this.assertSignature("i", Int.MinValue)
    this.assertSignature("i", Int.MaxValue)

  private def uint32Signature(): Unit =
    this.assertSignature("u", UInt32(0))
    this.assertSignature("u", UInt32(0xffffffffL))

  private def int64Signature(): Unit =
    this.assertSignature("x", Long.MinValue)
    this.assertSignature("x", Long.MaxValue)

  private def uint64Signature(): Unit =
    this.assertSignature("t", UInt64(BigInt(0)))
    this.assertSignature("t", UInt64(BigInt(1) << 63))
    this.assertSignature("t", UInt64((BigInt(1) << 64) - 1))

  private def doubleSignature(): Unit =
    this.assertSignature("d", -1.25)
    this.assertSignature("d", Double.PositiveInfinity)
    this.assertSignature("d", Double.NegativeInfinity)
    val nan = Variant(Double.NaN)
    this.hasSignature(nan, "d")
    assert(nan.as[Double].isNaN)
    val negativeZero = Variant(-0.0).as[Double]
    assert(java.lang.Double.doubleToRawLongBits(negativeZero) == Long.MinValue)

  private def stringSignature(): Unit =
    this.assertSignature("s", "")
    this.assertSignature("s", "Café 'quoted' \\ path")

  private def objectPathSignature(): Unit =
    this.assertSignature("o", ObjectPath.literal("/org/example/Media/Track42"))

  private def signatureValueSignature(): Unit =
    this.assertSignature("g", Signature.literal(""))
    this.assertSignature("g", Signature.literal("(sa{si}aua(ii))"))

  private def wrappedVariantSignature(): Unit =
    val frequency = Variant(Variant(UInt32(48000)))
    this.hasSignature(frequency, "v")
    assert(frequency.as[Variant].as[UInt32] == UInt32(48000))

  private def audioChannelConfigSignature(): Unit =
    final case class AudioChannelConfig(
        muted: Boolean,
        label: String,
        gainMillibels: Int,
        sampleRateHz: UInt32
    ) derives Codec
    this.assertSignature(
      "(bsiu)",
      AudioChannelConfig(false, "Headphones", -1200, UInt32(48000))
    )

  private def searchQuerySignature(): Unit =
    final case class SearchQuery(text: String) derives Codec
    this.assertSignature("(s)", SearchQuery("Café albums"))

  private def gridPointSignature(): Unit =
    final case class GridPoint(x: Int, y: Int) derives Codec
    val point = Variant(GridPoint(120, -35))
    this.hasSignature(point, "(ii)")
    assert(point.as[GridPoint] == GridPoint(120, -35))
    assert(point.as[(Int, Int)] == (120, -35))
    assert(Variant((56, 78)).as[GridPoint] == GridPoint(56, 78))

  private def mediaMetadataSignature(): Unit =
    val track = ObjectPath.literal("/org/mpris/MediaPlayer2/Track42")
    val metadata = Variant(
      Map(
        "mpris:trackid" -> Variant(track),
        "xesam:title" -> Variant("Night Train"),
        "xesam:artist" -> Variant(Vector("Oscar Peterson Trio")),
        "mpris:length" -> Variant(288000000L)
      )
    )
    this.hasSignature(metadata, "a{sv}")
    val decoded = metadata.as[Map[String, Variant]]
    assert(
      decoded.keySet == Set(
        "mpris:trackid",
        "xesam:title",
        "xesam:artist",
        "mpris:length"
      )
    )
    assert(decoded("mpris:trackid").as[ObjectPath] == track)
    assert(decoded("xesam:title").as[String] == "Night Train")
    assert(
      decoded("xesam:artist").as[Vector[String]] == Vector(
        "Oscar Peterson Trio"
      )
    )
    assert(decoded("mpris:length").as[Long] == 288000000L)

  private def trailOverlaysSignature(): Unit =
    final case class GridPoint(x: Int, y: Int) derives Codec
    val layers = Vector(
      Map("ridge" -> Vector(GridPoint(120, 30), GridPoint(125, 42))),
      Map.empty
    )
    this.assertSignature("aa{sa(ii)}", layers)

  private def trailCheckpointSignature(): Unit =
    final case class GridPoint(x: Int, y: Int) derives Codec
    final case class TrailCheckpoint(
        name: String,
        elevationBySegment: Map[String, Int],
        recordedOffsetsSeconds: Vector[UInt32],
        location: GridPoint
    ) derives Codec
    val checkpoint = TrailCheckpoint(
      "North ridge",
      Map("approach" -> 320),
      Vector(UInt32(0), UInt32(180)),
      GridPoint(120, 30)
    )
    this.assertSignature("(sa{si}au(ii))", checkpoint)

  private def trailSurveySignature(): Unit =
    final case class GridPoint(x: Int, y: Int) derives Codec
    final case class TrailSurvey(
        name: String,
        elevationBySegment: Map[String, Int],
        recordedOffsetsSeconds: Vector[UInt32],
        waypoints: Vector[GridPoint]
    ) derives Codec
    val survey = TrailSurvey(
      "North ridge",
      Map("approach" -> 320),
      Vector(UInt32(0), UInt32(180)),
      Vector(GridPoint(120, 30), GridPoint(125, 42))
    )
    this.assertSignature("(sa{si}aua(ii))", survey)
    this.assertSignature(
      "(sa{si}aua(ii))",
      TrailSurvey("Unsurveyed trail", Map.empty, Vector.empty, Vector.empty)
    )

  private def wirelessScanSignature(): Unit =
    final case class WirelessScanResult(
        ssid: Vector[UInt8],
        signalPercent: UInt8,
        frequencyMHz: UInt32
    ) derives Codec
    val networks = Vector(
      WirelessScanResult(
        Vector(UInt8(76), UInt8(97), UInt8(98)),
        UInt8(82),
        UInt32(5180)
      ),
      WirelessScanResult(Vector.empty, UInt8(23), UInt32(2412))
    )
    this.assertSignature("a(ayyu)", networks)
    this.assertSignature("a(ayyu)", Vector.empty[WirelessScanResult])

  private def manufacturerDataSignature(): Unit =
    val payload = Vector(UInt8(0x02), UInt8(0x15), UInt8(0xff))
    val data = Variant(Map(UInt16(0x004c) -> Variant(payload)))
    this.hasSignature(data, "a{qv}")
    val decoded = data.as[Map[UInt16, Variant]]
    assert(decoded.keySet == Set(UInt16(0x004c)))
    assert(decoded(UInt16(0x004c)).as[Vector[UInt8]] == payload)

  private def managedObjectsSignature(): Unit =
    val battery = ObjectPath.literal("/org/bluez/hci0/dev_00_11_22_33_44_55")
    val interface = "org.bluez.Battery1"
    val objects = Variant(
      Map(battery -> Map(interface -> Map("Percentage" -> Variant(UInt8(87)))))
    )
    this.hasSignature(objects, "a{oa{sa{sv}}}")
    val decoded = objects.as[Map[ObjectPath, Map[String, Map[String, Variant]]]]
    assert(decoded.keySet == Set(battery))
    assert(decoded(battery).keySet == Set(interface))
    assert(decoded(battery)(interface)("Percentage").as[UInt8] == UInt8(87))

  private def playbackPlanSignature(): Unit =
    final case class TimeWindow(startMicros: UInt64, endMicros: UInt64)
        derives Codec
    final case class PlaybackPlan(
        track: ObjectPath,
        window: TimeWindow,
        gain: Double,
        repeat: Boolean
    ) derives Codec
    val plan = PlaybackPlan(
      ObjectPath.literal("/org/example/Media/Track42"),
      TimeWindow(UInt64(BigInt(1000000)), UInt64(BigInt(23000000))),
      0.75,
      false
    )
    this.assertSignature("(o(tt)db)", plan)

  private def calibrationMatrixSignature(): Unit =
    val offsets = Vector(Vector(0, -2, 3), Vector(1, 0, -1))
    this.assertSignature("aai", offsets)

  private def environmentEntriesSignature(): Unit =
    val environment = Vector("LANG" -> "en_US.UTF-8", "TZ" -> "America/Phoenix")
    this.assertSignature("a(ss)", environment)

  private def snapshotLifetime(): Unit =
    val payload = Vector.tabulate(4096)(i => UInt8(i % 256))
    val snapshot = Variant(
      Map("bytes" -> Variant(payload), "empty" -> Variant(Vector.empty[Int]))
    )
    for _ <- 1 to 3 do
      val decoded = snapshot.as[Map[String, Variant]]
      assert(decoded("bytes").as[Vector[UInt8]] == payload)
      assert(decoded("empty").as[Vector[Int]].isEmpty)
    this.assertSignature("a(ss)", Vector("a'b" -> "Café", "" -> "\\"))
    this.assertSignature("a{is}", Map.empty[Int, String])

  private def partialEncodingFailure(): Unit =
    try
      Variant(Vector(1 -> "valid", 2 -> "invalid\u0000string"))
      assert(false, "Expected embedded NUL to be rejected")
    catch case _: IllegalArgumentException => ()
    this.assertSignature("a(is)", Vector(1 -> "valid", 2 -> "also valid"))

  def main(args: Array[String]): Unit =
    this.rejectsMissingElementCodec()
    this.rejectsEmptyStruct()
    this.enumSignature()
    this.byteSignature()
    this.booleanSignature()
    this.int16Signature()
    this.uint16Signature()
    this.int32Signature()
    this.uint32Signature()
    this.int64Signature()
    this.uint64Signature()
    this.doubleSignature()
    this.stringSignature()
    this.objectPathSignature()
    this.signatureValueSignature()
    this.wrappedVariantSignature()
    this.audioChannelConfigSignature()
    this.searchQuerySignature()
    this.gridPointSignature()
    this.mediaMetadataSignature()
    this.trailOverlaysSignature()
    this.trailCheckpointSignature()
    this.trailSurveySignature()
    this.wirelessScanSignature()
    this.manufacturerDataSignature()
    this.managedObjectsSignature()
    this.playbackPlanSignature()
    this.calibrationMatrixSignature()
    this.environmentEntriesSignature()
    this.snapshotLifetime()
    this.partialEncodingFailure()
