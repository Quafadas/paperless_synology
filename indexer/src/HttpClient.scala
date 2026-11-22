package frame

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}

final case class HttpResponse(status: Int, headers: Map[String, String], body: Array[Byte]):
  def header(name: String): Option[String] = headers.get(name.toLowerCase)
  def text: String                         = new String(body, UTF_8)

/** A minimal plain-HTTP client over `java.net.Socket` (requests-scala is not published for Scala Native).
  *
  * Sends HTTP/1.0 so the server does not chunk, and reads until the connection closes. Only `http://`
  * is supported; the Synology API is reached over loopback.
  */
object HttpClient:
  final case class Url(host: String, port: Int, path: String)

  def parseUrl(url: String): Url =
    if url.startsWith("https://") then
      throw new IllegalArgumentException(s"https is not supported by the built-in client: $url (see README: HTTPS fallback)")
    require(url.startsWith("http://"), s"not an http URL: $url")
    val rest              = url.stripPrefix("http://")
    val slash             = rest.indexOf('/') match { case -1 => rest.length; case i => i }
    val (hostPort, path0) = rest.splitAt(slash)
    val path              = if path0.isEmpty then "/" else path0
    hostPort.lastIndexOf(':') match
      case -1 => Url(hostPort, 80, path)
      case i  => Url(hostPort.take(i), hostPort.drop(i + 1).toInt, path)

  /** Percent-encodes a form value (RFC 3986 unreserved characters pass through). */
  def encode(s: String): String =
    val sb = new StringBuilder
    for b <- s.getBytes(UTF_8) do
      val c = (b & 0xff).toChar
      if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "-._~".contains(c) then sb.append(c)
      else sb.append('%').append("0123456789ABCDEF".charAt((b >> 4) & 0xf)).append("0123456789ABCDEF".charAt(b & 0xf))
    sb.toString

  def form(params: Seq[(String, String)]): String =
    params.map((k, v) => s"${encode(k)}=${encode(v)}").mkString("&")

  /** POSTs an `application/x-www-form-urlencoded` body (keeps passwords out of URLs and DSM's access log). */
  def postForm(url: String, params: Seq[(String, String)], timeoutMs: Int = 60000): HttpResponse =
    val u    = parseUrl(url)
    val body = form(params).getBytes(US_ASCII)
    val head =
      s"POST ${u.path} HTTP/1.0\r\n" +
        s"Host: ${u.host}:${u.port}\r\n" +
        "User-Agent: frame-indexer\r\n" +
        "Content-Type: application/x-www-form-urlencoded\r\n" +
        s"Content-Length: ${body.length}\r\n" +
        "Connection: close\r\n\r\n"
    val sock = new Socket()
    try
      sock.connect(new InetSocketAddress(u.host, u.port), timeoutMs)
      sock.setSoTimeout(timeoutMs)
      val out = sock.getOutputStream
      out.write(head.getBytes(US_ASCII))
      out.write(body)
      out.flush()
      val buf = new ByteArrayOutputStream
      sock.getInputStream.transferTo(buf)
      parseResponse(buf.toByteArray)
    finally sock.close()

  def parseResponse(raw: Array[Byte]): HttpResponse =
    val split = indexOf(raw, "\r\n\r\n".getBytes(US_ASCII))
    if split < 0 then throw new java.io.IOException("malformed HTTP response: no header terminator")
    val lines  = new String(raw, 0, split, US_ASCII).split("\r\n").toList
    val status = lines.head.split(' ') match
      case Array(_, code, _*) => code.toInt
      case _                  => throw new java.io.IOException(s"malformed status line: ${lines.head}")
    val headers = lines.tail.flatMap { l =>
      l.indexOf(':') match
        case -1 => None
        case i  => Some(l.take(i).trim.toLowerCase -> l.drop(i + 1).trim)
    }.toMap
    val body0 = java.util.Arrays.copyOfRange(raw, split + 4, raw.length)
    val body  = if headers.get("transfer-encoding").exists(_.toLowerCase.contains("chunked")) then dechunk(body0) else body0
    HttpResponse(status, headers, body)

  /** Decodes a chunked body, in case a server chunks despite HTTP/1.0. */
  def dechunk(b: Array[Byte]): Array[Byte] =
    val out = new ByteArrayOutputStream
    var i   = 0
    var go  = true
    while go do
      val eol  = indexOf(b, "\r\n".getBytes(US_ASCII), i)
      if eol < 0 then go = false
      else
        val size = Integer.parseInt(new String(b, i, eol - i, US_ASCII).takeWhile(_ != ';').trim, 16)
        if size == 0 then go = false
        else
          out.write(b, eol + 2, size)
          i = eol + 2 + size + 2
    out.toByteArray

  private def indexOf(hay: Array[Byte], needle: Array[Byte], from: Int = 0): Int =
    var i = from
    while i <= hay.length - needle.length do
      var j = 0
      while j < needle.length && hay(i + j) == needle(j) do j += 1
      if j == needle.length then return i
      i += 1
    -1
