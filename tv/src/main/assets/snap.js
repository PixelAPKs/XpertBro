// Snap search. MainActivity installs this lazily and calls it on every D-pad press.
//
// __xb(dir, fx, fy, wait)  dir: 0=up 1=down 2=left 3=right; fx,fy: cursor as a fraction of the visual viewport.
// Returns "fx,fy,ms" (landing point as viewport fractions + time spent),
//         ""  when nothing is clickable in that direction (the native side then scrolls instead),
//         "~" when `wait` is set and the page is still scrolling (the native side asks again shortly).
//
// Cost model, measured on a 720p Android 10 TV with WebView 74: getBoundingClientRect ~23us,
// elementFromPoint ~500us. So: geometry only for elements the browser's own selector engine says
// are clickable, and hit-tests only down the sorted shortlist until one passes (usually the first).
//
// ponytail: still one rect read per clickable element in the whole document per press, so a page
// with thousands of links costs tens of ms. Cull off-screen ones (cached, dropped on scroll and
// mutation) when the logged ms shows it.
// ponytail: a div made clickable only by a stylesheet `cursor:pointer` rule plus a JS listener is
// not a target (finding those needs getComputedStyle on every element, ~40us each). Shadow roots
// and iframes are not searched either. Free mode (hold a direction) reaches all of them.
(function () {
  var SEL = 'a[href],button,input,select,textarea,summary,video,[onclick],[contenteditable=""],[contenteditable=true],' +
    '[role=button],[role=link],[role=tab],[role=menuitem],[role=option],[role=checkbox],[role=radio],[role=switch],' +
    '[tabindex]:not([tabindex="-1"]),[class*="cursor-pointer"],[style*="cursor:pointer"],[style*="cursor: pointer"]';
  // Tuning knobs.
  var SIDE_H = 2;    // left/right: 1px above/below the cursor costs as much as 2px further along
  var SIDE_V = 0.3;  // up/down: sideways is cheap, so the next row wins even if its link is off to the side
  var OFF_ROW = 1e5; // left/right: anything on the cursor's own row beats anything off it, however far
  var SETTLE = 100;  // ms without a scroll event before positions are trusted
  var EDGE = 4;      // a landing point this close to the screen edge counts as off screen

  // Snapping to a target that is still sliding leaves the cursor on whatever stops under it.
  var lastScroll = -1e9;
  addEventListener('scroll', function () { lastScroll = performance.now(); }, { capture: true, passive: true });

  // Keep p where it is if it is already inside [lo, hi] (a few px in from the edge), else clamp.
  function keep(p, lo, hi) {
    var m = Math.min(6, (hi - lo) / 2);
    return Math.max(lo + m, Math.min(hi - m, p));
  }
  // A click at x,y really reaches el: not hidden, not covered by a modal/overlay.
  function hits(el, x, y) {
    var h = document.elementFromPoint(x, y);
    return !!h && el.contains(h);
  }
  function byScore(a, b) { return a.score - b.score; }
  function clamp(p, lo, hi) { return Math.max(lo, Math.min(hi, p)); }

  // After a miss the native side scrolls the page under a cursor that stays put. Searching from
  // the cursor's screen position again would skip everything the scroll just revealed, so until
  // the cursor moves the search starts from where its old spot has scrolled to.
  // ponytail: follows the page's own scroll only, not a nested scroller's.
  var anchor = null; // { fx, fy, sx, sy }: cursor and page scroll at the first miss

  window.__xb = function (d, fx, fy, wait) {
    var t0 = performance.now(), vv = window.visualViewport;
    if (wait && t0 - lastScroll < SETTLE) return '~';
    var W = vv.width, H = vv.height, ox = vv.offsetLeft, oy = vv.offsetTop;
    var cx = ox + fx * W, cy = oy + fy * H, horiz = d > 1, fwd = d & 1;
    if (anchor && anchor.fx === fx && anchor.fy === fy) {
      cx = clamp(cx - (scrollX - anchor.sx), ox, ox + W);
      cy = clamp(cy - (scrollY - anchor.sy), oy, oy + H);
    } else {
      anchor = null;
    }
    var all = document.querySelectorAll(SEL), short = [];
    for (var i = 0, n = all.length; i < n; i++) {
      var el = all[i], r = el.getBoundingClientRect();
      var l = r.left, t = r.top, rt = r.right, b = r.bottom; // each read crosses into native: once only
      if (rt - l < 4 || b - t < 4) continue;
      // Gap from the cursor to the element's near edge. Negative = not in that direction
      // (this also drops whatever the cursor is already on).
      var gap = horiz ? (fwd ? l - cx : cx - rt) : (fwd ? t - cy : cy - b);
      if (gap < 0) continue;
      // Landing point: centre along the pressed axis, cursor's own position on the other
      // axis when possible, so going down a column does not zig-zag between centres.
      var tx = horiz ? (l + rt) / 2 : keep(cx, l, rt);
      var ty = horiz ? keep(cy, t, b) : (t + b) / 2;
      if (tx < ox + EDGE || ty < oy + EDGE || tx > ox + W - EDGE || ty > oy + H - EDGE) continue; // off screen
      var score = gap + (horiz ? SIDE_H * Math.abs(ty - cy) : SIDE_V * Math.abs(tx - cx));
      if (horiz && (cy < t || cy > b)) score += OFF_ROW;
      short.push({ el: el, x: tx, y: ty, score: score });
    }
    short.sort(byScore);
    for (i = 0; i < short.length; i++) {
      var c = short[i];
      if (c.el.disabled) continue;
      if (!hits(c.el, c.x, c.y)) {
        // A link wrapped over two lines: the centre of its bounding box can miss it. Try the first line.
        var f = c.el.getClientRects()[0];
        if (!f) continue;
        c.x = (f.left + f.right) / 2;
        c.y = (f.top + f.bottom) / 2;
        if (!hits(c.el, c.x, c.y)) continue;
      }
      anchor = null;
      return (c.x - ox) / W + ',' + (c.y - oy) / H + ',' + (performance.now() - t0).toFixed(1);
    }
    if (!anchor) anchor = { fx: fx, fy: fy, sx: scrollX, sy: scrollY };
    return '';
  };
})();
