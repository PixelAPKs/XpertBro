package com.xpertxyz.xpertbro

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.min

private const val TAG = "XpertBro" // timings: adb shell setprop log.tag.XpertBro DEBUG
private const val DEFAULT_HOME = "https://xpertxyz.in"
private const val SEARCH = "https://www.google.com/search?q="

// Feel knobs. Tune on a real TV with a real remote.
private const val SNAP_MS = 80L       // cursor glide to a snapped target
private const val PAGE_SCROLL = 0.4f  // share of the screen scrolled when nothing is left to snap to
private const val SNAP_RETRIES = 10   // how often a snap waits for a scrolling page, SNAP_RETRY_MS apart
private const val SNAP_RETRY_MS = 50L
private const val FREE_MIN = 250f     // free-mode cursor speed in dp/s when a hold starts...
private const val FREE_MAX = 1400f    // ...and once it has been held for FREE_RAMP seconds
private const val FREE_RAMP = 1.2f
private const val MENU_HOLD_MS = 500L // hold BACK this long for the address bar
private const val TOP_HITS = 2        // UP presses against the top of the page that bring the address bar down...
private const val TOP_PUSH_S = 0.35f  // ...or seconds of holding UP against it
private const val BAR_MS = 150L       // address bar slide
private const val REMOTE_MAX = 2000f  // largest pointer / scroll step, in dp, accepted from the phone in one message

// Android 17+: needed for the phone remote's connection and for pages on the local network (a router's admin page).
private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

// Address bar colours, taken from xpertxyz.in: near-black navy, slate panels, amber accent.
private const val BAR_BG = 0xF20A0D12.toInt()
private const val BAR_FIELD = 0xFF111922.toInt()
private const val BAR_LINE = 0xFF263241.toInt()
private const val BAR_ACCENT = 0xFFF5A623.toInt()

// Lite mode stylesheet. Measured on the 2 GB Mali-G31 TV with xpertxyz.in:
//   animations/transitions off -> idle page 8 fps -> 60 fps, a snap 290 ms -> 19 ms
//   blur/filter effects off    -> scrolling 51 -> ~115 frames in 4 s (median frame 140 ms -> 40 ms)
// Animations are cut to a near-zero single run rather than removed, so "fade in" content still ends up visible.
// ponytail: filter:none also drops harmless filters (an icon recoloured with invert() goes back to its file
// colour) and iframes are not covered. Narrow the rule or inject per frame if a real site suffers.
private const val LITE_CSS = "*,*::before,*::after{animation-duration:.001s!important;animation-delay:0s!important;" +
    "animation-iteration-count:1!important;transition-duration:0s!important;transition-delay:0s!important;" +
    "scroll-behavior:auto!important;backdrop-filter:none!important;filter:none!important}"

// The phone's D-pad, by the names it sends.
private val REMOTE_KEYS = mapOf(
    "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN,
    "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
    "ok" to KeyEvent.KEYCODE_DPAD_CENTER,
)

// Directions are KEYCODE_DPAD_x - KEYCODE_DPAD_UP: 0=up 1=down 2=left 3=right (snap.js uses the same).
private val DX = intArrayOf(0, 0, -1, 1)
private val DY = intArrayOf(-1, 1, 0, 0)

/**
 * D-pad press  -> cursor snaps to the nearest clickable thing in that direction (assets/snap.js).
 * D-pad hold   -> cursor moves freely; pushing against a screen edge scrolls.
 * OK           -> real tap at the cursor.   BACK -> history back.
 * UP twice at the top of the page, hold BACK, or MENU -> address bar. DOWN / BACK closes it.
 * The phone app (the :mobile module) drives the same cursor as a touchpad through [RemoteServer].
 *
 * The cursor is a native view moved by translation only, so it never waits on the page.
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var cursor: CursorView
    private lateinit var bar: LinearLayout
    private lateinit var address: EditText
    private lateinit var backButton: ImageButton
    private lateinit var pinView: TextView
    private val remote by lazy { RemoteServer(this, prefs, ::showPin, ::onRemote) }
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private val snapJs by lazy { assets.open("snap.js").bufferedReader().use { it.readText() } }
    private val density by lazy { resources.displayMetrics.density }
    private val wheelTick by lazy { ViewConfiguration.get(this).scaledVerticalScrollFactor }

    private var cx = 0f            // cursor tip, px, WebView coordinates
    private var cy = 0f
    private var snapping = false   // a snap query is on its way to the page and back
    private var held = -1          // direction being held (free mode), -1 = none
    private var heldFor = 0f       // seconds
    private var lastFrame = 0L
    private var tapDown = 0L       // 0 = OK is not down
    private var menuFromBack = false
    private var barOpen = false
    private var topHits = 0        // UP presses in a row that found nothing above and nothing to scroll
    private var topPush = 0f       // seconds the held cursor has pushed against the top of the page

    // Pointer and scroll travel from the phone, in dp, summed by its network thread until the next frame.
    private val pending = FloatArray(4) // move x, move y, scroll x, scroll y; guarded by itself
    private var pendingPosted = false

    private var home: String
        get() = prefs.getString("home", DEFAULT_HOME)!!
        set(v) = prefs.edit().putString("home", v).apply()

    // On unless switched off on low-RAM devices: those are the ones that cannot afford page effects.
    private var lite: Boolean
        get() = prefs.getBoolean("lite", getSystemService(ActivityManager::class.java).isLowRamDevice)
        set(v) = prefs.edit().putBoolean("lite", v).apply()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = object : WebViewClient() {
                // Stay in the browser for web links; never hand a page-supplied intent:/market:/tel: URL to other apps.
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) =
                    r.url.scheme != "http" && r.url.scheme != "https"

                // As soon as the new page shows, and again when it has loaded in case the page rebuilt itself.
                override fun onPageCommitVisible(v: WebView, url: String) = applyLite()
                override fun onPageFinished(v: WebView, url: String) = applyLite()
            }
        }
        cursor = CursorView(this)
        buildBar()
        pinView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { // opaque: it must be readable over any page
                cornerRadius = 12 * density
                setColor(BAR_FIELD)
                setStroke((2 * density).toInt(), BAR_ACCENT)
            }
            setPadding((28 * density).toInt(), (16 * density).toInt(), (28 * density).toInt(), (16 * density).toInt())
            visibility = View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(web, MATCH_PARENT, MATCH_PARENT)
            addView(bar, MATCH_PARENT, WRAP_CONTENT) // drawn over the page: showing it never resizes the WebView
            addView(cursor, cursor.size, cursor.size)
            addView(pinView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        })
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(LOCAL_NETWORK), 0)
        }
        web.requestFocus()
        web.post { moveTo(web.width / 2f, web.height / 2f, animate = false) }
        web.loadUrl(home)
        Toast.makeText(this, "Address bar: press UP at the top of a page, or hold BACK", Toast.LENGTH_LONG).show()
    }

    // The remote listens only while the browser is on screen.
    override fun onResume() { super.onResume(); web.onResume(); remote.start() }
    override fun onPause() { remote.stop(); stopFree(); web.onPause(); super.onPause() }
    override fun onDestroy() { web.destroy(); super.onDestroy() }

    // ---- keys -------------------------------------------------------------------------------

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (barOpen) {
            // The bar is plain native focus UI: LEFT/RIGHT/OK reach it untouched. DOWN, BACK or MENU closes it.
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    if (!down) {
                        // The release of the BACK hold that opened the bar must not close it again.
                        if (e.keyCode == KeyEvent.KEYCODE_BACK && menuFromBack) menuFromBack = false else hideBar()
                    }
                    return true
                }
                // Swallowed: UP in the field would drop the select-all, and typing must replace the old address.
                KeyEvent.KEYCODE_DPAD_UP -> return true
            }
            return super.dispatchKeyEvent(e)
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val dir = e.keyCode - KeyEvent.KEYCODE_DPAD_UP
                when {
                    !down -> if (dir == held) stopFree()
                    e.repeatCount == 0 -> snap(dir)
                    held < 0 -> startFree(dir)
                }
                return true
            }
            // ponytail: ENTER counts as OK because many remotes send it, so a physical keyboard's
            // Enter taps instead of submitting a form. Split by input device if keyboards matter.
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) tap(down)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (!down) showBar()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (down) {
                    if (e.repeatCount == 0) menuFromBack = false
                    // isLongPress is the system's own flag; the timer covers remotes whose repeats lack it.
                    else if (!menuFromBack && (e.isLongPress || e.eventTime - e.downTime > MENU_HOLD_MS)) {
                        menuFromBack = true
                        showBar()
                    }
                } else if (!menuFromBack && !e.isCanceled) {
                    if (web.canGoBack()) web.goBack() else finish()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    // ---- snap -------------------------------------------------------------------------------

    private fun snap(dir: Int, attempt: Int = 0) {
        if (attempt == 0) {
            if (snapping || web.width == 0) return
            snapping = true
        }
        val t0 = SystemClock.uptimeMillis()
        val wait = attempt < SNAP_RETRIES // the last attempt takes the page as it is
        web.evaluateJavascript("window.__xb?__xb($dir,${cx / web.width},${cy / web.height},$wait):'!'") { r ->
            val p = r.trim('"').split(',')
            when {
                // This document has no snap script yet (new page): install it and ask again.
                p[0] == "!" && wait -> {
                    web.evaluateJavascript(snapJs, null)
                    snap(dir, attempt + 1)
                }
                // The page is still scrolling: targets are moving, ask again once it settles.
                p[0] == "~" -> web.postDelayed({ snap(dir, attempt + 1) }, SNAP_RETRY_MS)
                else -> {
                    snapping = false
                    // ponytail: "top of the page" is the main document's scroll position. A page that scrolls
                    // inside its own div always looks like it is at the top; hold BACK / MENU still work there.
                    val atTop = p.size != 3 && dir == 0 && !web.canScrollVertically(-1)
                    topHits = if (atTop) topHits + 1 else 0
                    when {
                        p.size == 3 -> moveTo(p[0].toFloat() * web.width, p[1].toFloat() * web.height, animate = true)
                        topHits >= TOP_HITS -> showBar()
                        // Nothing clickable that way: scroll, the next press finds what comes into view.
                        else -> scroll(dir, (if (dir > 1) web.width else web.height) * PAGE_SCROLL)
                    }
                    if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(
                        TAG, "dir=$dir " + (if (p.size == 3) "snap to ${cx.toInt()},${cy.toInt()} js=${p[2]}ms" else "scroll") +
                            " roundtrip=${SystemClock.uptimeMillis() - t0}ms attempt=$attempt"
                    )
                }
            }
        }
    }

    // ---- free mode --------------------------------------------------------------------------

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (held < 0) return
            val dt = (now - lastFrame) / 1e9f
            lastFrame = now
            heldFor += dt
            val step = density * (FREE_MIN + (FREE_MAX - FREE_MIN) * min(heldFor / FREE_RAMP, 1f)) * dt
            val x = cx + DX[held] * step
            val y = cy + DY[held] * step
            val inX = x.coerceIn(0f, web.width - 1f)
            val inY = y.coerceIn(0f, web.height - 1f)
            if (inX != x || inY != y) {
                if (held == 0 && !web.canScrollVertically(-1)) {
                    topPush += dt
                    if (topPush > TOP_PUSH_S) return showBar()
                } else scroll(held, step) // pushing against an edge scrolls instead
            }
            moveTo(inX, inY, animate = false)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun startFree(dir: Int) {
        held = dir
        heldFor = 0f
        topPush = 0f
        lastFrame = System.nanoTime()
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun stopFree() {
        held = -1
    }

    // ---- cursor -> page ---------------------------------------------------------------------

    private fun moveTo(x: Float, y: Float, animate: Boolean) {
        cx = x
        cy = y
        // At the right/bottom edge the arrow would hang off screen: mirror it around its tip.
        cursor.scaleX = if (x > web.width - cursor.size) -1f else 1f
        cursor.scaleY = if (y > web.height - cursor.size) -1f else 1f
        cursor.animate().cancel()
        if (animate) {
            cursor.animate().translationX(x - cursor.tip).translationY(y - cursor.tip).setDuration(SNAP_MS).start()
        } else {
            cursor.translationX = x - cursor.tip
            cursor.translationY = y - cursor.tip
        }
        mouse(MotionEvent.ACTION_HOVER_MOVE) // real mouse-move: :hover styles and hover menus work
    }

    /** Mouse wheel at the cursor: Chromium scrolls whatever scroller is under it, nested ones included. */
    private fun scroll(dir: Int, px: Float) =
        mouse(MotionEvent.ACTION_SCROLL, h = DX[dir] * px / wheelTick, v = -DY[dir] * px / wheelTick)

    private val mouseProps = arrayOf(MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_MOUSE })
    private val mouseCoords = arrayOf(MotionEvent.PointerCoords())

    private fun mouse(action: Int, h: Float = 0f, v: Float = 0f) {
        val t = SystemClock.uptimeMillis()
        mouseCoords[0].apply {
            x = cx
            y = cy
            setAxisValue(MotionEvent.AXIS_HSCROLL, h)
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
        }
        val ev = MotionEvent.obtain(t, t, action, 1, mouseProps, mouseCoords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        web.dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    /** OK down/up -> finger down/up at the cursor, so a tap is a trusted click and holding OK is a long-press. */
    private fun tap(down: Boolean) {
        val t = SystemClock.uptimeMillis()
        if (down) tapDown = t else if (tapDown == 0L) return // an "up" whose "down" went to another window
        val ev = MotionEvent.obtain(tapDown, t, if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP, cx, cy, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        web.dispatchTouchEvent(ev)
        ev.recycle()
        if (!down) tapDown = 0L
    }

    // ---- address bar ------------------------------------------------------------------------

    private fun buildBar() {
        val d = density
        // On a TV, focus is the only pointer the bar has: the focused item gets the amber outline.
        fun box() = StateListDrawable().apply {
            fun shape(line: Int) = GradientDrawable().apply {
                cornerRadius = 8 * d
                setColor(BAR_FIELD)
                setStroke((2 * d).toInt(), line)
            }
            addState(intArrayOf(android.R.attr.state_focused), shape(BAR_ACCENT))
            addState(intArrayOf(), shape(BAR_LINE))
        }
        fun button(label: String, icon: Int, onClick: (Button) -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = box()
            minHeight = 0
            minimumHeight = 0
            setPadding((12 * d).toInt(), 0, (16 * d).toInt(), 0)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = (6 * d).toInt()
            setOnClickListener { onClick(this) }
        }
        fun iconButton(icon: Int, label: String, onClick: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = label
            background = box()
            setOnClickListener { onClick() }
        }
        // The bolt lights up while Lite mode is on.
        fun showLite(b: Button) {
            b.text = liteLabel()
            b.compoundDrawableTintList = ColorStateList.valueOf(if (lite) BAR_ACCENT else Color.WHITE)
        }
        address = EditText(this).apply {
            hint = "Search or type a web address"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSingleLine()
            setSelectAllOnFocus(true)
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8A94A3.toInt())
            highlightColor = 0x66F5A623
            textSize = 16f
            background = box()
            setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
            // The keyboard's Go key loads the address.
            setOnEditorActionListener { _, _, _ -> go(); true }
        }
        val h = (40 * d).toInt()
        val gap = (8 * d).toInt()
        bar = LinearLayout(this).apply {
            setBackgroundColor(BAR_BG)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(gap * 2, gap, gap * 2, gap)
            visibility = View.INVISIBLE // invisible, not gone: it keeps its height for the slide
            backButton = iconButton(R.drawable.ic_back, "Back") { web.goBack(); hideBar() }
            addView(backButton, h + gap, h)
            addView(iconButton(R.drawable.ic_home, "Home") { web.loadUrl(home); hideBar() },
                LinearLayout.LayoutParams(h + gap, h).apply { leftMargin = gap })
            addView(address, LinearLayout.LayoutParams(0, h, 1f).apply { leftMargin = gap; rightMargin = gap })
            // Stays open after a press so the new state is visible and one more press undoes it.
            addView(button("", R.drawable.ic_bolt) { lite = !lite; showLite(it); applyLite() }.also(::showLite),
                LinearLayout.LayoutParams(WRAP_CONTENT, h).apply { rightMargin = gap })
            addView(button("Set as homepage", R.drawable.ic_pin) {
                typed()?.let {
                    home = it
                    Toast.makeText(this@MainActivity, "Homepage: $it", Toast.LENGTH_SHORT).show()
                }
            }, WRAP_CONTENT, h)
        }
    }

    /** What is in the address field as a URL; null when it is empty. */
    private fun typed() = address.text.trim().toString().takeIf { it.isNotEmpty() }?.let(::toUrl)

    private fun go() {
        typed()?.let { web.loadUrl(it); hideBar() }
    }

    private fun showBar() {
        stopFree()
        topHits = 0
        if (barOpen) return
        barOpen = true
        address.setText(web.url)
        backButton.isEnabled = web.canGoBack() // disabled = dimmed and skipped by focus
        backButton.imageAlpha = if (backButton.isEnabled) 255 else 70
        cursor.visibility = View.INVISIBLE
        bar.visibility = View.VISIBLE
        bar.translationY = -bar.height.toFloat()
        bar.animate().translationY(0f).setDuration(BAR_MS).start()
        address.requestFocus()
    }

    private fun hideBar() {
        barOpen = false
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(bar.windowToken, 0)
        web.requestFocus()
        cursor.visibility = View.VISIBLE
        bar.animate().translationY(-bar.height.toFloat()).setDuration(BAR_MS)
            .withEndAction { bar.visibility = View.INVISIBLE }.start()
    }

    // ---- phone remote -----------------------------------------------------------------------

    private fun showPin(pin: String?) {
        pinView.text = "Phone remote pairing code\n${pin?.chunked(3)?.joinToString(" ")}"
        pinView.visibility = if (pin == null) View.GONE else View.VISIBLE
    }

    /** One command line from a paired phone. Runs on that connection's network thread. */
    private fun onRemote(line: String) {
        val cmd = line.substringBefore(' ')
        val arg = line.substringAfter(' ', "")
        if (cmd == "m" || cmd == "s") {
            // Touchpad travel arrives faster than frames: sum it here, apply it once per frame.
            val v = arg.split(' ').mapNotNull { it.toFloatOrNull()?.takeIf(Float::isFinite)?.coerceIn(-REMOTE_MAX, REMOTE_MAX) }
            if (v.size != 2) return
            val at = if (cmd == "m") 0 else 2
            synchronized(pending) {
                pending[at] += v[0]
                pending[at + 1] += v[1]
                if (pendingPosted) return
                pendingPosted = true
            }
            web.postOnAnimation(::applyPending)
        } else runOnUiThread {
            when (cmd) {
                "d" -> if (!barOpen) tap(true)   // finger down / up at the cursor: tap, or press and hold
                "u" -> tap(false)
                "t" -> type(arg)
                "bs" -> key(KeyEvent.KEYCODE_DEL)
                "enter" -> if (barOpen) go() else key(KeyEvent.KEYCODE_ENTER)
                "back" -> if (barOpen) hideBar() else if (web.canGoBack()) web.goBack()
                "home" -> { if (barOpen) hideBar(); web.loadUrl(home) }
                "bar" -> if (barOpen) hideBar() else showBar()
                "kd", "kr", "ku" -> REMOTE_KEYS[arg]?.let { remoteKey(cmd, it) } // D-pad key down / held / up
                "lost" -> { stopFree(); tap(false) } // the phone went away mid-press: let go for it
            }
        }
    }

    private fun applyPending() {
        val mx: Float; val my: Float; val sx: Float; val sy: Float
        synchronized(pending) {
            mx = pending[0]; my = pending[1]; sx = pending[2]; sy = pending[3]
            pending.fill(0f)
            pendingPosted = false
        }
        if (barOpen || web.width == 0) return
        stopFree()
        // Two fingers drag the page like a touchscreen: finger up = page content up.
        if (sx != 0f || sy != 0f) mouse(MotionEvent.ACTION_SCROLL, h = -sx * density / wheelTick, v = sy * density / wheelTick)
        if (mx != 0f || my != 0f) {
            moveTo((cx + mx * density).coerceIn(0f, web.width - 1f), (cy + my * density).coerceIn(0f, web.height - 1f), animate = false)
        }
    }

    /** A key of the phone's D-pad, through the same path as the TV remote's: press snaps, hold moves freely, OK taps. */
    private fun remoteKey(cmd: String, code: Int) {
        // Injected keys never reach the system's focus search, which is what walks along the bar: do that step here.
        // ponytail: so LEFT/RIGHT leave the address field at once instead of first moving its caret.
        if (barOpen && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            val way = if (code == KeyEvent.KEYCODE_DPAD_LEFT) View.FOCUS_LEFT else View.FOCUS_RIGHT
            if (cmd == "kd") currentFocus?.focusSearch(way)?.requestFocus()
            return
        }
        val t = SystemClock.uptimeMillis()
        // "kr" is the phone saying the key is still down: a repeat, which is what starts free mode.
        dispatchKeyEvent(KeyEvent(t, t, if (cmd == "ku") KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, code, if (cmd == "kr") 1 else 0))
    }

    /** Text typed on the phone goes into the address field while the bar is open, else into the page's focused field. */
    private fun type(text: String) {
        if (barOpen) {
            val a = address.selectionStart.coerceAtLeast(0)
            val b = address.selectionEnd.coerceAtLeast(0)
            address.text.replace(minOf(a, b), maxOf(a, b), text)
            address.setSelection(minOf(a, b) + text.length) // caret after it, or the next letter would replace this one
        } else web.evaluateJavascript("document.execCommand('insertText',false,${JSONObject.quote(text)})", null)
    }

    /** A key straight to the field, past dispatchKeyEvent above (which would turn ENTER into a tap). */
    private fun key(code: Int) {
        val target: View = if (barOpen) address else web
        target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    // ---- lite mode --------------------------------------------------------------------------

    private fun liteLabel() = if (lite) "Lite: on" else "Lite: off"

    /** Adds or removes the lite stylesheet in the current page. An adopted sheet, because a page's
     *  Content-Security-Policy can refuse an injected <style> but not this. Safe to call repeatedly. */
    private fun applyLite() = web.evaluateJavascript(
        "(function(on){var d=document,a=[].slice.call(d.adoptedStyleSheets),s=window.__xbLite;" +
            "if(on){if(!s){s=window.__xbLite=new CSSStyleSheet();s.replaceSync('$LITE_CSS')}" +
            "if(a.indexOf(s)<0)d.adoptedStyleSheets=a.concat(s)}" +
            "else if(s)d.adoptedStyleSheets=a.filter(function(x){return x!==s})})($lite)", null
    )
}

/** "example.com" -> https://example.com, a full URL stays as it is, anything else is a web search. */
private fun toUrl(t: String) = when {
    "://" in t -> t
    ' ' !in t && '.' in t -> "https://$t"
    else -> SEARCH + Uri.encode(t)
}

/** Arrow pointer. Its tip sits [tip] px in from the view's top-left so the outline is not clipped. */
private class CursorView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    val tip = 2f * d
    val size = (28 * d).toInt()
    init {
        pivotX = tip
        pivotY = tip
    }

    private val arrow = Path().apply {
        moveTo(0f, 0f); lineTo(0f, 20f); lineTo(5f, 15.5f); lineTo(8.5f, 23f)
        lineTo(11.5f, 21.5f); lineTo(8f, 14.5f); lineTo(14.5f, 14.5f); close()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        canvas.translate(tip, tip)
        canvas.scale(d, d)
        canvas.drawPath(arrow, fill)
        canvas.drawPath(arrow, edge)
    }
}
