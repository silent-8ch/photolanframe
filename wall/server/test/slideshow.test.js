'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { Slideshow, clampInterval } = require('../lib/slideshow');
const { fakeTimers, seededRandom } = require('../support/fakes');

function make(options = {}, names = ['a.png', 'b.png', 'c.png']) {
  const timers = fakeTimers(1000);
  const shown = [];
  const show = new Slideshow({ shuffle: false, timers, now: timers.now, random: seededRandom(7), ...options });
  show.on('show', (n) => shown.push(n));
  show.setPictures(names);
  return { show, timers, shown };
}

test('defaults: 60 seconds, shuffle on, not paused', () => {
  const s = new Slideshow();
  assert.deepEqual(s.settings(), { interval: 60, paused: false, shuffle: true, current: null });
});

test('clampInterval', () => {
  assert.equal(clampInterval(60), 60);
  assert.equal(clampInterval(0.2), 3);
  assert.equal(clampInterval(-5), 3);
  assert.equal(clampInterval(1e9), 86400);
  assert.equal(clampInterval(12.6), 13);
  assert.equal(clampInterval('30'), 30);
  assert.equal(clampInterval('abc'), null);
  assert.equal(clampInterval(NaN), null);
  assert.equal(clampInterval(Infinity), null);
});

test('alphabetical order: starts with the first picture and advances every interval', () => {
  const { show, timers, shown } = make();
  show.start();
  assert.deepEqual(shown, ['a.png']);
  assert.equal(show.nextAt, 1000 + 60000);
  timers.advance(59999);
  assert.deepEqual(shown, ['a.png']);
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'b.png']);
  timers.advance(60000 * 3);
  assert.deepEqual(shown, ['a.png', 'b.png', 'c.png', 'a.png', 'b.png']);
});

test('nothing happens before start()', () => {
  const { show, timers, shown } = make();
  timers.advance(600000);
  assert.deepEqual(shown, []);
  assert.equal(timers.pending(), 0);
  assert.equal(show.current, null);
});

test('pause stops the timer, resume restarts a full interval', () => {
  const { show, timers, shown } = make();
  show.start();
  timers.advance(30000);
  show.pause();
  assert.equal(show.nextAt, null);
  timers.advance(600000);
  assert.deepEqual(shown, ['a.png']);
  show.resume();
  timers.advance(59999);
  assert.deepEqual(shown, ['a.png']);
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'b.png']);
});

test('a paused slideshow still shows its picture and obeys manual control', () => {
  const { show, timers, shown } = make({ paused: true });
  show.start();
  assert.deepEqual(shown, ['a.png']);
  show.next();
  assert.deepEqual(shown, ['a.png', 'b.png']);
  timers.advance(600000);
  assert.deepEqual(shown, ['a.png', 'b.png']);
  assert.equal(timers.pending(), 0);
});

test('picking a picture shows it immediately and restarts the timer', () => {
  const { show, timers, shown } = make();
  show.start();
  timers.advance(50000);
  assert.equal(show.show('c.png'), true);
  assert.deepEqual(shown, ['a.png', 'c.png']);
  timers.advance(59999);
  assert.deepEqual(shown, ['a.png', 'c.png']);
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'c.png', 'a.png']);
});

test('picking the current picture again re-shows it; unknown names are refused', () => {
  const { show, shown } = make();
  show.start();
  assert.equal(show.show('a.png'), true);
  assert.deepEqual(shown, ['a.png', 'a.png']);
  assert.equal(show.show('nope.png'), false);
  assert.equal(show.show('../a.png'), false);
  assert.equal(show.current, 'a.png');
});

test('next and prev step through alphabetical order and restart the timer', () => {
  const { show, timers, shown } = make();
  show.start();
  show.next();
  show.next();
  show.next();
  assert.deepEqual(shown, ['a.png', 'b.png', 'c.png', 'a.png']);
  show.prev();
  show.prev();
  assert.deepEqual(shown.slice(4), ['c.png', 'b.png']);
  timers.advance(45000);
  show.prev();
  assert.equal(show.current, 'a.png');
  timers.advance(59999);
  assert.equal(show.current, 'a.png');
  timers.advance(1);
  assert.equal(show.current, 'b.png');
});

test('prev with no history wraps to the last picture', () => {
  const { show } = make();
  show.start();
  show.prev();
  assert.equal(show.current, 'c.png');
});

test('interval changes are clamped and re-arm the timer', () => {
  const { show, timers, shown } = make();
  show.start();
  timers.advance(5000);
  assert.equal(show.setInterval(10), true);
  timers.advance(9999);
  assert.deepEqual(shown, ['a.png']);
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'b.png']);
  assert.equal(show.setInterval(0.001), true);
  assert.equal(show.interval, 3);
  assert.equal(show.setInterval('junk'), false);
  assert.equal(show.interval, 3);
});

test('shuffle: every picture once per round, never the same twice in a row', () => {
  const names = ['a', 'b', 'c', 'd', 'e'].map((n) => `${n}.png`);
  for (const seed of [1, 2, 3, 42, 1234]) {
    const timers = fakeTimers();
    const shown = [];
    const show = new Slideshow({ shuffle: true, timers, now: timers.now, random: seededRandom(seed) });
    show.on('show', (n) => shown.push(n));
    show.setPictures(names);
    show.start();
    timers.advance(60000 * (names.length * 40 - 1));
    assert.equal(shown.length, names.length * 40);
    for (let i = 0; i < shown.length; i += names.length) {
      assert.deepEqual(shown.slice(i, i + names.length).sort(), names, `round ${i / names.length} seed ${seed}`);
    }
    for (let i = 1; i < shown.length; i++) assert.notEqual(shown[i], shown[i - 1], `repeat at ${i} seed ${seed}`);
    const orders = new Set();
    for (let i = 0; i < shown.length; i += names.length) orders.add(shown.slice(i, i + names.length).join());
    assert.ok(orders.size > 5, 'rounds are reshuffled');
  }
});

test('shuffle: two pictures simply alternate', () => {
  const timers = fakeTimers();
  const shown = [];
  const show = new Slideshow({ shuffle: true, timers, now: timers.now, random: seededRandom(5) });
  show.on('show', (n) => shown.push(n));
  show.setPictures(['a.png', 'b.png']);
  show.start();
  timers.advance(60000 * 20);
  for (let i = 1; i < shown.length; i++) assert.notEqual(shown[i], shown[i - 1]);
  assert.equal(shown.length, 21);
});

test('shuffle: a picture added mid-round is shown before the round ends', () => {
  const names = ['a.png', 'b.png', 'c.png', 'd.png'];
  const timers = fakeTimers();
  const shown = [];
  const show = new Slideshow({ shuffle: true, timers, now: timers.now, random: seededRandom(9) });
  show.on('show', (n) => shown.push(n));
  show.setPictures(names);
  show.start();
  show.next();
  show.setPictures([...names, 'new.png']);
  show.next();
  show.next();
  show.next();
  assert.deepEqual(shown.slice().sort(), [...names, 'new.png'].sort());
});

test('shuffle: next after prev returns to where we were', () => {
  const timers = fakeTimers();
  const show = new Slideshow({ shuffle: true, timers, now: timers.now, random: seededRandom(3) });
  show.setPictures(['a.png', 'b.png', 'c.png', 'd.png', 'e.png']);
  show.start();
  const first = show.current;
  const second = show.next();
  assert.equal(show.prev(), first);
  assert.equal(show.next(), second);
});

test('turning shuffle off continues alphabetically from the current picture', () => {
  const timers = fakeTimers();
  const show = new Slideshow({ shuffle: true, timers, now: timers.now, random: seededRandom(3) });
  show.setPictures(['a.png', 'b.png', 'c.png']);
  show.start();
  show.show('b.png');
  show.setShuffle(false);
  assert.equal(show.next(), 'c.png');
  assert.equal(show.next(), 'a.png');
});

test('empty folder: no picture, no timer, no events; pictures arriving later start it', () => {
  const { show, timers, shown } = make({}, []);
  const changes = [];
  show.on('change', () => changes.push(1));
  show.start();
  assert.equal(show.current, null);
  assert.equal(timers.pending(), 0);
  assert.equal(show.next(), null);
  assert.equal(show.prev(), null);
  assert.equal(show.show('a.png'), false);
  timers.advance(600000);
  assert.deepEqual(shown, []);
  assert.equal(changes.length, 0);
  show.setPictures(['x.png', 'y.png']);
  assert.deepEqual(shown, ['x.png']);
  timers.advance(60000);
  assert.deepEqual(shown, ['x.png', 'y.png']);
});

test('a single picture is shown once and needs no timer', () => {
  const { show, timers, shown } = make({}, ['only.png']);
  show.start();
  assert.deepEqual(shown, ['only.png']);
  assert.equal(timers.pending(), 0);
  assert.equal(show.nextAt, null);
  assert.equal(show.next(), 'only.png');
  assert.deepEqual(shown, ['only.png']);
  show.setPictures(['only.png', 'second.png']);
  assert.equal(timers.pending(), 1);
  timers.advance(60000);
  assert.deepEqual(shown, ['only.png', 'second.png']);
});

test('the current picture being deleted moves on to the one after it', () => {
  const { show, timers, shown } = make({}, ['a.png', 'b.png', 'c.png', 'd.png']);
  show.start();
  show.next(); // b
  timers.advance(20000);
  show.setPictures(['a.png', 'c.png', 'd.png']);
  assert.deepEqual(shown, ['a.png', 'b.png', 'c.png']);
  // ...and the timer starts over
  timers.advance(59999);
  assert.equal(show.current, 'c.png');
  timers.advance(1);
  assert.equal(show.current, 'd.png');
  // deleting the last one wraps to the first
  show.setPictures(['a.png', 'c.png']);
  assert.equal(show.current, 'a.png');
  // deleted pictures are never offered by prev
  show.prev();
  assert.ok(['a.png', 'c.png'].includes(show.current));
});

test('deleting everything clears the current picture and stops the timer', () => {
  const { show, timers, shown } = make();
  show.start();
  show.setPictures([]);
  assert.equal(show.current, null);
  assert.equal(timers.pending(), 0);
  timers.advance(600000);
  assert.deepEqual(shown, ['a.png']);
});

test('deleting a picture that is not current changes nothing on screen', () => {
  const { show, timers, shown } = make();
  show.start();
  timers.advance(10000);
  show.setPictures(['a.png', 'c.png']);
  assert.deepEqual(shown, ['a.png']);
  timers.advance(50000);
  assert.deepEqual(shown, ['a.png', 'c.png'], 'timer was not restarted');
});

test('restart: a persisted current picture is resumed, a missing one is replaced', () => {
  const resumed = make({ current: 'b.png', interval: 30 });
  resumed.show.start();
  assert.deepEqual(resumed.shown, ['b.png']);
  resumed.timers.advance(30000);
  assert.deepEqual(resumed.shown, ['b.png', 'c.png']);

  const gone = make({ current: 'deleted.png' });
  gone.show.start();
  assert.deepEqual(gone.shown, ['a.png']);
});

test("'tick' fires before advancing so the list can be refreshed", () => {
  const { show, timers, shown } = make();
  show.start();
  show.once('tick', () => show.setPictures(['a.png', 'b2.png', 'c.png']));
  timers.advance(60000);
  assert.deepEqual(shown, ['a.png', 'b2.png']);
  // current removed during the tick: advance exactly once
  show.once('tick', () => show.setPictures(['a.png', 'c.png']));
  timers.advance(60000);
  assert.deepEqual(shown, ['a.png', 'b2.png', 'c.png']);
  timers.advance(60000);
  assert.deepEqual(shown, ['a.png', 'b2.png', 'c.png', 'a.png']);
});

test("'change' is emitted for everything worth persisting", () => {
  const { show } = make();
  let n = 0;
  show.on('change', () => n++);
  show.start();
  const steps = [() => show.pause(), () => show.resume(), () => show.setInterval(10), () => show.setShuffle(true), () => show.next(), () => show.show('a.png')];
  for (const step of steps) {
    const before = n;
    step();
    assert.ok(n > before, step.toString());
  }
  const before = n;
  show.pause();
  show.pause();
  assert.equal(n, before + 1);
});

test('stop() cancels the timer', () => {
  const { show, timers, shown } = make();
  show.start();
  show.stop();
  assert.equal(timers.pending(), 0);
  timers.advance(600000);
  assert.deepEqual(shown, ['a.png']);
});
