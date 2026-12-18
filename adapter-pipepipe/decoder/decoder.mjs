#!/usr/bin/env node
// Resident local sig/n decoder for sabr-gateway.
//
// Runs the EJS solver (yt.solver.lib/core, vendored from PipePipe's
// assets/ejs, themselves from yt-dlp's EJS) in plain Node — no browser
// needed, the solver is pure JS. Mirrors WebViewJavaScriptDecoder:
// preprocess the player once per playerId, keep the extracted sig/n
// functions, answer decode batches from them.
//
// JSON lines on stdin/stdout:
//   -> {"id":1,"playerId":"...","player":"<base.js, only when changed>",
//       "requests":[{"type":"n","challenges":[...]},
//                   {"type":"sig","challenges":[...]}]}
//   <- {"id":1,"ok":true,"cold":true,"elapsedMs":123,
//       "responses":[{"type":"result","data":{"in":"out"}}]}
// Logs go to stderr; stdout is protocol only.
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import vm from 'node:vm';

const EJS_DIR = process.env.SABR_EJS_DIR
  || new URL('../ejs/', import.meta.url).pathname;
const log = (...a) => console.error('[decoder]', ...a);

globalThis.self = globalThis;
vm.runInThisContext(readFileSync(EJS_DIR + 'yt.solver.lib.min.js', 'utf8'));
globalThis.meriyah = lib.meriyah;
globalThis.astring = lib.astring;
vm.runInThisContext(readFileSync(EJS_DIR + 'yt.solver.core.min.js', 'utf8'));
if (typeof jsc !== 'function') {
  console.error('EJS solver failed to initialize');
  process.exit(2);
}

let loadedPlayerId = null;
let solvers = {};

function decode(req) {
  const start = performance.now();
  const cold = loadedPlayerId !== req.playerId;
  let responses;
  if (cold) {
    if (!req.player) throw new Error('player code required for ' + req.playerId);
    const r = jsc({
      type: 'player', player: req.player,
      requests: req.requests, output_preprocessed: true,
    });
    if (r.type !== 'result') throw new Error('jsc preprocess failed: ' + JSON.stringify(r).slice(0, 300));
    solvers = {};
    new Function('_result', r.preprocessed_player)(solvers);
    loadedPlayerId = req.playerId;
    responses = r.responses;
  } else {
    responses = req.requests.map(q => {
      const f = solvers[q.type];
      if (!f) return { type: 'error', error: 'Failed to extract ' + q.type + ' function' };
      try {
        const data = {};
        for (const v of q.challenges) data[v] = f(v);
        return { type: 'result', data };
      } catch (e) {
        return { type: 'error', error: String(e && e.message || e) };
      }
    });
  }
  return {
    ok: true, cold,
    elapsedMs: Math.round(performance.now() - start),
    responses,
  };
}

let queue = Promise.resolve();
const rl = createInterface({ input: process.stdin });
rl.on('line', line => {
  if (!line.trim()) return;
  queue = queue.then(() => {
    let req;
    try { req = JSON.parse(line); } catch { return; }
    try {
      const result = decode(req);
      log('player', req.playerId, 'cold=' + result.cold,
        result.elapsedMs + 'ms',
        req.requests.map(q => q.type + ':' + q.challenges.length).join(' '));
      process.stdout.write(JSON.stringify({ id: req.id, ...result }) + '\n');
    } catch (e) {
      log('decode failed', req.playerId, String(e).slice(0, 200));
      process.stdout.write(JSON.stringify(
        { id: req.id, ok: false, error: String(e).slice(0, 500) }) + '\n');
    }
  });
});
rl.on('close', async () => { await queue; process.exit(0); });
log('decoder process up, waiting for requests');
