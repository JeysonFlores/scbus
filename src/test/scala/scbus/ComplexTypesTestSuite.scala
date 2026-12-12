package scbuschecks

import scala.compiletime.error
import scala.compiletime.testing.typeChecks
import scbus.*

object ComplexTypesTestSuite:
  private inline def rejectsMissingElementCodec(): Unit =
    inline if typeChecks("""
      import scbus.*
      case class SensorReading(rawValue: Int)
      case class MeasurementBatch(readings: Vector[SensorReading]) derives Codec
      summon[Codec[MeasurementBatch]]
    """) then
      error(
        "A measurement batch without a sensor reading codec should fail to derive"
      )

  private inline def rejectsEmptyStruct(): Unit =
    inline if typeChecks("""
      import scbus.*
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
    hasSignature(encoded, signature)
    assert(
      encoded.as[A] == value,
      s"Round trip failed for $signature with value $value"
    )

  private enum Mode derives Codec:
    case HTTPServer, Bluetooth, USB

  private def enumSignature(): Unit =
    final case class Request(mode: Mode, alternatives: Vector[Mode])
        derives Codec
    assertSignature(
      "(sas)",
      Request(Mode.HTTPServer, Vector(Mode.USB, Mode.Bluetooth))
    )
    assert(Variant(Mode.HTTPServer).as[String] == "http_server")
    assert(Variant("usb").as[Mode] == Mode.USB)
    assertSignature("a{ss}", Map("device" -> Mode.Bluetooth))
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
    assertSignature("y", UInt8(0))
    assertSignature("y", UInt8(255))

  private def booleanSignature(): Unit =
    assertSignature("b", false)
    assertSignature("b", true)

  private def int16Signature(): Unit =
    assertSignature("n", Short.MinValue)
    assertSignature("n", Short.MaxValue)

  private def uint16Signature(): Unit =
    assertSignature("q", UInt16(0))
    assertSignature("q", UInt16(65535))

  private def int32Signature(): Unit =
    assertSignature("i", Int.MinValue)
    assertSignature("i", Int.MaxValue)

  private def uint32Signature(): Unit =
    assertSignature("u", UInt32(0))
    assertSignature("u", UInt32(0xffffffffL))

  private def int64Signature(): Unit =
    assertSignature("x", Long.MinValue)
    assertSignature("x", Long.MaxValue)

  private def uint64Signature(): Unit =
    assertSignature("t", UInt64(BigInt(0)))
    assertSignature("t", UInt64(BigInt(1) << 63))
    assertSignature("t", UInt64((BigInt(1) << 64) - 1))

  private def doubleSignature(): Unit =
    assertSignature("d", -1.25)
    assertSignature("d", Double.PositiveInfinity)
    assertSignature("d", Double.NegativeInfinity)
    val nan = Variant(Double.NaN)
    hasSignature(nan, "d")
    assert(nan.as[Double].isNaN)
    val negativeZero = Variant(-0.0).as[Double]
    assert(java.lang.Double.doubleToRawLongBits(negativeZero) == Long.MinValue)

  private def stringSignature(): Unit =
    assertSignature("s", "")
    assertSignature("s", "Café 'quoted' \\ path")

  private def objectPathSignature(): Unit =
    assertSignature("o", ObjectPath.literal("/org/example/Media/Track42"))

  private def signatureValueSignature(): Unit =
    assertSignature("g", Signature.literal(""))
    assertSignature("g", Signature.literal("(sa{si}aua(ii))"))

  private def wrappedVariantSignature(): Unit =
    val frequency = Variant(Variant(UInt32(48000)))
    hasSignature(frequency, "v")
    assert(frequency.as[Variant].as[UInt32] == UInt32(48000))

  private def audioChannelConfigSignature(): Unit =
    final case class AudioChannelConfig(
        muted: Boolean,
        label: String,
        gainMillibels: Int,
        sampleRateHz: UInt32
    ) derives Codec
    assertSignature(
      "(bsiu)",
      AudioChannelConfig(false, "Headphones", -1200, UInt32(48000))
    )

  private def searchQuerySignature(): Unit =
    final case class SearchQuery(text: String) derives Codec
    assertSignature("(s)", SearchQuery("Café albums"))

  private def gridPointSignature(): Unit =
    final case class GridPoint(x: Int, y: Int) derives Codec
    val point = Variant(GridPoint(120, -35))
    hasSignature(point, "(ii)")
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
    hasSignature(metadata, "a{sv}")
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
    assertSignature("aa{sa(ii)}", layers)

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
    assertSignature("(sa{si}au(ii))", checkpoint)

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
    assertSignature("(sa{si}aua(ii))", survey)
    assertSignature(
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
    assertSignature("a(ayyu)", networks)
    assertSignature("a(ayyu)", Vector.empty[WirelessScanResult])

  private def manufacturerDataSignature(): Unit =
    val payload = Vector(UInt8(0x02), UInt8(0x15), UInt8(0xff))
    val data = Variant(Map(UInt16(0x004c) -> Variant(payload)))
    hasSignature(data, "a{qv}")
    val decoded = data.as[Map[UInt16, Variant]]
    assert(decoded.keySet == Set(UInt16(0x004c)))
    assert(decoded(UInt16(0x004c)).as[Vector[UInt8]] == payload)

  private def managedObjectsSignature(): Unit =
    val battery = ObjectPath.literal("/org/bluez/hci0/dev_00_11_22_33_44_55")
    val interface = "org.bluez.Battery1"
    val objects = Variant(
      Map(battery -> Map(interface -> Map("Percentage" -> Variant(UInt8(87)))))
    )
    hasSignature(objects, "a{oa{sa{sv}}}")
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
    assertSignature("(o(tt)db)", plan)

  private def calibrationMatrixSignature(): Unit =
    val offsets = Vector(Vector(0, -2, 3), Vector(1, 0, -1))
    assertSignature("aai", offsets)

  private def environmentEntriesSignature(): Unit =
    val environment = Vector("LANG" -> "en_US.UTF-8", "TZ" -> "America/Phoenix")
    assertSignature("a(ss)", environment)

  private def snapshotLifetime(): Unit =
    val payload = Vector.tabulate(4096)(i => UInt8(i % 256))
    val snapshot = Variant(
      Map("bytes" -> Variant(payload), "empty" -> Variant(Vector.empty[Int]))
    )
    for _ <- 1 to 3 do
      val decoded = snapshot.as[Map[String, Variant]]
      assert(decoded("bytes").as[Vector[UInt8]] == payload)
      assert(decoded("empty").as[Vector[Int]].isEmpty)
    assertSignature("a(ss)", Vector("a'b" -> "Café", "" -> "\\"))
    assertSignature("a{is}", Map.empty[Int, String])

  private def partialEncodingFailure(): Unit =
    try
      Variant(Vector(1 -> "valid", 2 -> "invalid\u0000string"))
      assert(false, "Expected embedded NUL to be rejected")
    catch case _: IllegalArgumentException => ()
    assertSignature("a(is)", Vector(1 -> "valid", 2 -> "also valid"))

  def main(args: Array[String]): Unit =
    rejectsMissingElementCodec()
    rejectsEmptyStruct()
    enumSignature()
    byteSignature()
    booleanSignature()
    int16Signature()
    uint16Signature()
    int32Signature()
    uint32Signature()
    int64Signature()
    uint64Signature()
    doubleSignature()
    stringSignature()
    objectPathSignature()
    signatureValueSignature()
    wrappedVariantSignature()
    audioChannelConfigSignature()
    searchQuerySignature()
    gridPointSignature()
    mediaMetadataSignature()
    trailOverlaysSignature()
    trailCheckpointSignature()
    trailSurveySignature()
    wirelessScanSignature()
    manufacturerDataSignature()
    managedObjectsSignature()
    playbackPlanSignature()
    calibrationMatrixSignature()
    environmentEntriesSignature()
    snapshotLifetime()
    partialEncodingFailure()
