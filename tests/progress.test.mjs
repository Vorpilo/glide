import assert from "node:assert/strict";
import test from "node:test";
import { createProgressTimers } from "../src/hooks/progressTimers.ts";

test("restarting a transfer cancels only its own cleanup", (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const timers = createProgressTimers();
  const removed = [];
  timers.schedule("a", 1800, () => removed.push("a"));
  timers.schedule("b", 3500, () => removed.push("b"));
  timers.cancel("a");
  t.mock.timers.tick(3500);
  assert.deepEqual(removed, ["b"]);
});

test("the latest result gets its full delay and unmount clears pending work", (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const timers = createProgressTimers();
  const removed = [];
  timers.schedule("a", 1800, () => removed.push("old"));
  timers.schedule("a", 3500, () => removed.push("new"));
  t.mock.timers.tick(1800);
  assert.deepEqual(removed, []);
  t.mock.timers.tick(1700);
  assert.deepEqual(removed, ["new"]);
  timers.schedule("b", 1800, () => removed.push("late"));
  timers.clear();
  t.mock.timers.tick(1800);
  assert.deepEqual(removed, ["new"]);
});
