'use strict';

const { EventEmitter } = require('node:events');

const MIN_INTERVAL = 3;
const MAX_INTERVAL = 86400;
const DEFAULT_INTERVAL = 60;
const HISTORY_LIMIT = 500;

function clampInterval(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return null;
  return Math.min(MAX_INTERVAL, Math.max(MIN_INTERVAL, Math.round(n)));
}

function shuffled(list, random) {
  const a = list.slice();
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

/**
 * Decides which picture is current and when to move on. Knows nothing about
 * files or the network: it is given the sorted list of names and emits
 *
 *   'show'   (name)  the current picture changed (or was picked again)
 *   'tick'   ()      the timer fired, just before advancing; listeners may
 *                    call setPictures() to refresh the list
 *   'change' ()      something worth persisting / displaying changed
 *
 * The clock is injected: `timers` needs setTimeout/clearTimeout, `now`
 * returns milliseconds, `random` returns [0, 1).
 */
class Slideshow extends EventEmitter {
  constructor({
    interval = DEFAULT_INTERVAL,
    paused = false,
    shuffle = true,
    current = null,
    timers = { setTimeout, clearTimeout },
    now = Date.now,
    random = Math.random,
  } = {}) {
    super();
    this.interval = clampInterval(interval) ?? DEFAULT_INTERVAL;
    this.paused = !!paused;
    this.shuffle = !!shuffle;
    this.current = typeof current === 'string' ? current : null;
    this.names = [];
    this.nextAt = null;
    this._timers = timers;
    this._now = now;
    this._random = random;
    this._timer = null;
    this._queue = []; // shuffle mode: what is left of this round
    this._seen = new Set(); // names already dealt into a round
    this._history = []; // previously shown, most recent last
    this._roundStarted = false;
    this._holdMs = null;
    this._suspended = false;
    this._started = false;
  }

  settings() {
    return { interval: this.interval, paused: this.paused, shuffle: this.shuffle, current: this.current };
  }

  /** Begins running the timer. Before this, nothing is emitted or scheduled. */
  start() {
    this._started = true;
    if (this.current !== null && !this.names.includes(this.current)) this.current = null;
    if (this.current === null && this.names.length) {
      this._advance();
    } else {
      this._arm();
      if (this.current !== null) this.emit('show', this.current);
    }
  }

  stop() {
    this._started = false;
    this._disarm();
  }

  /** `names` are item keys in display order ("alphabetical" mode follows it). */
  setPictures(names) {
    const before = this.names;
    this.names = names.slice();
    const present = new Set(names);
    this._queue = this._queue.filter((n) => present.has(n));
    this._history = this._history.filter((n) => present.has(n));
    for (const n of [...this._seen]) if (!present.has(n)) this._seen.delete(n);
    if (!this._started) return;
    if (this.current !== null && !present.has(this.current)) {
      // The current picture was removed: move on from where it was.
      if (names.length) {
        // In order: the first picture after it in the old list that is still there.
        let successor = null;
        const at = before.indexOf(this.current);
        for (let i = 1; at >= 0 && i < before.length && successor === null; i++) {
          const n = before[(at + i) % before.length];
          if (present.has(n)) successor = n;
        }
        if (this.shuffle || successor === null) this._advance({ remember: false });
        else this._set(successor, { remember: false });
      } else {
        this.current = null;
        this._disarm();
        this.emit('change');
      }
    } else if (this.current === null && names.length) {
      this._advance();
    } else if (before.length !== names.length || before.some((n, i) => n !== names[i])) {
      if (this._timer === null) this._arm();
      this.emit('change');
    }
  }

  next() {
    if (!this.names.length) return null;
    this._advance();
    return this.current;
  }

  prev() {
    if (!this.names.length) return null;
    const present = new Set(this.names);
    let target = null;
    while (this._history.length && target === null) {
      const n = this._history.pop();
      if (present.has(n) && n !== this.current) target = n;
    }
    if (target === null) {
      const i = this._indexAfter(this.current);
      // _indexAfter is the successor, so the predecessor is two back from it
      // when the current picture is still listed, one back otherwise.
      const step = present.has(this.current) ? 2 : 1;
      target = this.names[(i - step + this.names.length * 2) % this.names.length];
    }
    if (this.shuffle && this.current !== null && present.has(this.current) && target !== this.current) {
      // "Next" after "Previous" comes back to where we were.
      this._queue = this._queue.filter((n) => n !== this.current);
      this._queue.unshift(this.current);
    }
    this._set(target, { remember: false });
    return this.current;
  }

  /** Shows `name` now and restarts the timer. False if it is not listed. */
  show(name) {
    if (!this.names.includes(name)) return false;
    this._queue = this._queue.filter((n) => n !== name);
    this._seen.add(name);
    this._set(name, { force: true });
    return true;
  }

  /**
   * Stops the timer without touching the user's pause setting (the wall is
   * busy with something else, such as a shared screen). Manual control still
   * works. Lifting it starts a fresh wait.
   */
  suspend(on) {
    on = !!on;
    if (on === this._suspended) return;
    this._suspended = on;
    this._arm();
    this.emit('change');
  }

  get suspended() {
    return this._suspended;
  }

  pause() {
    if (this.paused) return;
    this.paused = true;
    this._disarm();
    this.emit('change');
  }

  resume() {
    if (!this.paused) return;
    this.paused = false;
    this._arm();
    this.emit('change');
  }

  setInterval(seconds) {
    const v = clampInterval(seconds);
    if (v === null) return false;
    if (v !== this.interval) {
      this.interval = v;
      this._arm();
      this.emit('change');
    }
    return true;
  }

  setShuffle(on) {
    on = !!on;
    if (on === this.shuffle) return;
    this.shuffle = on;
    this._queue = [];
    this._seen = new Set();
    this._roundStarted = false;
    this.emit('change');
  }

  // ------------------------------------------------------------ internals

  /** Index of the first name sorting after `name`, wrapping to 0. */
  _indexAfter(name) {
    if (name === null) return 0;
    const exact = this.names.indexOf(name);
    if (exact >= 0) return (exact + 1) % this.names.length;
    return 0;
  }

  _pickNext() {
    if (!this.shuffle) return this.names[this._indexAfter(this.current)];
    // Pictures added since the round was dealt join it at a random position.
    for (const n of this.names) {
      if (this._seen.has(n)) continue;
      this._seen.add(n);
      if (this._roundStarted) {
        this._queue.splice(Math.floor(this._random() * (this._queue.length + 1)), 0, n);
      }
    }
    this._queue = this._queue.filter((n) => n !== this.current);
    if (!this._queue.length) {
      // New round: every picture once, and never the same one twice in a row.
      this._queue = shuffled(this.names, this._random);
      this._seen = new Set(this.names);
      this._roundStarted = true;
      if (this._queue.length > 1 && this._queue[0] === this.current) {
        const j = 1 + Math.floor(this._random() * (this._queue.length - 1));
        [this._queue[0], this._queue[j]] = [this._queue[j], this._queue[0]];
      }
    }
    return this._queue.shift();
  }

  _advance({ remember = true } = {}) {
    this._set(this._pickNext(), { remember });
  }

  _set(name, { remember = true, force = false } = {}) {
    const changed = name !== this.current;
    if (changed && remember && this.current !== null) {
      this._history.push(this.current);
      if (this._history.length > HISTORY_LIMIT) this._history.shift();
    }
    this.current = name;
    if (changed) this._holdMs = null;
    this._arm();
    if (changed || force) this.emit('show', name);
    this.emit('change');
  }

  /**
   * Keeps the current picture for `ms` instead of the interval (a video
   * plays once, for its own length). Restarts the timer; null goes back to
   * the interval. The hold ends when the current picture changes.
   */
  setHold(ms) {
    const value = Number.isFinite(ms) && ms > 0 ? Math.round(ms) : null;
    this._holdMs = value;
    this._arm();
    this.emit('change');
  }

  get holdMs() {
    return this._holdMs;
  }

  _disarm() {
    if (this._timer !== null) this._timers.clearTimeout(this._timer);
    this._timer = null;
    this.nextAt = null;
  }

  _arm() {
    this._disarm();
    if (!this._started || this.paused || this._suspended || this.names.length < 2) return;
    const ms = this._holdMs ?? this.interval * 1000;
    this.nextAt = this._now() + ms;
    this._timer = this._timers.setTimeout(() => {
      this._timer = null;
      this.nextAt = null;
      const before = this.current;
      this.emit('tick');
      // A refresh during 'tick' may already have moved on (current removed).
      if (this.current === before && this._started && !this.paused && !this._suspended) {
        if (this.names.length) this._advance();
      } else if (this._timer === null) {
        this._arm();
      }
    }, ms);
  }
}

module.exports = { Slideshow, clampInterval, shuffled, MIN_INTERVAL, MAX_INTERVAL, DEFAULT_INTERVAL };
