package frame

/** A favourite photo as listed by Synology Photos. `space` is "personal" or "shared". */
final case class Favourite(space: String, id: Long, cacheKey: String, filename: String):
  /** Unique across spaces: personal and shared items have separate id sequences. */
  def key: String = s"${space.take(1)}$id"

  /** Cache file name. Includes the cache key, so an edited photo (new cache key) is fetched again. */
  def file: String = s"${key}_${cacheKey.replaceAll("[^A-Za-z0-9_-]", "-")}.jpg".take(132)

/** `code` is the DSM API error code, when the failure was an API error. */
final class SynologyException(msg: String, val code: Option[Int] = None) extends RuntimeException(msg)



/** Calls to the (undocumented) Synology Photos API on `entry.cgi`, following the community notes in
  * github.com/zeichensatz/SynologyPhotosAPI. The favourites and thumbnail calls are configurable in
  * `conf/frame.conf` because the exact calls are confirmed only in spike 2.
  */
final class SynologyApi(conf: Config, http: (String, Seq[(String, String)]) => HttpResponse = HttpClient.postForm(_, _)):
  private val entry = s"${conf.apiBase}/webapi/entry.cgi"

  private def call(params: Seq[(String, String)]): ujson.Value =
    val r = http(entry, params)
    if r.status != 200 then
      val hint = if r.status / 100 == 3 then s" (redirect to ${r.header("location").getOrElse("?")}: DSM may force HTTPS)" else ""
      throw new SynologyException(s"HTTP ${r.status}$hint")
    val json = ujson.read(r.text)
    if !json.obj.get("success").exists(_.boolOpt.contains(true)) then
      val code = json.obj.get("error").flatMap(_.obj.get("code")).flatMap(_.numOpt).map(_.toInt)
      throw new SynologyException(
        s"API error code ${code.fold("?")(_.toString)} for ${params.collectFirst { case ("api", a) => a }.getOrElse("?")}",
        code
      )
    json

  /** Logs in and returns the session ID. With a device token, 2FA accounts skip the OTP. */
  def login(a: Account): String =
    val params = Seq(
      "api"     -> "SYNO.API.Auth",
      "version" -> "6",
      "method"  -> "login",
      "account" -> a.name,
      "passwd"  -> a.password,
      "format"  -> "sid"
    ) ++ a.deviceToken.toSeq.map("device_id" -> _)
    try call(params)("data")("sid").str
    catch
      case e: SynologyException =>
        val hint = e.code.fold("")(c => s" (${SynologyApi.loginHint(c)})")
        throw new SynologyException(s"login failed for ${a.name}: ${e.getMessage}$hint", e.code)

  /** First login of a 2FA account: sends the OTP, asks DSM for a device token and returns it.
    * Store the token as the third column of `conf/credentials`; later logins then need no OTP.
    */
  def deviceToken(a: Account, otp: String): String =
    val params = Seq(
      "api"                 -> "SYNO.API.Auth",
      "version"             -> "6",
      "method"              -> "login",
      "account"             -> a.name,
      "passwd"              -> a.password,
      "format"              -> "sid",
      "otp_code"            -> otp,
      "enable_device_token" -> "yes",
      "device_name"         -> "frame-indexer"
    )
    val data = call(params)("data")
    data.obj.get("did").flatMap(_.strOpt).getOrElse(throw new SynologyException("login succeeded but DSM returned no device token"))

  def logout(sid: String): Unit =
    call(Seq("api" -> "SYNO.API.Auth", "version" -> "6", "method" -> "logout", "_sid" -> sid))
    ()

  /** All favourites in one space, paging until a short page. */
  def favourites(sid: String, space: String): Vector[Favourite] =
    val base = Config.parseParams(conf.favourites.getOrElse(space, throw new SynologyException(s"no favourites call for $space")))
    val out  = Vector.newBuilder[Favourite]
    var offset = 0
    var more   = true
    while more do
      val page = call(
        base ++ Seq(
          "offset"     -> offset.toString,
          "limit"      -> conf.pageSize.toString,
          "additional" -> """["thumbnail","resolution","orientation"]""",
          "_sid"       -> sid
        )
      )
      val items = SynologyApi.parseItems(page, space)
      out ++= items
      offset += conf.pageSize
      more = SynologyApi.listSize(page) == conf.pageSize
    out.result()

  /** The XL thumbnail (1280 px on the short side, upright, no EXIF rotation; spike 2) as JPEG bytes. */
  def thumbnail(sid: String, f: Favourite): Array[Byte] =
    val base = Config.parseParams(conf.thumbnails.getOrElse(f.space, throw new SynologyException(s"no thumbnail call for ${f.space}")))
    val r = http(entry, base ++ Seq("id" -> f.id.toString, "cache_key" -> f.cacheKey, "type" -> "unit", "size" -> "xl", "_sid" -> sid))
    val ct = r.header("content-type").getOrElse("")
    if r.status != 200 || !ct.startsWith("image/") then
      throw new SynologyException(s"thumbnail ${f.key} failed: HTTP ${r.status} $ct ${r.text.take(200)}")
    r.body

object SynologyApi:
  /** What to do about a failed `SYNO.API.Auth` login, by DSM error code. */
  def loginHint(code: Int): String = code match
    case 400       => "wrong account or password; check conf/credentials"
    case 401       => "the account is disabled in DSM"
    case 402       => "permission denied; check the account's Synology Photos application privilege (spike 2: session=SynologyPhotos caused this, so no session is sent)"
    case 403       => "2FA code required: the account has 2FA but no device token is stored; run --device-token <account> <otp> once"
    case 404       => "2FA rejected: the device token was revoked or expired (DSM → Personal → Security → trusted devices); run --device-token <account> <otp> again and replace the token"
    case 406       => "DSM enforces 2FA for this account; set up 2FA, then run --device-token <account> <otp>"
    case 407       => "this IP is blocked by DSM auto-block; unblock it in Control Panel → Security → Protection"
    case 408 | 409 | 410 => "the password expired or must be changed; log in to DSM, change it, update conf/credentials"
    case _         => "see the DSM auth error codes"

  def listSize(page: ujson.Value): Int =
    page("data").obj.get("list").map(_.arr.size).getOrElse(0)

  /** Photos only (videos skipped), with a ready XL thumbnail. Unknown fields are ignored. */
  def parseItems(page: ujson.Value, space: String): Vector[Favourite] =
    page("data").obj.get("list").map(_.arr.toVector).getOrElse(Vector.empty).flatMap { it =>
      val o     = it.obj
      val thumb = o.get("additional").flatMap(_.obj.get("thumbnail")).map(_.obj)
      val isPhoto = o.get("type").flatMap(_.strOpt).forall(_ == "photo")
      val xlReady = thumb.flatMap(_.get("xl")).flatMap(_.strOpt).forall(_ == "ready")
      for
        id       <- o.get("id").flatMap(_.numOpt).map(_.toLong)
        cacheKey <- thumb.flatMap(_.get("cache_key")).flatMap(_.strOpt)
        if isPhoto && xlReady
      yield Favourite(space, id, cacheKey, o.get("filename").flatMap(_.strOpt).getOrElse(""))
    }
