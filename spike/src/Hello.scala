package frame

import java.net.{InetSocketAddress, ServerSocket}
import java.nio.charset.StandardCharsets.US_ASCII

/** Spike 1: proves a Scala Native binary runs on the DS118.
  *
  * Prints the local time from libc `localtime_r` and the slot plan, then serves one line on :8090
  * (or the port given) so you can `curl http://<nas>:8090/` from a laptop. Ctrl-C to stop.
  * Pass `--once` to exit after printing, without opening a socket.
  */
object Hello:
  def status(): String =
    val epoch           = LocalTime.epochNow()
    val (date, sec)     = LocalTime.at(epoch)
    val (slot, sleep)   = Slots.plan(sec)
    f"ok $date ${sec / 3600}%02d:${sec / 60 % 60}%02d:${sec % 60}%02d local, slot $slot, next wake in ${sleep / 60} min" +
      s", os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")}"

  def main(args: Array[String]): Unit =
    println(status())
    if !args.contains("--once") then
      val port = args.headOption.flatMap(_.toIntOption).getOrElse(8090)
      val ss   = new ServerSocket()
      ss.setReuseAddress(true)
      ss.bind(new InetSocketAddress("0.0.0.0", port))
      println(s"listening on :$port")
      while true do
        val s = ss.accept()
        try
          val body = status() + "\n"
          s.getOutputStream.write(s"HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body".getBytes(US_ASCII))
        finally s.close()
