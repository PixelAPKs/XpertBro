// Self-check for assets/snap.js against a fake DOM. Run: node tv/src/test/snap.test.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');

const els = [];
// el(name, left, top, width, height, opts): later elements paint on top of earlier ones.
function el(name, x, y, w, h, o = {}) {
  const rect = () => ({ left: x, top: y - scrollY, right: x + w, bottom: y + h - scrollY });
  const e = {
    name, disabled: false, clickable: true, ...o,
    getBoundingClientRect: rect,
    getClientRects: () => [rect()],
    contains(other) { return other === this; },
  };
  els.push(e);
  return e;
}
global.window = global;
global.scrollX = 0;
global.scrollY = 0;
let onScroll;
global.addEventListener = (type, fn) => { if (type === 'scroll') onScroll = fn; };
global.visualViewport = { width: 1000, height: 500, offsetLeft: 0, offsetTop: 0 };
global.document = {
  querySelectorAll: () => els.filter((e) => e.clickable), // stands in for the clickable selector
  elementFromPoint(x, y) {
    for (let i = els.length - 1; i >= 0; i--) {
      const r = els[i].getBoundingClientRect();
      if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return els[i];
    }
    return null;
  },
};
eval(fs.readFileSync(path.join(__dirname, '../main/assets/snap.js'), 'utf8'));

// Which element does the cursor land on when pressing `dir` from the centre of `from`?
function go(dir, from) {
  const r = from.getBoundingClientRect();
  const out = __xb(dir, (r.left + r.right) / 2 / 1000, (r.top + r.bottom) / 2 / 500);
  if (!out) return null;
  const [fx, fy] = out.split(',').map(Number);
  return document.elementFromPoint(fx * 1000, fy * 500).name;
}
const UP = 0, DOWN = 1, LEFT = 2, RIGHT = 3;

const a = el('a', 100, 100, 80, 20);
const b = el('b', 300, 100, 80, 20);                    // same row, to the right
const c = el('c', 100, 200, 80, 20);                    // same column, below
el('text', 500, 100, 80, 20, { clickable: false });     // plain text: never a target
el('near', 400, 130, 80, 20);                           // just right of b, but one row down
const far = el('far', 900, 100, 80, 20);                // b's own row, far right
el('off', 100, 900, 80, 20);                            // below the fold
el('covered', 700, 300, 80, 20);
el('modal', 690, 290, 100, 40, { clickable: false });   // paints over 'covered'
const dis = el('disabled', 100, 300, 80, 20, { disabled: true });

assert.strictEqual(go(RIGHT, a), 'b', 'right stays on the row');
assert.strictEqual(go(DOWN, a), 'c', 'down stays in the column');
assert.strictEqual(go(LEFT, b), 'a', 'left goes back');
assert.strictEqual(go(UP, c), 'a', 'up goes back');
assert.strictEqual(go(RIGHT, b), 'far', 'same row wins over a nearer element on another row; text is skipped');
assert.strictEqual(go(RIGHT, far), null, 'end of the row');
assert.strictEqual(go(DOWN, far), 'near', 'nothing in the column: nearest thing below');
assert.strictEqual(go(DOWN, c), null, 'disabled, covered and off-screen are all skipped -> native side scrolls');
assert.strictEqual(go(UP, a), null, 'nothing above');
assert.ok(dis);

// c is the last thing on screen: DOWN misses (asserted above), the native side scrolls 800px.
// 'off' is now on screen but above the cursor; it must still be the next stop.
assert.strictEqual(__xb(DOWN, 0.14, 0.42, false), '', 'miss from c');
scrollY = 800;
const [, fy] = __xb(DOWN, 0.14, 0.42, false).split(',').map(Number);
assert.strictEqual(document.elementFromPoint(140, fy * 500).name, 'off', 'after a scroll the search follows the page');
scrollY = 0;

onScroll(); // the page is scrolling right now
assert.strictEqual(__xb(RIGHT, 0.14, 0.22, true), '~', 'a snap that may wait is deferred while scrolling');
assert.ok(__xb(RIGHT, 0.14, 0.22, false).length > 4, 'the last attempt snaps anyway');
console.log('snap.js ok');
