#!/usr/bin/env node
// Probe: can headless Chromium mint a YouTube PO token the PipePipe way?
//
// Flow (mirrors PipePipeClient LocalDomPoTokenProvider, anonymous variant):
//   1. fetch https://www.youtube.com/?app=desktop&persist_app=1 with the
//      browser's own UA + PREF cookie (or SABR_COOKIE_HEADER when set)
//   2. parse ytcfg + window.ytAtN BotGuard challenge from the HTML
//      (port of YoutubePageAttestationBootstrap.kt)
//   3. in a youtube.com-origin blank page, inject PipePipe's sabr_po_token.js
//      and run BotGuard -> botguardResponse
//   4. POST jnn-pa.googleapis.com GenerateIT -> integrity token
//   5. create minter, mint token(s), report length + hash only
//
// Env:
//   CHROME_BIN            chrome/headless-shell binary (required)
//   SABR_PO_TOKEN_JS      path to PipePipe sabr_po_token.js
//   PIPEPIPE_PROVIDER_KT  path to LocalDomPoTokenProvider.kt (API/request keys
//                         are read from there so they are not duplicated here)
//   SABR_COOKIE_HEADER    optional login cookie header; default anonymous
//   VIDEO_ID              content-binding identifier (default dQw4w9WgXcQ)
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const CHROME = process.env.CHROME_BIN;
const PO_JS = process.env.SABR_PO_TOKEN_JS
  || new URL('../token-probe/sabr_po_token.js', import.meta.url).pathname;
const PROVIDER_KT = process.env.PIPEPIPE_PROVIDER_KT;
const VIDEO_ID = process.argv[2] || process.env.VIDEO_ID || 'dQw4w9WgXcQ';
const OUT_FILE = process.argv[3] || process.env.TOKEN_OUT;
const COOKIE = process.env.SABR_COOKIE_HEADER || 'PREF=hl=en&gl=US&app=desktop';
if (!CHROME) {
  console.error('CHROME_BIN is required');
  process.exit(2);
}
// Keys come from the environment, or are read from PipePipe's
// LocalDomPoTokenProvider.kt when PIPEPIPE_PROVIDER_KT points at it,
// so they are not duplicated in this repository.
const kt = PROVIDER_KT ? readFileSync(PROVIDER_KT, 'utf8') : '';
const API_KEY = process.env.SABR_GOOGLE_API_KEY
  || kt.match(/LOCAL_DOM_GOOGLE_API_KEY\s*=\s*\n?\s*"([^"]+)"/)?.[1];
const REQUEST_KEY = process.env.SABR_REQUEST_KEY
  || kt.match(/REQUEST_KEY\s*=\s*"([^"]+)"/)?.[1];
if (!API_KEY || !REQUEST_KEY) {
  console.error('set SABR_GOOGLE_API_KEY + SABR_REQUEST_KEY, or PIPEPIPE_PROVIDER_KT');
  process.exit(2);
}

// ---------- bootstrap parsing (port of YoutubePageAttestationBootstrap.kt) ----------
function findObjectEnd(src, start) {
  let depth = 0, quote = null, escaped = false;
  for (let i = start; i < src.length; i++) {
    const c = src[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (c === '\\') escaped = true;
      else if (c === quote) quote = null;
      continue;
    }
    if (c === "'" || c === '"') quote = c;
    else if (c === '{') depth++;
    else if (c === '}' && --depth === 0) return i;
  }
  return -1;
}
function extractCalls(src, callee) {
  const out = [];
  let from = 0;
  while (true) {
    const at = src.indexOf(callee, from);
    if (at < 0) return out;
    let p = at + callee.length;
    while (p < src.length && /\s/.test(src[p])) p++;
    if (src[p] !== '(') { from = at + callee.length; continue; }
    let o = p + 1;
    while (o < src.length && /\s/.test(src[o])) o++;
    if (src[o] !== '{') { from = p + 1; continue; }
    const end = findObjectEnd(src, o);
    if (end < 0) { from = o + 1; continue; }
    out.push({ start: at, argument: src.slice(o, end + 1) });
    from = end + 1;
  }
}
function decodeJsString(src, start, quote) {
  let out = '', i = start;
  while (i < src.length) {
    const c = src[i++];
    if (c === quote) return out;
    if (c !== '\\') { out += c; continue; }
    const e = src[i++];
    const map = { b: '\b', f: '\f', n: '\n', r: '\r', t: '\t', v: '\v' };
    if (e in map) out += map[e];
    else if (e === 'x') { out += String.fromCharCode(parseInt(src.slice(i, i + 2), 16)); i += 2; }
    else if (e === 'u') { out += String.fromCharCode(parseInt(src.slice(i, i + 4), 16)); i += 4; }
    else if (e === '\n' || e === '\r') { /* line continuation */ }
    else out += e;
  }
  throw new Error('unterminated JS string');
}
function parseChallenge(argument) {
  const m = argument.match(/['"]R['"]\s*:\s*(['"])/);
  if (!m) return null;
  try {
    const raw = decodeJsString(argument, m.index + m[0].length, m[1]);
    const bg = JSON.parse(raw).bgChallenge;
    if (!bg) return null;
    const interp = bg.interpreterJavascript?.privateDoNotAccessOrElseSafeScriptWrappedValue || null;
    let url = bg.interpreterUrl?.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue || null;
    if (url?.startsWith('//')) url = 'https:' + url;
    if (!interp && !url) return null;
    return { program: bg.program, globalName: bg.globalName, interpreterJavascript: interp, interpreterUrl: url };
  } catch { return null; }
}
function parseBootstrap(html) {
  const configs = extractCalls(html, 'ytcfg.set')
    .map(c => { try { return { start: c.start, cfg: JSON.parse(c.argument) }; } catch { return null; } })
    .filter(Boolean);
  const challengeCall = extractCalls(html, 'window.ytAtN')
    .map(c => ({ start: c.start, challenge: parseChallenge(c.argument) }))
    .find(c => c.challenge);
  if (!challengeCall) throw new Error('no initial attestation challenge in home HTML');
  const before = configs.filter(c => c.start < challengeCall.start).map(c => c.cfg);
  const clientConfig = [...before].reverse().find(c => c.INNERTUBE_CONTEXT);
  if (!clientConfig) throw new Error('no INNERTUBE_CONTEXT');
  const lastStr = key => [...before].reverse().map(c => c[key]).find(v => typeof v === 'string' && v);
  const client = clientConfig.INNERTUBE_CONTEXT.client;
  const visitorData = (clientConfig.EOM_VISITOR_DATA || clientConfig.VISITOR_DATA || '')
    .replace(/%3D/gi, '=');
  const watch = clientConfig.WEB_PLAYER_CONTEXT_CONFIGS?.WEB_PLAYER_CONTEXT_CONFIG_ID_KEVLAR_WATCH;
  const flags = {};
  for (const part of (watch?.serializedExperimentFlags || '').split('&')) {
    const i = part.indexOf('=');
    if (i >= 0) flags[part.slice(0, i)] = part.slice(i + 1);
  }
  const binding = flags.html5_generate_content_po_token === 'true' ? 'CONTENT'
    : flags.html5_generate_session_po_token === 'true' ? 'SESSION'
    : !watch ? 'CONTENT' : 'NONE';
  return {
    visitorData, dataSyncId: lastStr('DATASYNC_ID') || null,
    clientName: client.clientName, clientVersion: client.clientVersion,
    binding, eventId: lastStr('EVENT_ID'),
    userSessionId: lastStr('USER_SESSION_ID') || null,
    challenge: challengeCall.challenge,
  };
}

// ---------- minimal CDP client ----------
const profile = mkdtempSync(join(tmpdir(), 'sabr-token-probe-'));
const port = 19224;
const proxyUrl = process.env.https_proxy || process.env.HTTPS_PROXY || '';
const proxy = proxyUrl ? new URL(proxyUrl) : null;
const chromeArgs = [
  '--headless=new', '--disable-gpu', '--no-sandbox', '--disable-dev-shm-usage',
  `--remote-debugging-port=${port}`, `--user-data-dir=${profile}`,
];
if (proxy) chromeArgs.push(`--proxy-server=${proxy.protocol}//${proxy.host}`);
chromeArgs.push('about:blank');
const chrome = spawn(CHROME, chromeArgs, { stdio: ['ignore', 'pipe', 'pipe'] });
let chromeLog = '';
chrome.stderr.on('data', d => { chromeLog += d; });
const sleep = ms => new Promise(r => setTimeout(r, ms));
async function waitJson(path, tries = 50) {
  for (let i = 0; i < tries; i++) {
    try { const r = await fetch(`http://127.0.0.1:${port}${path}`); if (r.ok) return r.json(); } catch {}
    await sleep(200);
  }
  throw new Error('chrome DevTools endpoint did not come up: ' + chromeLog.slice(-500));
}
const version = await waitJson('/json/version');
const target = await (await fetch(`http://127.0.0.1:${port}/json/new?about:blank`, { method: 'PUT' })).json();
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
let msgId = 0;
const pending = new Map();
ws.onmessage = ev => {
  const m = JSON.parse(ev.data);
  if (m.id && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); return; }
  if (m.method === 'Fetch.authRequired' && proxy) {
    cdp('Fetch.continueWithAuth', {
      requestId: m.params.requestId,
      authChallengeResponse: {
        response: 'ProvideCredentials',
        username: decodeURIComponent(proxy.username),
        password: decodeURIComponent(proxy.password),
      },
    });
  } else if (m.method === 'Fetch.requestPaused') {
    const req = m.params.request;
    if (m.params.resourceType === 'Document' && req.url.startsWith('https://www.youtube.com/')) {
      // Blank first-party page, same role as PipePipe's
      // loadDataWithBaseURL("https://www.youtube.com/", blank):
      // real youtube.com origin, no real page load needed.
      cdp('Fetch.fulfillRequest', {
        requestId: m.params.requestId,
        responseCode: 200,
        responseHeaders: [{ name: 'Content-Type', value: 'text/html; charset=utf-8' }],
        body: Buffer.from('<!doctype html><html><head><title></title></head><body></body></html>').toString('base64'),
      });
    } else {
      cdp('Fetch.continueRequest', { requestId: m.params.requestId });
    }
  }
};
function cdp(method, params = {}) {
  const id = ++msgId;
  ws.send(JSON.stringify({ id, method, params }));
  return new Promise(res => pending.set(id, res));
}
async function evaluate(expression, awaitPromise = false) {
  const r = await Promise.race([
    cdp('Runtime.evaluate', { expression, awaitPromise, returnByValue: true }),
    sleep(30000).then(() => { throw new Error('Runtime.evaluate timed out'); }),
  ]);
  const res = r.result;
  if (res?.exceptionDetails) throw new Error('page JS error: ' +
    (res.exceptionDetails.exception?.description || res.exceptionDetails.text));
  return res?.result?.value;
}
async function pollProbe(timeoutMs, what) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const v = await evaluate('window.__probe ? JSON.stringify(window.__probe) : null');
    if (v) {
      const p = JSON.parse(v);
      if (p.error) throw new Error(what + ' failed in page: ' + p.error);
      if (p.done) return p;
    }
    await sleep(250);
  }
  throw new Error(what + ' timed out after ' + timeoutMs + 'ms');
}

try {
  console.log('browser:', version.Browser);
  await cdp('Page.enable');
  await cdp('Runtime.enable');
  await cdp('Fetch.enable', { handleAuthRequests: true });
  // UA must match the engine (PipePipe strips the WebView marker the same way);
  // headless-shell reports HeadlessChrome, normalize that token only.
  let ua = await evaluate('navigator.userAgent');
  ua = ua.replace('HeadlessChrome/', 'Chrome/');
  await cdp('Emulation.setUserAgentOverride', { userAgent: ua });
  console.log('ua:', ua);

  // 1) bootstrap from YouTube home, same UA + cookie as PipePipe
  const home = await fetch('https://www.youtube.com/?app=desktop&persist_app=1', {
    headers: { 'User-Agent': ua, 'Accept-Language': 'en-US', Cookie: COOKIE }, signal: AbortSignal.timeout(60000),
  });
  console.log('home status:', home.status);
  if (home.status !== 200) throw new Error('home fetch failed');
  const boot = parseBootstrap(await home.text());
  console.log('bootstrap:', JSON.stringify({
    clientName: boot.clientName, clientVersion: boot.clientVersion,
    binding: boot.binding, hasVisitorData: !!boot.visitorData,
    hasDataSyncId: !!boot.dataSyncId, hasUserSessionId: !!boot.userSessionId,
    interpreter: boot.challenge.interpreterJavascript ? 'inline' : boot.challenge.interpreterUrl,
  }));
  if (boot.binding === 'NONE') throw new Error('no supported PO token binding');

  let interpreter = boot.challenge.interpreterJavascript;
  if (!interpreter) {
    const r = await fetch(boot.challenge.interpreterUrl, { headers: { 'User-Agent': ua }, signal: AbortSignal.timeout(60000) });
    interpreter = await r.text();
    console.log('interpreter fetched:', interpreter.length, 'bytes');
  }

  // 2) blank youtube.com-origin page + PipePipe bridge shim + sabr_po_token.js
  // PipePipe uses loadDataWithBaseURL("https://www.youtube.com/", blank).
  // CDP equivalent: commit a youtube.com navigation, stop loading, then
  // replace the document while keeping the origin.
  await cdp('Page.navigate', { url: 'https://www.youtube.com/' });
  let origin = null;
  for (let i = 0; i < 60; i++) {
    await sleep(500);
    try { origin = await evaluate('location.origin'); if (process.env.PROBE_DEBUG && i % 10 === 0) console.log('nav poll', i, await evaluate('location.href + " | " + document.readyState + " | " + document.title')); } catch (e) { origin = null; if (process.env.PROBE_DEBUG && i % 10 === 0) console.log('nav poll err', String(e).slice(0,200)); }
    if (origin === 'https://www.youtube.com') break;
  }
  console.log('page origin:', origin);
  if (origin !== 'https://www.youtube.com') throw new Error('could not commit youtube.com origin');
  await cdp('Page.stopLoading');
  await evaluate('document.open(); document.write("<!doctype html><html><head></head><body></body></html>"); document.close(); true');
  console.log('blanked origin:', await evaluate('location.origin'));
  await evaluate(`window.__probe = {};
    window.PipePipeWebViewBridge = {
      onSabrLocalDomRunBotguardResult: (sid, resp) => { window.__probe = { done: true, botguardResponse: resp }; },
      onSabrLocalDomJsInitializationError: (sid, err) => { window.__probe = { error: String(err) }; },
      onSabrLocalDomMinterReady: () => { window.__probe = { done: true, minterReady: true }; },
      onSabrLocalDomObtainPoTokenResult: (sid, id, csv) => { window.__probe = { done: true, identifier: id, csv }; },
      onSabrLocalDomObtainPoTokenError: (sid, id, err) => { window.__probe = { error: String(err) }; },
    }; true`);
  await evaluate(readFileSync(PO_JS, 'utf8') + '\ntrue');
  const challengeData = {
    interpreterJavascript: { privateDoNotAccessOrElseSafeScriptWrappedValue: interpreter },
    program: boot.challenge.program,
    globalName: boot.challenge.globalName,
  };
  await evaluate(`window.__probe = {};
    pipepipeSabrRunBotguard('probe', ${JSON.stringify(boot.eventId)}, ${JSON.stringify(challengeData)}); true`);
  const bg = await pollProbe(60000, 'BotGuard run');
  console.log('botguardResponse bytes:', bg.botguardResponse.length);

  // 3) GenerateIT -> integrity token
  let itResp = null;
  for (let attempt = 1; attempt <= 3 && !itResp; attempt++) {
    try {
      itResp = await fetch('https://jnn-pa.googleapis.com/$rpc/google.internal.waa.v1.Waa/GenerateIT', {
        method: 'POST',
        headers: {
          'User-Agent': ua, Accept: 'application/json',
          'Content-Type': 'application/json+protobuf',
          'x-goog-api-key': API_KEY, 'x-user-agent': 'grpc-web-javascript/0.1',
        },
        body: `[ "${REQUEST_KEY}", "${bg.botguardResponse}" ]`,
        signal: AbortSignal.timeout(45000),
      });
    } catch (e) {
      console.log('GenerateIT attempt', attempt, 'failed:', String(e).slice(0, 160));
      if (attempt === 3) throw e;
      await sleep(2000);
    }
  }
  console.log('GenerateIT status:', itResp.status);
  if (itResp.status !== 200) throw new Error('GenerateIT failed: ' + (await itResp.text()).slice(0, 300));
  const itData = await itResp.json();
  const integrity = Buffer.from(itData[0].replace(/-/g, '+').replace(/_/g, '/').replace(/\./g, '='), 'base64');
  console.log('integrity token bytes:', integrity.length, 'ttlSeconds:', itData[1]);

  // 4) create minter + mint
  await evaluate(`window.__probe = {};
    pipepipeSabrCreateMinter('probe', new Uint8Array([${[...integrity].join(',')}])); true`);
  await pollProbe(30000, 'minter creation');
  console.log('minter ready');

  const identifier = boot.binding === 'CONTENT'
    ? VIDEO_ID
    : (boot.dataSyncId || boot.visitorData);
  const u8 = [...Buffer.from(identifier, 'utf8')].join(',');
  await evaluate(`window.__probe = {};
    pipepipeSabrObtainPoToken('probe', ${JSON.stringify(identifier)}, new Uint8Array([${u8}])); true`);
  const got = await pollProbe(30000, 'mint');
  const token = Buffer.from(got.csv.split(',').map(Number));
  if (!token.length) throw new Error('empty token');
  const result = {
    visitorData: boot.visitorData,
    clientVersion: boot.clientVersion,
    // PipePipe: Base64.getUrlEncoder().withoutPadding()
    playerPoToken: token.toString('base64url'),
    userSessionId: boot.userSessionId,
    binding: boot.binding,
    videoId: VIDEO_ID,
  };
  console.log('minted tokenBytes:', token.length, 'binding:', boot.binding);
  if (OUT_FILE) {
    const { writeFileSync } = await import('node:fs');
    writeFileSync(OUT_FILE, JSON.stringify(result), { mode: 0o600 });
    console.log('token json written:', OUT_FILE);
  } else {
    console.log(JSON.stringify(result));
  }
  console.log('MINT_OK');
} finally {
  if (process.env.PROBE_DEBUG) console.log('chrome log tail:', chromeLog.slice(-2000));
  try { ws.close(); } catch {}
  chrome.kill('SIGKILL');
}
