# XpertBro

A web browser for Android TV that is driven entirely by the remote's D-pad.

Press a direction and the pointer jumps to the nearest link, button or field that way, the way phone
browsers worked before touchscreens. Hold a direction and the pointer moves freely.

![XpertBro showing a website on a TV, with the pointer snapped onto a button](docs/xpertbro-assets/shot-snap.webp)

- Website: <https://xpertxyz.in/xpertbro>
- Privacy policy: <https://xpertxyz.in/privacy-policy-for-xpertbro>
- Google Play: not published yet

## Contents

- [Features](#features)
- [Controls](#controls)
- [Requirements](#requirements)
- [Build and install](#build-and-install)
- [Project layout](#project-layout)
- [How it works](#how-it-works)
- [Tuning](#tuning)
- [Tests](#tests)
- [Known limits](#known-limits)
- [Privacy](#privacy)
- [Roadmap](#roadmap)
- [Licence](#licence)

## Features

- **Snapping pointer.** One D-pad press moves the pointer to the nearest clickable element in that
  direction. When nothing is left that way, the page scrolls and the next press picks up what came
  into view.
- **Free pointer.** Holding a direction moves the pointer smoothly, accelerating the longer it is
  held. Pushing against a screen edge scrolls.
- **Real clicks and hover.** OK sends a real touch at the pointer, and every pointer move sends a
  real mouse-move, so `:hover` styles and hover menus work.
- **Address bar.** Back, Home, an address/search field, a Lite mode switch and Set as homepage. It
  slides over the page and never resizes it.
- **Search.** Text that is not a web address is sent to Google Search.
- **Lite mode.** Stops page animations and removes blur/filter effects so heavy sites stay usable on
  low-power TV hardware. On by default on low-RAM devices.
- **Small.** No libraries: one `Activity`, the system WebView, and one injected script. The release
  APK is under 100 KB.
- **No ads, analytics or accounts.** The only permission is internet access.

![The address bar](docs/xpertbro-assets/shot-bar.webp)

## Controls

| Remote key | What it does |
|---|---|
| D-pad press | Jump to the next clickable element in that direction |
| D-pad hold | Move the pointer freely; scroll when it pushes a screen edge |
| OK | Click what the pointer is on (hold for a long-press) |
| BACK | Go back one page; exit when there is no history |
| UP twice at the top of a page | Open the address bar |
| Hold UP against the top of a page | Open the address bar |
| Hold BACK, or MENU | Open the address bar from anywhere |
| DOWN or BACK (bar open) | Close the address bar |
| LEFT / RIGHT / OK (bar open) | Move between the bar's items and use them |

In the address bar, OK on the address field opens the on-screen keyboard. The existing address is
selected, so typing replaces it, and the keyboard's Go key loads it.

## Requirements

- An Android TV or Google TV device running **Android 9 (API 28) or newer**.
- An up-to-date **Android System WebView**. XpertBro draws pages with the WebView that is part of
  the device. On the 720p Android 10 test TV, the factory WebView (Chromium 74) showed a blank page
  for sites that use newer JavaScript; updating the WebView fixed it.
- A remote with a D-pad, OK and BACK. MENU is optional.

## Build and install

You need Android Studio (or the Android SDK with platform 37) and a JDK. The Gradle wrapper
downloads Gradle 9.6.0 and the JDK 25 toolchain the build daemon uses.

```sh
# Debug build
./gradlew :tv:assembleDebug

# Install on a TV over adb (enable developer options and network debugging on the TV first)
adb connect <tv-ip>:5555
adb install -r tv/build/outputs/apk/debug/tv-debug.apk
adb shell am start -n com.xpertxyz.xpertbro/.MainActivity
```

```sh
# Release build (minified). The output is unsigned: sign it before installing or uploading.
./gradlew :tv:assembleRelease
# -> tv/build/outputs/apk/release/tv-release-unsigned.apk
```

The repository has no signing configuration and no keystore.

### Build details

| | |
|---|---|
| Application ID | `com.xpertxyz.xpertbro` |
| Min / target / compile SDK | 28 / 37 / 37 |
| Android Gradle Plugin | 9.5.3 (built-in Kotlin) |
| Gradle | 9.6.0 (wrapper) |
| Dependencies | none |

## Project layout

```
tv/                                   The app
  src/main/java/.../MainActivity.kt   Activity, pointer, key handling, address bar, Lite mode
  src/main/assets/snap.js             Finds the element to snap to; injected into each page
  src/main/res/                       Launcher icon, TV banner, back icon, theme
  src/test/snap.test.js               Self-check for snap.js (plain Node, no test framework)
mobile/                               Untouched Android Studio scaffold, reserved for the phone remote
docs/                                 Landing page and privacy policy as served on xpertxyz.in
```

## How it works

**The pointer is native.** It is a small `View` drawn over the WebView and moved only by
translation, so it never waits for the page to repaint.

**Snapping** (`snap.js`). On each press the app calls `__xb(direction, x, y)` in the page. The script:

1. Collects candidates with one `querySelectorAll` over links, buttons, form fields, ARIA roles,
   `tabindex`, `onclick` and a few `cursor: pointer` markers.
2. Reads each candidate's rectangle once and keeps those lying in the pressed direction.
3. Scores them by distance along the direction plus a penalty for sideways offset. For LEFT/RIGHT,
   anything on the pointer's own row beats anything off it.
4. Walks the sorted list and hit-tests with `elementFromPoint` until one is really on top, so
   covered or hidden elements are skipped.

It returns the landing point, or nothing, in which case the app scrolls with a real mouse-wheel
event. While the page is still scrolling the script answers "ask again", so the pointer never lands
on a moving target. After a scroll, the search starts from where the pointer was on the page, so
newly revealed links come next.

On the test TV (quad Cortex-A53, Mali-G31, 2 GB RAM) a snap takes about 11 ms in the page and about
18 ms end to end on a link-heavy page.

**Free mode.** A held key starts a per-frame loop that moves the pointer at a speed ramping from
`FREE_MIN` to `FREE_MAX`. At a screen edge the same step is sent as a wheel scroll.

**Clicking.** OK down/up becomes touch down/up at the pointer, so sites see a trusted tap, and
holding OK is a long-press.

**Address bar.** A native row above the WebView. While it is open it owns the remote: LEFT, RIGHT
and OK are ordinary Android focus navigation.

**Lite mode.** A stylesheet attached through `document.adoptedStyleSheets` (a page's
Content-Security-Policy cannot block it). It cuts animations to a near-zero single run, so content
that fades in still ends up visible, zeroes transitions, and removes `filter` and
`backdrop-filter`. Measured on the test TV with an animation-heavy page:

| | Lite off | Lite on |
|---|---|---|
| Idle page | redraws continuously at about 8 fps | no redraws |
| One snap | about 290 ms | about 19 ms |
| Holding DOWN to scroll for 4 s | 51 frames | 135 frames |

## Tuning

The feel is set by constants at the top of two files. Tune them on a real TV with a real remote.

`MainActivity.kt`:

| Constant | Default | Meaning |
|---|---|---|
| `SNAP_MS` | 80 | Pointer glide time to a snapped target, ms |
| `PAGE_SCROLL` | 0.4 | Share of the screen scrolled when nothing is left to snap to |
| `FREE_MIN` / `FREE_MAX` | 250 / 1400 | Free-mode speed at the start of a hold and at full speed, dp/s |
| `FREE_RAMP` | 1.2 | Seconds to reach full speed |
| `MENU_HOLD_MS` | 500 | How long BACK is held to open the address bar |
| `TOP_HITS` | 2 | UP presses at the top of a page that open the address bar |
| `TOP_PUSH_S` | 0.35 | Seconds of holding UP at the top that open it |
| `DEFAULT_HOME` | `https://xpertxyz.in` | Homepage until the user sets one |

`snap.js`:

| Constant | Default | Meaning |
|---|---|---|
| `SIDE_H` | 2 | LEFT/RIGHT: cost of 1 px of vertical offset, in px of distance |
| `SIDE_V` | 0.3 | UP/DOWN: cost of 1 px of horizontal offset |
| `SETTLE` | 100 | ms without a scroll event before positions are trusted |
| `EDGE` | 4 | A landing point this close to a screen edge counts as off screen |

To log the time of every snap:

```sh
adb shell setprop log.tag.XpertBro DEBUG
adb logcat -s XpertBro
```

## Tests

```sh
node tv/src/test/snap.test.js   # prints "snap.js ok"
```

This runs `snap.js` against a fake DOM and checks row and column moves, same-row priority, skipping
of disabled, covered and off-screen elements, and the behaviour around scrolling. Everything else
was verified by hand on a TV.

## Known limits

- No tabs, bookmarks, history view, downloads or fullscreen video.
- Snapping does not look inside iframes or shadow DOM, and misses elements made clickable only by a
  stylesheet `cursor: pointer` rule plus a script listener. Free mode reaches all of these.
- A page with thousands of links costs tens of milliseconds per snap, because every clickable
  element's rectangle is read on each press.
- "Top of the page" means the main document's scroll position. On a site that scrolls inside its
  own panel, two UP presses with nothing above the pointer open the address bar even mid-page.
- ENTER is treated as OK because many remotes send it, so a physical keyboard's Enter taps instead
  of submitting a form.
- Lite mode's `filter: none` also removes harmless filters (for example an icon recoloured with
  `invert()`), turns frosted-glass headers see-through, and does not reach iframes.
- Websites cannot use the camera, microphone or location.

The deliberate shortcuts among these are marked in the code with a `ponytail:` comment naming the
limit and the way to lift it.

## Privacy

XpertBro collects nothing and has no analytics, ads or accounts. It stores the homepage address and
the Lite mode setting on the device, and websites store their own cookies and data through the
WebView as in any browser. The default homepage is xpertxyz.in, and non-address text typed in the
bar goes to Google Search. Full policy: <https://xpertxyz.in/privacy-policy-for-xpertbro>.

## Roadmap

- A companion phone app that turns the phone's touchscreen into a touchpad for the TV pointer. The
  `mobile` module is reserved for it.
- Google Play release.

## Licence

No licence has been chosen yet.
