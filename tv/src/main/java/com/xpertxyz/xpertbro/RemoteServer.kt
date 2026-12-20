package com.xpertxyz.xpertbro

import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

// Shared with the phone app (mobile/.../MainActivity.kt): keep both in step.
private const val PORT = 37654
private const val SERVICE = "_xpertbro._tcp"

private const val MAX_CLIENTS = 4      // connections kept; a fifth pushes the oldest out
private const val MAX_LINE = 4096      // bytes in one message
private const val PIN_TRIES = 3        // wrong codes before the connection is dropped
private const val PAIR_MS = 60_000     // an unpaired connection has this long to send the code

/**
 * Lets the phone app drive the browser over the local network. One text line per message.
 *
 *   phone: hello <token or ->     tv: ok            known phone
 *                                 tv: pin           unknown phone: a 6-digit code is now on the TV screen
 *   phone: pin 123456             tv: ok <token>    paired: the phone keeps the token for next time
 *                                 tv: no            wrong code
 *
 * After "ok" every line is a command and goes to [onCommand] on that connection's thread. When a
 * paired phone goes away, [onCommand] gets "lost" so nothing it was holding down stays down.
 * Listens only between [start] and [stop], which the activity ties to being on screen.
 *
 * ponytail: plain TCP. What is typed on the phone crosses the Wi-Fi unencrypted, and pairing does not
 * stop someone who can already rewrite traffic on the network. Run the socket through TLS-PSK or a
 * Noise handshake keyed by the token if that matters.
 * ponytail: paired tokens are never forgotten (clearing the app's data does it). Add a "forget remotes"
 * item to the bar when someone needs to un-pair a phone.
 */
class RemoteServer(
    context: Context,
    private val prefs: SharedPreferences,
    private val showPin: (String?) -> Unit,  // main thread; null hides the code
    private val onCommand: (String) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val clients = ArrayList<Socket>()
    private var server: ServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var shownPin: String? = null // main thread

    private fun tokens() = prefs.getStringSet("remotes", emptySet())!!

    fun start() {
        if (server != null) return
        val s = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
        } catch (e: IOException) {
            Log.w("XpertBro", "remote: cannot listen on $PORT: $e")
            return
        }
        server = s
        thread(name = "remote-accept", isDaemon = true) {
            try {
                while (true) {
                    val c = s.accept()
                    synchronized(clients) {
                        if (clients.size >= MAX_CLIENTS) clients.removeAt(0).close()
                        clients += c
                    }
                    thread(name = "remote-client", isDaemon = true) { serve(c) }
                }
            } catch (_: IOException) { // stop() closed the socket
            }
        }
        // So the phone finds the TV by itself. A fresh listener each time: NsdManager refuses a reused one.
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w("XpertBro", "remote: mDNS failed $code") }
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        registration = listener
        nsd.registerService(NsdServiceInfo().apply {
            serviceName = "XpertBro ${Build.MODEL}"
            serviceType = SERVICE
            port = PORT
        }, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        server?.close()
        server = null
        synchronized(clients) {
            clients.forEach { it.close() }
            clients.clear()
        }
        registration?.let { try { nsd.unregisterService(it) } catch (_: IllegalArgumentException) {} }
        registration = null
        pin(null)
    }

    /** Shows [pin], or with null hides [only] (any code when that is null too). Main thread. */
    private fun pin(pin: String?, only: String? = null) {
        // Two phones can be pairing at once: one giving up must not take the other's code off the screen.
        if (pin == null && only != null && only != shownPin) return
        shownPin = pin
        showPin(pin)
    }

    private fun serve(c: Socket) {
        var paired = false
        try {
            c.tcpNoDelay = true
            c.soTimeout = PAIR_MS
            val input = c.getInputStream().buffered()
            val out = c.getOutputStream()
            fun send(s: String) { out.write("$s\n".toByteArray()); out.flush() }

            val hello = input.line()?.split(' ') ?: return
            if (hello.size != 2 || hello[0] != "hello") return
            if (hello[1] in tokens()) send("ok") else {
                // A new code per connection, shown only on the TV: whoever can read the screen may pair.
                val pin = "%06d".format(random.nextInt(1_000_000))
                main.post { pin(pin) }
                try {
                    send("pin")
                    var tries = 0
                    while (input.line() != "pin $pin") {
                        if (++tries >= PIN_TRIES) return
                        Thread.sleep(1000)
                        send("no")
                    }
                } finally {
                    main.post { pin(null, only = pin) }
                }
                val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                prefs.edit().putStringSet("remotes", tokens() + token).apply()
                send("ok $token")
            }
            c.soTimeout = 0
            paired = true
            while (true) onCommand(input.line() ?: return)
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        } finally {
            c.close()
            synchronized(clients) { clients -= c }
            if (paired) onCommand("lost")
        }
    }
}

/** One line without its newline, null at end of stream. Capped, so a stranger cannot fill memory with one endless line. */
private fun InputStream.line(): String? {
    val b = ByteArrayOutputStream()
    while (true) {
        val c = read()
        if (c < 0) return null
        if (c == '\n'.code) return b.toString("UTF-8")
        if (b.size() >= MAX_LINE) throw IOException("line too long")
        b.write(c)
    }
}
