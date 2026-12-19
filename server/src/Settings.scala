package frame

/** What the paperlesspaper offline firmware reads, as found in spike 3 (firmware v0.1.41, source at
  * github.com/paperlesspaper/paperlesspaper-firmware-offline). The one place to change if it moves.
  *
  *   - `/frame/settings.json` (the frame's Settings-JSON-URL) is fetched on every wake, before the image.
  *     It is fixed: the per-wake sleep goes in a header on the image instead, so the frame does not
  *     rewrite its flash on every wake. `downloadUrl` is left out: it is set once over Bluetooth, and
  *     the server would otherwise have to know its own address.
  *   - The image response carries `X-OpenPaper-Sleep-Seconds` (60–86400), which sets the sleep after
  *     this wake. It applies to 200 and 304 answers; after a failed download the firmware retries
  *     after 5 min, 15 min, then hourly, whatever we send.
  */
object Settings:
  /** Update interval the firmware falls back to if a successful answer has no sleep header. */
  val FallbackSec: Int = 3600

  /** Fixed: autoRotation must stay off, or the frame's sensor flips a turned picture by 180 degrees. */
  val json: String = s"""{"timeout":$FallbackSec,"autoRotation":false,"motionWakeup":false}"""

  /** Changes whenever `json` does, so a frame never keeps an outdated copy. */
  val etag: String = f"\"s-${Pick.fnv1a(json)}%016x\""

  val SleepHeader = "X-OpenPaper-Sleep-Seconds"

  /** The firmware ignores values outside 60–86400 seconds. */
  def sleepSeconds(sec: Int): Int = sec.max(60).min(86400)

  /** Status headers the frame sends with every request, and their short names in the server log. */
  val Telemetry: Seq[(String, String)] = Seq(
    "x-openpaper-battery-millivolts" -> "mV",
    "x-openpaper-usb-connected"      -> "usb",
    "x-openpaper-wifi-rssi"          -> "rssi",
    "x-openpaper-wakeup"             -> "wake",
    "x-openpaper-firmware-version"   -> "fw",
    "x-openpaper-display"            -> "display"
  )
