// Runs programs from tests/ in the playground (compiler/build/zyn.wasm, in docs/assets/playground-worker.js as the page
// has it) and checks they print what `zyn run` does, as their .expected files say. Run it after build.sh:
//
//     node compiler/playground/check.mjs [WORDS...]    only the programs with one of the words in their path
//
// SKIPPED has the programs that can't run there, and why.

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { Worker } from "node:worker_threads";

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const wasm = path.join(root, "compiler/build/zyn.wasm");
const script = path.join(root, "docs/assets/playground-worker.js");
const GROUPS = ["class", "collection", "control-flow", "data", "function", "result", "std"];
const STACK = "needs a bigger stack than a browser has", FILES = "needs files", NETWORK = "needs the network", THREADS = "its tasks wait for tasks started later";
const SKIPPED = {
  "std/a-clock-for-tests": THREADS,
  "std/a-clock-with-many-tasks": THREADS,
  "std/http-in-a-clock-for-tests": NETWORK,
  "function/deep-recursion-works": STACK,
  "std/live-values-together": STACK,
  "function/defer-and-use-after-errors": STACK,
  "std/a-std-module-can-be-used-through-its-name": FILES,
  "std/bytes": FILES,
  "std/concurrent-channels": THREADS,
  "std/concurrent-locks": THREADS,
  "std/concurrent-scheduling": THREADS,
  "std/decoding-details": FILES,
  "std/fs-append-move-and-temp-folders": FILES,
  "std/fs-globs-with-folders": FILES,
  "std/fs-links-and-copies": FILES,
  "std/fs-walking-globs-and-paths": FILES,
  "std/http-client-and-server": NETWORK,
  "std/http-errors-say-what-went-wrong": NETWORK,
  "std/http-raw-answers": NETWORK,
  "std/http-reads-chunked-bodies": NETWORK,
  "std/http-requests-run-at-the-same-time": NETWORK,
  "std/http-router-and-binary-bodies": NETWORK,
  "std/http-server-forms-paths-and-limits": NETWORK,
  "std/http-typed": NETWORK,
  "std/websockets": NETWORK,
  "std/websockets-on-the-wire": NETWORK,
  "std/zip-files": FILES,
};
const LIMIT = 60_000;

const module = await WebAssembly.compile(fs.readFileSync(wasm));

// Makes the worker's globals what they are in a browser. (zyn.wasm is compiled once, for all the workers)
const boot = `const { parentPort, workerData } = require("node:worker_threads");
globalThis.self = globalThis;
globalThis.onmessage = null;
globalThis.postMessage = m => parentPort.postMessage(m);
globalThis.fetch = async () => null;
WebAssembly.compileStreaming = async () => workerData;
(0, eval)(require("node:fs").readFileSync(${JSON.stringify(script)}, "utf8"));
parentPort.on("message", data => globalThis.onmessage({ data }));`;

function run(source, input) {
  return new Promise(resolve => {
    const worker = new Worker(boot, { eval: true, workerData: module, resourceLimits: { stackSizeMb: 4 } });
    let out = "", err = "";
    const end = exit => { clearTimeout(timer); worker.terminate(); resolve({ exit, out, err }); };
    const timer = setTimeout(() => end("none: it ran too long"), LIMIT);
    worker.on("message", m => {
      if (m.out) out += m.out;
      if (m.err) err += m.err;
      if (m.exit !== undefined) end(m.exit);
    });
    worker.on("error", e => { err += e.message; end("none: the worker failed"); });
    worker.postMessage({ source, mode: "run", input });
  });
}

// The exit code and output in an .expected file
function expected(file) {
  const lines = fs.readFileSync(file, "utf8").split("\n");
  const out = lines.slice(lines.indexOf("stdout") + 1, lines.indexOf("stderr")).filter(l => !l.startsWith("\\"));
  return { exit: Number(lines[0].slice("exit ".length)), out: out.map(l => l.slice(2)).join("\n") };
}

const words = process.argv.slice(2);
const cases = GROUPS.flatMap(group => fs.readdirSync(path.join(root, "tests", group))
  .filter(name => name.endsWith(".zyn")).map(name => `${group}/${name.slice(0, -4)}`))
  .filter(name => fs.existsSync(path.join(root, "tests", name + ".expected")) && !fs.existsSync(path.join(root, "tests", name + ".args")))
  .filter(name => !(name in SKIPPED) && (words.length === 0 || words.some(w => name.includes(w))));

let passed = 0, failed = 0;
async function runCases() {
  for (let name = cases.shift(); name !== undefined; name = cases.shift()) {
    const file = path.join(root, "tests", name);
    const input = fs.existsSync(file + ".input") ? fs.readFileSync(file + ".input", "utf8") : "";
    const want = expected(file + ".expected");
    const got = await run(fs.readFileSync(file + ".zyn", "utf8"), input);
    if (got.exit === want.exit && got.out.trimEnd() === want.out.trimEnd()) {
      passed++;
      continue;
    }
    failed++;
    console.log(`FAILED ${name}: exit ${got.exit}, not ${want.exit}`);
    const a = want.out.split("\n"), b = got.out.split("\n");
    const at = a.findIndex((line, i) => line !== b[i]);
    if (at >= 0) console.log(`  line ${at + 1}: expected ${a[at]}\n  but got ${b[at] ?? "nothing"}`);
    if (got.err !== "") console.log(got.err.trimEnd().split("\n").slice(0, 6).map(l => "  | " + l).join("\n"));
  }
}
await Promise.all(Array.from({ length: Math.min(os.availableParallelism(), 4) }, runCases));
console.log(`${passed} passed, ${failed} failed`);
process.exit(failed === 0 ? 0 : 1);
