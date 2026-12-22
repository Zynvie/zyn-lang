// Runs Zyn programs for the docs' playground: zyn.wasm (Zyn's checker and interpreter, compiled to WebAssembly) in
// this worker, so the page stays responsive. The page sends {source, mode, input}; the worker sends back
// {out: text} and {err: text} as the program prints, then {exit: code, millis}.
//
// zyn.wasm uses WASI for its input and output. Only what a program in the playground needs is here: printing,
// reading the input box, the clock and sleeping. There are no files, so opening one fails like a missing file.
"use strict";

var compiled = null; // the module, compiled once

var ERRNO_SUCCESS = 0, ERRNO_BADF = 8, ERRNO_NOENT = 44, ERRNO_NOSYS = 52, ERRNO_SPIPE = 70, ERRNO_NOTCAPABLE = 76;

function Exit(code) { this.code = code; }

function run(module, source, mode, input) {
  var memory = null;
  var encoder = new TextEncoder();
  var args = ["playground", mode, source].map(function (a) { return encoder.encode(a + "\0"); });
  var stdin = encoder.encode(input || "");
  var stdinAt = 0;
  var decoders = { 1: new TextDecoder(), 2: new TextDecoder() };

  function view() { return new DataView(memory.buffer); }
  function bytes() { return new Uint8Array(memory.buffer); }

  // A WASI clock in nanoseconds: 0 is the time of day, the others count up from some start
  function clock(id) {
    return id === 0 ? BigInt(Date.now()) * 1000000n : BigInt(Math.round(performance.now() * 1000000));
  }

  function putStrings(list, pointers, buffer) {
    var v = view(), b = bytes();
    list.forEach(function (s, i) {
      v.setUint32(pointers + i * 4, buffer, true);
      b.set(s, buffer);
      buffer += s.length;
    });
    return ERRNO_SUCCESS;
  }
  function sizes(list, countAt, sizeAt) {
    var v = view();
    v.setUint32(countAt, list.length, true);
    v.setUint32(sizeAt, list.reduce(function (n, s) { return n + s.length; }, 0), true);
    return ERRNO_SUCCESS;
  }

  var wasi = {
    args_get: function (argv, buf) { return putStrings(args, argv, buf); },
    args_sizes_get: function (count, size) { return sizes(args, count, size); },
    environ_get: function () { return ERRNO_SUCCESS; },
    environ_sizes_get: function (count, size) { return sizes([], count, size); },
    clock_time_get: function (id, precision, out) {
      view().setBigUint64(out, clock(id), true);
      return ERRNO_SUCCESS;
    },
    fd_write: function (fd, iovs, count, written) {
      if (fd !== 1 && fd !== 2) return ERRNO_BADF;
      var v = view(), total = 0, text = "";
      for (var i = 0; i < count; i++) {
        var at = v.getUint32(iovs + i * 8, true), len = v.getUint32(iovs + i * 8 + 4, true);
        text += decoders[fd].decode(bytes().slice(at, at + len), { stream: true });
        total += len;
      }
      if (text) postMessage(fd === 1 ? { out: text } : { err: text });
      v.setUint32(written, total, true);
      return ERRNO_SUCCESS;
    },
    fd_read: function (fd, iovs, count, read) {
      if (fd !== 0) return ERRNO_BADF;
      var v = view(), total = 0;
      for (var i = 0; i < count && stdinAt < stdin.length; i++) {
        var at = v.getUint32(iovs + i * 8, true), len = v.getUint32(iovs + i * 8 + 4, true);
        var piece = stdin.subarray(stdinAt, stdinAt + len);
        bytes().set(piece, at);
        stdinAt += piece.length;
        total += piece.length;
      }
      v.setUint32(read, total, true);
      return ERRNO_SUCCESS;
    },
    fd_fdstat_get: function (fd, out) {
      if (fd > 2) return ERRNO_BADF;
      var v = view();
      for (var i = 0; i < 24; i++) v.setUint8(out + i, 0);
      v.setUint8(out, 2); // a character device
      return ERRNO_SUCCESS;
    },
    fd_fdstat_set_flags: function () { return ERRNO_SUCCESS; },
    fd_prestat_get: function () { return ERRNO_BADF; },
    fd_prestat_dir_name: function () { return ERRNO_BADF; },
    fd_seek: function () { return ERRNO_SPIPE; },
    fd_close: function () { return ERRNO_SUCCESS; },
    fd_readdir: function () { return ERRNO_BADF; },
    path_open: function () { return ERRNO_NOENT; },
    path_filestat_get: function () { return ERRNO_NOENT; },
    path_create_directory: function () { return ERRNO_NOTCAPABLE; },
    path_remove_directory: function () { return ERRNO_NOTCAPABLE; },
    path_unlink_file: function () { return ERRNO_NOTCAPABLE; },
    // Sleeping: the clock subscriptions' longest timeout, waited out here (the worker has nothing else to do)
    poll_oneoff: function (subs, events, count, done) {
      var v = view(), longest = 0n;
      for (var i = 0; i < count; i++) {
        var s = subs + i * 48;
        if (v.getUint8(s + 8) === 0) {
          var timeout = v.getBigUint64(s + 24, true);
          // A time to wait until, not how long to wait
          if (v.getUint16(s + 40, true) & 1) {
            var now = clock(v.getUint32(s + 16, true));
            timeout = timeout > now ? timeout - now : 0n;
          }
          if (timeout > longest) longest = timeout;
        }
      }
      var until = performance.now() + Number(longest / 1000000n);
      while (performance.now() < until) { }
      for (var j = 0; j < count; j++) {
        var e = events + j * 32, sub = subs + j * 48;
        v.setBigUint64(e, v.getBigUint64(sub, true), true);
        v.setUint16(e + 8, 0, true);
        v.setUint8(e + 10, v.getUint8(sub + 8));
      }
      v.setUint32(done, count, true);
      return ERRNO_SUCCESS;
    },
    proc_exit: function (code) { throw new Exit(code); },
    random_get: function (at, len) {
      crypto.getRandomValues(bytes().subarray(at, at + len));
      return ERRNO_SUCCESS;
    },
    sched_yield: function () { return ERRNO_SUCCESS; }
  };
  // Anything else zyn.wasm imports isn't there
  var imports = {};
  WebAssembly.Module.imports(module).forEach(function (i) {
    if (i.module === "wasi_snapshot_preview1" && !wasi[i.name]) wasi[i.name] = function () { return ERRNO_NOSYS; };
  });
  imports.wasi_snapshot_preview1 = wasi;

  var instance = new WebAssembly.Instance(module, imports);
  memory = instance.exports.memory;
  try {
    instance.exports._start();
    return 0;
  } catch (e) {
    if (e instanceof Exit) return e.code;
    if (e instanceof RangeError) {
      postMessage({ err: "Error: the program went deeper than the playground can (the browser's stack is smaller than zyn's): " + e.message + "\n" });
      return 70;
    }
    if (e instanceof WebAssembly.RuntimeError) {
      postMessage({ err: "Error: the playground stopped: " + e.message + "\n" });
      return 70;
    }
    throw e;
  }
}

onmessage = function (event) {
  var job = event.data;
  var start = performance.now();
  var ready = compiled ? Promise.resolve(compiled) : WebAssembly.compileStreaming(fetch(job.wasm)).then(function (m) { return compiled = m; });
  ready.then(function (module) {
    var code = run(module, job.source, job.mode, job.input);
    postMessage({ exit: code, millis: Math.round(performance.now() - start) });
  }).catch(function (e) {
    postMessage({ err: "Error: the playground couldn't start: " + e.message + "\n" });
    postMessage({ exit: 70, millis: 0 });
  });
};
