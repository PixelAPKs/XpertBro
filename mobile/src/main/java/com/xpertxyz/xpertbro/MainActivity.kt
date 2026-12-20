package com.xpertxyz.xpertbro

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

// Shared with the TV app (tv/.../RemoteServer.kt, which documents the protocol): keep both in step.
private const val PORT = 37654
private const val SERVICE = "_xpertbro._tcp"
private const val MAX_LINE = 4096

// Feel knobs. Tune with a real phone and a real TV.
private const val POINTER_GAIN = 1.4f   // TV dp per phone dp for a slow, precise drag...
private const val POINTER_ACCEL = 0.12f // ...plus this for every dp the finger covered since the last touch sample...
private const val POINTER_MAX = 5f      // ...up to this, so a quick flick crosses the screen
private const val SCROLL_GAIN = 2.5f    // TV dp scrolled per phone dp of scroll drag
private const val SCROLL_STRIP = 48f    // width in dp of the one-finger scroll strip on the touchpad's right edge
private const val TAP_MS = 250L         // a touch shorter than this that stayed put is a click
private const val CONNECT_MS = 5000
private const val DPAD_SIZE = 0.42f     // D-pad ring radius, as a share of the pad's shorter side
private const val DPAD_OK = 0.36f       // OK button radius, as a share of the ring's

private const val BG = 0xFF0A0D12.toInt()
private const val PANEL = 0xFF111922.toInt()
private const val LINE = 0xFF263241.toInt()
private const val ACCENT = 0xFFF5A623.toInt()
private const val MUTED = 0xFF8A94A3.toInt()

private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK" // Android 17+

/**
 * The phone as a remote for XpertBro on the TV, in one of two modes picked above the pad.
 * Touchpad:
 *   drag -> move the pointer      tap -> click      hold, then drag -> press and hold / select
 *   two fingers, or one finger on the right-edge strip -> scroll
 * D-pad: the TV remote's own keys. Press a direction -> the pointer jumps to the next link,
 *   hold it -> the pointer moves freely, OK -> click (hold for a long-press).
 * Back, Home, Address and Keyboard buttons sit below the pad in both modes.
 * What is typed in the keyboard field appears in whatever field has the cursor on the TV.
 */
class MainActivity : Activity() {
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val ui = Handler(Looper.getMainLooper())
    private val d by lazy { resources.displayMetrics.density }

    private val found = LinkedHashMap<String, String>() // TV name -> address, from mDNS
    private var discovery: NsdManager.DiscoveryListener? = null
    private var link: Link? = null
    private var pinDialog: AlertDialog? = null
    private var typed = "" // what the keyboard field has sent to the TV so far

    private lateinit var connectPage: View
    private lateinit var remotePage: View
    private lateinit var tvList: LinearLayout
    private lateinit var status: TextView
    private lateinit var connectedTo: TextView
    private lateinit var typeField: EditText
    private lateinit var hostField: EditText
    private lateinit var touchpad: View
    private lateinit var dpad: View
    private lateinit var modes: List<TextView> // touchpad, D-pad

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // a remote that sleeps mid-film is no remote
        connectPage = buildConnectPage()
        remotePage = buildRemotePage().apply { visibility = View.GONE }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(BG)
            addView(connectPage, MATCH_PARENT, MATCH_PARENT)
            addView(remotePage, MATCH_PARENT, MATCH_PARENT)
            // Android 15+ draws under the system bars: keep clear of them and of the keyboard.
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                } else @Suppress("DEPRECATION") {
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(LOCAL_NETWORK), 0)
        } else begin()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) begin()
        else status.text = "Allow access to nearby devices in this app's settings: the TV is reached over your Wi-Fi."
    }

    /** Look for TVs, and go straight back to the last one. */
    private fun begin() {
        if (discovery == null) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(s: NsdServiceInfo) = resolve(s)
                override fun onServiceLost(s: NsdServiceInfo) { ui.post { found.remove(s.serviceName); renderFound() } }
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onStartDiscoveryFailed(type: String, code: Int) { ui.post { discovery = null } }
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
            }
            discovery = l
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l)
        }
        // The last TV stays in the address field; unless the user said goodbye to it, walk straight back in.
        val last = prefs.getString("host", null) ?: return
        if (hostField.text.isEmpty()) hostField.setText(last)
        if (link == null && prefs.getBoolean("auto", false)) connect(last)
    }

    // ponytail: old Androids resolve one service at a time, so with several TVs on the network some
    // resolves fail and those TVs are missing from the list. The address field below always works.
    @Suppress("DEPRECATION")
    private fun resolve(s: NsdServiceInfo) = nsd.resolveService(s, object : NsdManager.ResolveListener {
        override fun onResolveFailed(s: NsdServiceInfo, code: Int) {}
        override fun onServiceResolved(s: NsdServiceInfo) {
            val address = s.host?.hostAddress ?: return
            ui.post { found[s.serviceName] = address; renderFound() }
        }
    })

    override fun onStop() {
        discovery?.let { try { nsd.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) {} }
        discovery = null
        found.clear()
        renderFound()
        link?.close()
        link = null
        showRemote(false)
        status.text = ""
        super.onStop()
    }

    // ---- connection -------------------------------------------------------------------------

    private fun connect(host: String) {
        link?.close()
        status.text = "Connecting to $host…"
        link = Link(host).also { it.start() }
    }

    private fun askPin(l: Link, retry: Boolean) {
        if (l !== link) return
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = "6-digit code"
        }
        fun code() = field.text.toString().filter(Char::isDigit)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (retry) "Wrong code, try again" else "Pair with the TV")
            .setMessage("Type the code shown on the TV.")
            .setView(FrameLayout(this).apply {
                setPadding((20 * d).toInt(), 0, (20 * d).toInt(), 0)
                addView(field)
            })
            .setPositiveButton("Pair") { _, _ -> l.pin(code()) }
            .setNegativeButton("Cancel") { _, _ -> l.close() }
            .setOnCancelListener { l.close() }
            .create()
        // Keyboard up straight away, and its Done key pairs: in landscape the keyboard covers the Pair button.
        field.setOnEditorActionListener { _, _, _ -> l.pin(code()); dialog.dismiss(); true }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
        pinDialog = dialog
    }

    private fun onConnected(l: Link) {
        if (l !== link) return
        prefs.edit().putString("host", l.host).putBoolean("auto", true).apply()
        connectedTo.text = "Connected to ${found.entries.firstOrNull { it.value == l.host }?.key ?: l.host}"
        showRemote(true)
    }

    private fun onClosed(l: Link, reason: String?) {
        if (l !== link) return
        link = null
        pinDialog?.dismiss()
        showRemote(false)
        status.text = reason ?: "Disconnected."
    }

    private fun showRemote(show: Boolean) {
        // Either way the keyboard goes, and so does the focus of a field on the page being hidden:
        // a hidden field that still has focus would swallow what is typed next.
        keyboard(false)
        currentFocus?.clearFocus()
        remotePage.visibility = if (show) View.VISIBLE else View.GONE
        connectPage.visibility = if (show) View.GONE else View.VISIBLE
    }

    /**
     * The socket and its writer thread. Commands are queued so the UI thread never touches the network.
     * Pointer and scroll travel is summed while the writer is busy and goes out as one message, so a
     * slow Wi-Fi drops resolution instead of building up lag.
     */
    private inner class Link(val host: String) : Thread("remote-link") {
        private val out = LinkedBlockingQueue<String>() // "" = send the summed motion
        private val pins = LinkedBlockingQueue<String>()
        private val motion = FloatArray(4)               // move x, move y, scroll x, scroll y; guarded by itself
        private var motionQueued = false
        @Volatile private var socket: Socket? = null
        @Volatile private var reason: String? = null     // why the link ended; null = the user closed it
        @Volatile private var closed = false

        fun send(line: String) { out.offer(line) }
        fun pin(pin: String) { pins.offer(pin) }
        fun move(dx: Float, dy: Float) = motion(0, dx, dy)
        fun scroll(dx: Float, dy: Float) = motion(2, dx, dy)

        private fun motion(at: Int, x: Float, y: Float) {
            synchronized(motion) {
                motion[at] += x
                motion[at + 1] += y
                if (motionQueued) return
                motionQueued = true
            }
            out.offer("")
        }

        fun close() {
            closed = true
            interrupt()
            try { socket?.close() } catch (_: IOException) {}
        }

        override fun run() {
            var connected = false
            var pairing = false
            try {
                val s = Socket().also { socket = it }
                s.tcpNoDelay = true // a pointer must not wait for a fuller packet
                s.connect(InetSocketAddress(host, PORT), CONNECT_MS)
                val input = s.getInputStream().buffered()
                val output = s.getOutputStream()
                fun write(t: String) { output.write(t.toByteArray()); output.flush() }

                write("hello ${prefs.getString("token@$host", null) ?: "-"}\n")
                var reply = input.line()
                while (reply == "pin" || reply == "no") {
                    val retry = reply == "no"
                    pairing = true
                    ui.post { askPin(this, retry) }
                    // Wait for the code from the dialog, noticing meanwhile if the TV gives up on us.
                    var pin: String? = null
                    s.soTimeout = 250
                    while (pin == null) {
                        pin = pins.poll()
                        if (pin == null) try { if (input.read() < 0) throw IOException("closed") } catch (_: SocketTimeoutException) {}
                    }
                    s.soTimeout = 0
                    write("pin $pin\n")
                    reply = input.line()
                }
                if (reply == null || !reply.startsWith("ok")) throw IOException("refused")
                reply.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let { prefs.edit().putString("token@$host", it).apply() }
                connected = true
                ui.post { onConnected(this) }

                // The TV sends nothing after the handshake: the end of its stream means the browser left the screen.
                thread(isDaemon = true) {
                    try { while (input.line() != null) {} } catch (_: IOException) {}
                    if (!closed) reason = "XpertBro is no longer open on the TV."
                    close()
                }
                val batch = StringBuilder()
                while (true) {
                    var line: String? = out.take()
                    batch.setLength(0)
                    while (line != null) {
                        if (line.isEmpty()) takeMotion(batch) else batch.append(line).append('\n')
                        line = out.poll()
                    }
                    write(batch.toString())
                }
            } catch (_: IOException) {
                if (!closed) reason = when {
                    connected -> "Lost the connection to the TV."
                    pairing -> "Pairing did not finish. Connect again for a new code."
                    else -> "Could not reach XpertBro at $host. Open it on the TV, on the same Wi-Fi as this phone."
                }
            } catch (_: InterruptedException) {
            } finally {
                try { socket?.close() } catch (_: IOException) {}
                ui.post { onClosed(this, reason) }
            }
        }

        private fun takeMotion(to: StringBuilder) {
            val v = synchronized(motion) { motionQueued = false; motion.copyOf().also { motion.fill(0f) } }
            fun r(x: Float) = (x * 10).roundToInt() / 10f // tenths of a dp; Float.toString is locale-proof
            if (v[0] != 0f || v[1] != 0f) to.append("m ").append(r(v[0])).append(' ').append(r(v[1])).append('\n')
            if (v[2] != 0f || v[3] != 0f) to.append("s ").append(r(v[2])).append(' ').append(r(v[3])).append('\n')
        }
    }

    // ---- screens ----------------------------------------------------------------------------

    private fun box(): Drawable = StateListDrawable().apply {
        fun shape(line: Int) = GradientDrawable().apply {
            cornerRadius = 12 * d
            setColor(PANEL)
            setStroke((1.5f * d).toInt(), line)
        }
        addState(intArrayOf(android.R.attr.state_pressed), shape(ACCENT))
        addState(intArrayOf(), shape(LINE))
    }

    private fun label(text: String, size: Float, color: Int) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
    }

    /** [icon] sits before the text, or above it when [stacked]. */
    private fun button(text: String, icon: Int = 0, stacked: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = box()
        stateListAnimator = null
        if (stacked) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
            textSize = 12f
            setPadding(0, (9 * d).toInt(), 0, (5 * d).toInt())
        } else if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = (8 * d).toInt()
            setPadding((14 * d).toInt(), 0, (16 * d).toInt(), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint
        setSingleLine()
        setTextColor(Color.WHITE)
        setHintTextColor(MUTED)
        background = box()
        setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
    }

    private fun buildConnectPage(): View {
        val gap = (12 * d).toInt()
        val h = (48 * d).toInt()
        tvList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = label("", 14f, ACCENT)
        hostField = field("TV address, e.g. 192.168.1.16").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        val go = { hostField.text.trim().toString().takeIf { it.isNotEmpty() }?.let(::connect); Unit }
        hostField.setOnEditorActionListener { _, _, _ -> go(); true }
        renderFound()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap * 2, gap * 3, gap * 2, gap * 2)
            addView(label("XpertBro Remote", 26f, Color.WHITE))
            addView(label("Open XpertBro on your TV, then pick it here. The phone and the TV must be on the same Wi-Fi.", 15f, MUTED),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap / 2; bottomMargin = gap * 2 })
            addView(tvList, MATCH_PARENT, WRAP_CONTENT)
            addView(label("Or type the TV's address", 13f, MUTED),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap * 2; bottomMargin = gap / 2 })
            addView(LinearLayout(context).apply {
                addView(hostField, LinearLayout.LayoutParams(0, h, 1f).apply { rightMargin = gap })
                addView(button("Connect") { go() }, WRAP_CONTENT, h)
            })
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap * 2 })
        }
    }

    private fun renderFound() {
        if (!::tvList.isInitialized) return
        tvList.removeAllViews()
        if (found.isEmpty()) tvList.addView(label("Looking for TVs…", 15f, MUTED))
        val gap = (12 * d).toInt()
        for ((name, address) in found) {
            tvList.addView(button(name, R.drawable.ic_tv) { connect(address) }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL },
                LinearLayout.LayoutParams(MATCH_PARENT, (56 * d).toInt()).apply { bottomMargin = gap })
        }
    }

    private fun buildRemotePage(): View {
        val gap = (12 * d).toInt()
        val h = (52 * d).toInt()
        val keys = (60 * d).toInt() // the bottom row: icon above label
        connectedTo = label("", 14f, MUTED)
        typeField = field("Type here: it appears on the TV").apply {
            // Visible-password mode: no autocorrect rewriting what was already sent, nothing learned by the keyboard.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
                // Mirror the edit on the TV: backspace what went away, type what is new.
                // ponytail: counts UTF-16 units, so deleting an emoji sends two backspaces. Count graphemes if it matters.
                override fun afterTextChanged(s: Editable) {
                    val now = s.toString().replace('\n', ' ')
                    val keep = now.commonPrefixWith(typed).length
                    repeat(typed.length - keep) { link?.send("bs") }
                    if (now.length > keep) link?.send("t ${now.substring(keep)}")
                    typed = now
                }
            })
            // The keyboard's Go key is Enter on the TV: loads the address, or submits the page's form.
            setOnEditorActionListener { _, _, _ ->
                link?.send("enter")
                typed = ""
                setText("")
                true
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, gap, gap, gap)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(connectedTo, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(button("Disconnect", R.drawable.ic_close) {
                    prefs.edit().putBoolean("auto", false).apply() // a deliberate goodbye: do not walk back in on the next start
                    link?.close()
                }, WRAP_CONTENT, (40 * d).toInt())
            })
            touchpad = Touchpad(context)
            dpad = Dpad(context)
            // A label inside a frame, so icon and text sit together in the middle of a wide button.
            fun mode(text: String, icon: Int, dpadMode: Boolean) = label(text, 14f, MUTED).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
                compoundDrawablePadding = (8 * d).toInt()
                gravity = Gravity.CENTER_VERTICAL
            }.also { t ->
                FrameLayout(context).apply {
                    background = GradientDrawable().apply { cornerRadius = 12 * d; setColor(PANEL) }
                    setOnClickListener { setMode(dpadMode) }
                    addView(t, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT, Gravity.CENTER))
                }
            }
            modes = listOf(mode("Touchpad", R.drawable.ic_touch, false), mode("D-pad", R.drawable.ic_dpad, true))
            addView(LinearLayout(context).apply {
                addView(modes[0].parent as View, LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f).apply { rightMargin = gap / 2 })
                addView(modes[1].parent as View, LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = gap })
            addView(FrameLayout(context).apply {
                addView(touchpad, MATCH_PARENT, MATCH_PARENT)
                addView(dpad, MATCH_PARENT, MATCH_PARENT)
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = gap; bottomMargin = gap })
            setMode(prefs.getBoolean("dpad", false))
            addView(typeField, LinearLayout.LayoutParams(MATCH_PARENT, h).apply { bottomMargin = gap })
            addView(LinearLayout(context).apply {
                fun add(text: String, icon: Int, last: Boolean = false, onClick: () -> Unit) =
                    addView(button(text, icon, stacked = true, onClick = onClick), LinearLayout.LayoutParams(0, keys, 1f).apply { if (!last) rightMargin = gap / 2 })
                add("Back", R.drawable.ic_back) { link?.send("back") }
                add("Home", R.drawable.ic_home) { link?.send("home") }
                // Opens (or closes) the TV's address bar with its address selected, ready to be typed over.
                add("Address", R.drawable.ic_search) { link?.send("bar"); keyboard(true) }
                add("Keyboard", R.drawable.ic_keyboard, last = true) { keyboard(typeField.visibility != View.VISIBLE) }
            })
        }
    }

    /** Touchpad or D-pad in the pad's place; the choice is kept for next time. */
    private fun setMode(dpadMode: Boolean) {
        prefs.edit().putBoolean("dpad", dpadMode).apply()
        touchpad.visibility = if (dpadMode) View.GONE else View.VISIBLE
        dpad.visibility = if (dpadMode) View.VISIBLE else View.GONE
        modes.forEachIndexed { i, b ->
            val on = (i == 1) == dpadMode
            b.setTextColor(if (on) ACCENT else MUTED)
            b.compoundDrawableTintList = ColorStateList.valueOf(if (on) ACCENT else MUTED)
            ((b.parent as View).background as GradientDrawable).setStroke((1.5f * d).toInt(), if (on) ACCENT else LINE)
        }
    }

    private fun keyboard(show: Boolean) {
        typed = "" // first, so clearing the field sends no backspaces
        typeField.setText("")
        typeField.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            typeField.requestFocus()
            typeField.post { imm.showSoftInput(typeField, 0) }
        } else imm.hideSoftInputFromWindow(typeField.windowToken, 0)
    }

    private inner class Touchpad(context: Context) : TextView(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var lastX = 0f
        private var lastY = 0f
        private var downX = 0f
        private var downY = 0f
        private var moved = false   // left the touch slop: a drag, not a tap
        private var multi = false   // a second finger joined: a scroll, until every finger is up
        private var holding = false // long-press sent "d": the TV has a finger down until ours lifts
        private var strip = false   // the touch began on the right-edge strip: one finger scrolls
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LINE; strokeCap = Paint.Cap.ROUND; strokeWidth = 4 * d }

        private val hold = Runnable {
            holding = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            link?.send("d")
        }

        init {
            text = "Drag to move the pointer\nTap to click\nTwo fingers, or the right edge, to scroll\nHold, then drag, to press and hold"
            setPadding(0, 0, (SCROLL_STRIP * d).toInt(), 0) // the hint centres in the pointer area
            gravity = Gravity.CENTER
            setTextColor(MUTED)
            textSize = 14f
            setLineSpacing(6 * d, 1f)
            background = GradientDrawable().apply {
                cornerRadius = 16 * d
                setColor(PANEL)
                setStroke((1.5f * d).toInt(), LINE)
            }
        }

        /** The strip's track: a rounded line down the middle of the right edge. */
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val x = width - SCROLL_STRIP * d / 2
            c.drawLine(x, 20 * d, x, height - 20 * d, paint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val l = link ?: return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                    moved = false; multi = false; holding = false
                    strip = e.x > width - SCROLL_STRIP * d
                    if (!strip) postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    multi = true
                    removeCallbacks(hold)
                }
                // The finger that stays may become pointer 0: restart from where it is, or the scroll jumps.
                MotionEvent.ACTION_POINTER_UP -> {
                    val stays = if (e.actionIndex == 0) 1 else 0
                    lastX = e.getX(stays); lastY = e.getY(stays)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.x - lastX) / d
                    val dy = (e.y - lastY) / d
                    lastX = e.x; lastY = e.y
                    if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                        moved = true
                        removeCallbacks(hold)
                    }
                    if (strip) l.scroll(0f, dy * SCROLL_GAIN)
                    else if (e.pointerCount > 1) l.scroll(dx * SCROLL_GAIN, dy * SCROLL_GAIN)
                    else if (!multi && (moved || holding)) {
                        val gain = min(POINTER_GAIN + POINTER_ACCEL * hypot(dx, dy), POINTER_MAX)
                        l.move(dx * gain, dy * gain)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(hold)
                    if (holding) l.send("u")
                    else if (!strip && !moved && !multi && e.actionMasked == MotionEvent.ACTION_UP && e.eventTime - e.downTime < TAP_MS) {
                        l.send("d"); l.send("u")
                    }
                }
            }
            return true
        }
    }


    /**
     * A round D-pad drawn in the pad's place: OK in the middle, the rest of the pad split into four
     * directions by its diagonals, so a thumb finds them without looking. Each touch is a key held
     * down on the TV until the finger lifts: "kd" on touch, "kr" once it has been held long enough to
     * count as a hold (the TV then moves the pointer freely), "ku" on release.
     */
    private inner class Dpad(context: Context) : View(context) {
        private val around = arrayOf("up", "right", "down", "left") // clockwise from the top, as drawn
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            textAlign = Paint.Align.CENTER
        }
        private val chevron = Path()
        private var pressed: String? = null
        private val held = Runnable { pressed?.let { link?.send("kr $it") } }

        init {
            background = GradientDrawable().apply {
                cornerRadius = 16 * d
                setColor(PANEL)
                setStroke((1.5f * d).toInt(), LINE)
            }
        }

        private fun radius() = min(width, height) * DPAD_SIZE

        private fun keyAt(x: Float, y: Float): String {
            val dx = x - width / 2f
            val dy = y - height / 2f
            return when {
                hypot(dx, dy) < radius() * DPAD_OK -> "ok"
                abs(dx) > abs(dy) -> if (dx > 0) "right" else "left"
                else -> if (dy > 0) "down" else "up"
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val key = keyAt(e.x, e.y)
                    pressed = key
                    link?.send("kd $key")
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    // OK needs no "held" message: the TV's finger simply stays down, which is a long-press.
                    if (key != "ok") postDelayed(held, ViewConfiguration.getKeyRepeatTimeout().toLong())
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(held)
                    pressed?.let { link?.send("ku $it") }
                    pressed = null
                    invalidate()
                }
            }
            return true
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = radius()
            fun circle(radius: Float, fill: Int, line: Int) {
                paint.style = Paint.Style.FILL
                paint.color = fill
                c.drawCircle(cx, cy, radius, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f * d
                paint.color = line
                c.drawCircle(cx, cy, radius, paint)
            }
            circle(r, BG, LINE)
            val ok = pressed == "ok"
            circle(r * DPAD_OK, if (ok) ACCENT else PANEL, if (ok) ACCENT else LINE)
            paint.style = Paint.Style.FILL
            paint.color = if (ok) BG else Color.WHITE
            paint.textSize = r * 0.17f
            c.drawText("OK", cx, cy - (paint.ascent() + paint.descent()) / 2, paint)

            // One chevron pointing up, drawn four times a quarter turn apart.
            val at = cy - r * 0.68f
            val arm = r * 0.11f
            chevron.rewind()
            chevron.moveTo(cx - arm, at + arm / 2)
            chevron.lineTo(cx, at - arm / 2)
            chevron.lineTo(cx + arm, at + arm / 2)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4 * d
            for (i in 0..3) {
                paint.color = if (pressed == around[i]) ACCENT else Color.WHITE
                c.save()
                c.rotate(90f * i, cx, cy)
                c.drawPath(chevron, paint)
                c.restore()
            }

            // The hint only where it fits under the ring.
            paint.style = Paint.Style.FILL
            paint.color = MUTED
            paint.textSize = 13 * d
            if (cy + r + 34 * d < height) c.drawText("Press: jump to the next link  ·  Hold: move freely", cx, height - 16 * d, paint)
        }
    }
}

/** One line without its newline, null at end of stream. Capped, so a wrong address cannot fill memory with one endless line. */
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
