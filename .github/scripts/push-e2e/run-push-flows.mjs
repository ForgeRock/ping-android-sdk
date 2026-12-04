#!/usr/bin/env node
/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

// Push e2e flow runner (CI + local): drives the sample app through push
// registration and push authentication against a live AIC tenant, using plain
// adb + uiautomator instead of Appium.
//
// Flow (mirrors the openam#28854 POC, adapted to the sample app's Compose UI):
//
//   1. POST to push-reg-v1 with zero-page login headers -> registration URI
//      from the HiddenValueCallback (IDToken3 / mfaDeviceRegistration)
//   2. POST the URI to the poster service -> QR appears in the virtual scene
//   3. Drive the app: HOME -> "MFA Accounts" -> FAB "Add Account" ->
//      "Scan QR Code" -> camera scans the virtual scene -> app POSTs the
//      registration response to AM -> AM confirms -> tokenId
//   4. POST to push-auth-v1 -> AM sends an FCM push -> approve it in-app
//      (notification drawer Approve action or the in-app response screen)
//   5. Resume the AM transaction -> tokenId
//
// Configuration (env):
//   PUSH_E2E_HOST       tenant host, e.g. openam-sdks.forgeblocks.com   (required)
//   PUSH_E2E_REALM      realm path                                      (default alpha)
//   PUSH_E2E_TREE_REG   registration journey                            (default push-reg-v1)
//   PUSH_E2E_TREE_AUTH  authentication journey                          (default push-auth-v1)
//   PUSH_E2E_USER       zero-page username                              (required)
//   PUSH_E2E_PASSWORD   zero-page password (may be literal "ignored" if the
//                       tree's ZeroPageLoginNode does not validate)     (default ignored)
//   POSTER_SERVICE_URL  poster service base                             (default http://127.0.0.1:4724)
//   ANDROID_SERIAL      pinned emulator serial                          (optional)
//   SAMPLE_APP_PKG      sample app package                              (default com.pingidentity.samples.pingsampleapp)
//   PUSH_E2E_TIMEOUT_MS overall deadline per flow                       (default 120000)

import { execFile as execFileCallback } from 'node:child_process';
import { appendFileSync, mkdirSync } from 'node:fs';
import { promisify } from 'node:util';

const execFile = promisify(execFileCallback);

// --------------------------------------------------------------------------
// Structured run log: every step + every AM HTTP call is appended to
// /tmp/push-e2e-run.log (uploaded as part of the diagnostics artifact) and
// echoed to stdout. The summary report is printed at the end of every run —
// pass or fail.
// --------------------------------------------------------------------------

const RUN_LOG = process.env.PUSH_E2E_RUN_LOG || '/tmp/push-e2e-run.log';
mkdirSync('/tmp', { recursive: true });
appendFileSync(RUN_LOG, `\n==== push e2e run started ${new Date().toISOString()} ====\n`);

function logRun(line) {
  const stamped = `[${new Date().toISOString()}] ${line}`;
  console.log(stamped);
  try {
    appendFileSync(RUN_LOG, `${stamped}\n`);
  } catch {
    // log file is best-effort; never fail the run over it
  }
}

// Wrap fetch so every HTTP call (method, URL, status, duration, and a safe
// summary of the JSON body) lands in the run log. Request headers are NEVER
// logged (they carry the password and the admin token); response bodies are
// truncated and authId/tokenId-style long values are shortened.
let httpSeq = 0;
const origFetch = globalThis.fetch;
globalThis.fetch = async function loggedFetch(url, init = {}) {
  const id = ++httpSeq;
  const method = init.method ?? 'GET';
  const started = Date.now();
  logRun(`http #${id} --> ${method} ${url}`);
  const response = await origFetch(url, init);
  const ms = Date.now() - started;
  let bodyNote = '';
  try {
    const cloned = response.clone();
    const text = await cloned.text();
    bodyNote = summarizeBody(text);
  } catch {
    bodyNote = '<unreadable body>';
  }
  logRun(`http #${id} <-- ${response.status} in ${ms}ms ${bodyNote}`);
  return response;
};

function summarizeBody(text) {
  if (!text) return '(empty body)';
  let json;
  try {
    json = JSON.parse(text);
  } catch {
    return `text[${text.length}] ${text.slice(0, 120).replace(/\s+/g, ' ')}`;
  }
  const parts = [];
  // Presence markers only: tokenId/authId are credentials — never log even a
  // prefix of them (CI output and the run log are world-readable).
  if (json.tokenId) parts.push(`tokenId=<present ${String(json.tokenId).length} chars>`);
  if (json.authId) parts.push(`authId=<present ${String(json.authId).length} chars>`);
  if (Array.isArray(json.callbacks)) {
    parts.push(`callbacks=[${json.callbacks.map((cb) => cb.type).join(', ')}]`);
  }
  if (json.result) parts.push(`result=${json.result.length} item(s)`);
  if (json.code || json.message) parts.push(`error=${json.code ?? ''} ${json.message ?? ''}`.trim().slice(0, 120));
  if (json.status) parts.push(`status=${json.status}`);
  if (!parts.length) parts.push(`keys=[${Object.keys(json).slice(0, 8).join(',')}]`);
  return `{${parts.join(' ')}}`;
}

const HOST = required('PUSH_E2E_HOST');
const REALM = process.env.PUSH_E2E_REALM || 'alpha';
const TREE_REG = process.env.PUSH_E2E_TREE_REG || 'push-reg-v1';
const TREE_AUTH = process.env.PUSH_E2E_TREE_AUTH || 'push-auth-v1';
const USER = required('PUSH_E2E_USER');
const PASSWORD = process.env.PUSH_E2E_PASSWORD || 'ignored';
const POSTER = process.env.POSTER_SERVICE_URL || 'http://127.0.0.1:4724';
const PKG = process.env.SAMPLE_APP_PKG || 'com.pingidentity.samples.pingsampleapp';
const OVERALL_MS = Number(process.env.PUSH_E2E_TIMEOUT_MS || 120_000);

const ADB_ARGS = process.env.ANDROID_SERIAL ? ['-s', process.env.ANDROID_SERIAL] : [];

function required(name) {
  const value = process.env[name];
  if (!value) {
    console.error(`Missing required env ${name}`);
    process.exit(2);
  }
  return value;
}

async function adb(args, opts = {}) {
  return execFile('adb', [...ADB_ARGS, ...args], {
    encoding: 'utf8',
    maxBuffer: 8_388_608,
    // Per-call bound: the polling loops check their deadlines only BETWEEN adb
    // calls, so a single wedged `adb shell` (offline emulator, stuck
    // uiautomator dump) would otherwise hang until the job timeout with no
    // diagnostics. Callers override via opts when they need longer.
    timeout: 60_000,
    killSignal: 'SIGKILL',
    ...opts,
  });
}

async function shell(cmd) {
  const result = await adb(['shell', cmd]);
  return (result.stdout ?? '').replace(/\r/g, '');
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

// Dump to /data/local/tmp (shell-user-writable on every API level; /sdcard writes can
// fail depending on FUSE/scoped-storage state — run 5 died exactly there on API 34).
// The dump can transiently fail (accessibility service not settled, screen state);
// its failure mode is "exit 0 + error on stdout + no file", so verify the file exists
// and retry a few times before giving up.
const UI_DUMP_PATH = '/data/local/tmp/push-e2e-window.xml';

async function uiDumpOnce() {
  // Remove a stale dump first so a failed dump can't be mistaken for success.
  await shell(`rm -f ${UI_DUMP_PATH}`);
  const dumpOut = await shell(`uiautomator dump ${UI_DUMP_PATH}`);
  const check = await shell(`[ -s ${UI_DUMP_PATH} ] && echo ok`);
  if (!check.includes('ok')) {
    throw new Error(`uiautomator dump produced no output: ${dumpOut.trim().slice(0, 120)}`);
  }
  return shell(`cat ${UI_DUMP_PATH}`);
}

async function uiDump() {
  let lastError;
  for (let attempt = 1; attempt <= 3; attempt += 1) {
    try {
      return await uiDumpOnce();
    } catch (error) {
      lastError = error;
      await sleep(1_000 * attempt);
    }
  }
  throw lastError;
}

// Center of the first node whose content-desc or text matches `needle`.
// Note: uiautomator XML lists BOTH text and content-desc attributes on every
// node; match per-node on either attribute rather than a single regex over
// attribute pairs (text="" would otherwise shadow a later content-desc hit).
function findNodeBounds(source, needle) {
  const nodeRe = /<node\b[^>]*>/g;
  let node;
  while ((node = nodeRe.exec(source)) !== null) {
    const markup = node[0];
    if (!markup.includes(needle)) {
      continue;
    }
    const desc = markup.match(/content-desc="([^"]*)"/);
    const text = markup.match(/\btext="([^"]*)"/);
    // Match the needle against BOTH attributes independently: a node can carry
    // both (e.g. text="Approve" + content-desc="Confirm sign-in"), and the
    // needle may sit in either one.
    const matches = (attr) => attr?.[1]?.includes(needle);
    if (!matches(desc) && !matches(text)) {
      continue;
    }
    const bounds = markup.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);
    if (!bounds) {
      continue;
    }
    const x1 = Number(bounds[1]);
    const y1 = Number(bounds[2]);
    const x2 = Number(bounds[3]);
    const y2 = Number(bounds[4]);
    return { x: Math.round((x1 + x2) / 2), y: Math.round((y1 + y2) / 2) };
  }
  return null;
}

async function tapLabel(needle, { timeoutMs = 10_000, pollMs = 1_000, required = true } = {}) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const source = await uiDump();
    const point = findNodeBounds(source, needle);
    if (point) {
      await adb(['shell', 'input', 'tap', String(point.x), String(point.y)]);
      return point;
    }
    await sleep(pollMs);
  }
  if (required) {
    throw new Error(`UI anchor not found within ${timeoutMs}ms: "${needle}"`);
  }
  return null;
}

async function waitForLabel(needle, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const source = await uiDump();
    if (source.includes(needle)) {
      return source;
    }
    await sleep(1_000);
  }
  throw new Error(`UI state not reached within ${timeoutMs}ms: "${needle}"`);
}

// --------------------------------------------------------------------------
// AM client (zero-page login + callback-echo resume, as in the POC scripts)
// --------------------------------------------------------------------------

function amHeaders(refererTree) {
  return {
    Accept: 'application/json',
    'Accept-API-Version': 'protocol=1.0,resource=2.1',
    'Content-Type': 'application/json',
    Origin: `https://${HOST}`,
    Referer: `https://${HOST}/am/XUI/?realm=/${REALM}&authIndexType=service&authIndexValue=${refererTree}`,
    'X-OpenAM-Username': USER,
    'X-OpenAM-Password': PASSWORD,
    'x-requested-with': 'forgerock-sdk',
  };
}

async function amAuthenticate(tree, { zeroPage = true, cookies = new Map(), body = '' } = {}) {
  const url = `https://${HOST}/am/json/realms/root/realms/${REALM}/authenticate?authIndexType=service&authIndexValue=${tree}`;
  const headers = { ...amHeaders(tree) };
  if (!zeroPage) {
    delete headers['X-OpenAM-Username'];
    delete headers['X-OpenAM-Password'];
  }
  if (cookies.size > 0) {
    headers.Cookie = [...cookies.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
  }

  const response = await fetch(url, { method: 'POST', headers, body, signal: AbortSignal.timeout(30_000) });
  for (const raw of response.headers.getSetCookie?.() ?? []) {
    const [pair] = raw.split(';');
    const idx = pair.indexOf('=');
    if (idx > 0) cookies.set(pair.slice(0, idx).trim(), pair.slice(idx + 1).trim());
  }
  const json = await response.json();
  if (!response.ok) {
    // Describe WITHOUT the raw body: AM authentication responses can carry
    // authIds, callback values (including the pushauth registration URI and
    // its secret in a HiddenValueCallback) — none of which may reach the
    // world-readable CI log. Status + allowlisted fields only.
    throw new Error(`AM ${tree} failed: HTTP ${response.status} ${describeAmError(json)} | zeroPage=${zeroPage} cookies=[${[...cookies.keys()].join(',')}] bodyLen=${body.length}`);
  }
  return json;
}

// Allowlisted summary of an AM error payload — never the raw body.
function describeAmError(json) {
  if (!json || typeof json !== 'object') return '(non-object body)';
  const parts = [];
  if (json.code !== undefined) parts.push(`code=${json.code}`);
  if (json.reason !== undefined) parts.push(`reason=${json.reason}`);
  if (json.status !== undefined) parts.push(`status=${json.status}`);
  if (json.message !== undefined) {
    // AM's message can echo callback detail; cap it and strip anything that
    // looks like a pushauth URI before it can reach the log.
    const safe = String(json.message).replace(/pushauth:\/\/\S+/g, '<pushauth-uri>').slice(0, 160);
    parts.push(`message=${safe}`);
  }
  if (!parts.length) parts.push(`keys=[${Object.keys(json).slice(0, 8).join(',')}]`);
  return parts.join(' ');
}

// Never replay zero-page headers on continuations (breaks AM zero-page handling);
// strip TextOutputCallbacks (display-only) from the echo.
function continuationBody(amResponse) {
  return JSON.stringify({
    authId: amResponse.authId,
    callbacks: (amResponse.callbacks ?? []).filter((cb) => cb.type !== 'TextOutputCallback'),
  });
}

async function amResumeUntilToken(tree, amResponse, cookies, { timeoutMs = OVERALL_MS, intervalMs = 2_000 } = {}) {
  const deadline = Date.now() + timeoutMs;
  let payload = continuationBody(amResponse);
  while (Date.now() < deadline) {
    const json = await amAuthenticate(tree, { zeroPage: false, cookies, body: payload });
    if (json.tokenId) {
      return json.tokenId;
    }
    if (!json.callbacks) {
      // Same rule as amAuthenticate: no raw response bodies in errors — an
      // unexpected continuation response can still carry authId/callbacks.
      throw new Error(`AM ${tree}: unexpected continuation response ${describeAmError(json)}`);
    }
    payload = continuationBody(json);
    await sleep(intervalMs);
  }
  throw new Error(`AM ${tree}: timed out waiting for tokenId`);
}

function extractRegistrationUri(amResponse) {
  const uris = (amResponse.callbacks ?? [])
    .filter((cb) => cb.type === 'HiddenValueCallback')
    .flatMap((cb) => cb.output ?? [])
    .filter((o) => o.name === 'value' && typeof o.value === 'string' && o.value.startsWith('pushauth://'))
    .map((o) => o.value);
  if (uris.length !== 1) {
    throw new Error(`Expected exactly one pushauth:// registration URI, got ${uris.length}`);
  }
  return uris[0];
}

async function posterSwap(uri) {
  const response = await fetch(`${POSTER}/poster`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ uri }),
    signal: AbortSignal.timeout(30_000),
  });
  const body = await response.json();
  if (!response.ok) {
    throw new Error(`Poster swap failed: HTTP ${response.status} ${JSON.stringify(body)}`);
  }
  return body;
}

// --------------------------------------------------------------------------
// App navigation helpers
// --------------------------------------------------------------------------

// Wipe the app's data (accounts, FCM token, settings) so every run starts from
// the same first-launch state. Required between runs: a registered account
// makes the next scan fail with DuplicateCredentialException ("account already
// exists"). Re-grants runtime permissions (pm clear revokes them) and relaunches.
async function resetAppData() {
  console.log('[push-e2e] resetting app data (pm clear + permission re-grant)');
  await adb(['shell', 'pm', 'clear', PKG]);
  await adb(['shell', 'pm', 'grant', PKG, 'android.permission.CAMERA']);
  await adb(['shell', 'pm', 'grant', PKG, 'android.permission.POST_NOTIFICATIONS']);
}

// Poll logcat until the SDK reports the FCM device token is set. The token fetch
// happens asynchronously after app launch; a QR that decodes before it completes
// makes registration fail with DeviceTokenMissingException.
//
// Only THIS launch's evidence counts: pm clear does not clear the logcat
// buffer's earlier lines, so on a direct local rerun a stale
// "Firebase device token set" from a previous launch would satisfy the gate
// before the current app has a token. logcat -v time stamps every line; we
// snapshot the device clock at run start and only accept lines newer than it.
//
// Fail-soft on purpose: the first CI run of this gate aborted the whole run at
// 60 s even though the app was healthy — GMS on a freshly created runner emulator
// can take longer than the window, and the run's own artifacts are the better
// witness either way. Warn and continue; if the token truly is missing, the
// registration step fails with the precise SDK error instead of a gate guess.
// The only hard requirement kept here is that the token must exist before a QR
// could plausibly decode, so keep waiting as long as the budget allows.
async function waitForFcmToken(timeoutMs = 120_000, sinceDeviceTime = null) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      if (sinceDeviceTime) {
        // Time-scoped: only lines stamped after this launch's snapshot.
        const out = await shell(
          `logcat -d -v time -T '${sinceDeviceTime}' | grep -cE "Firebase device token set"`,
        );
        if (out.trim() !== '0') {
          return 'token set';
        }
      } else {
        const out = await shell('logcat -d | grep -cE "Firebase device token set"');
        if (out.trim() !== '0') {
          return 'token set';
        }
      }
    } catch {
      // logcat hiccup: keep polling
    }
    await sleep(2_000);
  }
  logRun('WARNING: FCM device token not seen in logcat within '
    + `${timeoutMs}ms; proceeding — registration will fail with the precise SDK error if it is truly missing`);
  return 'token NOT observed (continuing)';
}

// Device-clock snapshot (logcat -T format: "MM-DD HH:MM:SS.mmm") marking the
// start of THIS app launch — captured right after `pm clear`, BEFORE the app
// relaunches; the FCM gate only accepts logcat lines stamped after it, so
// stale evidence from earlier launches is ignored. Returns null if the device
// clock can't be read (the gate then falls back to the whole-buffer scan).
async function currentDeviceTime() {
  try {
    const out = await shell('date "+%m-%d %H:%M:%S.000"');
    const stamp = out.trim();
    return /^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}$/.test(stamp) ? stamp : null;
  } catch {
    return null;
  }
}

// Delete every push device registered for the test user on the AM side, so the
// registration tree takes the full QR path. Uses the admin token from
// PUSH_E2E_ADMIN_TOKEN (frodo-style bearer); skipped when absent.
async function deleteServerDevices() {
  const token = process.env.PUSH_E2E_ADMIN_TOKEN;
  if (!token) {
    console.log('[push-e2e] PUSH_E2E_ADMIN_TOKEN not set; skipping server-side device cleanup');
    return;
  }
  const baseUrl = `https://${HOST}/am/json/realms/root/realms/${REALM}/users/${USER}/devices/2fa/push`;
  const response = await fetch(`${baseUrl}?_queryFilter=true`, {
    headers: {
      Authorization: `Bearer ${token}`,
      'Accept-API-Version': 'protocol=1.0,resource=1.0',
    },
    signal: AbortSignal.timeout(30_000),
  });
  const json = await response.json();
  if (!response.ok) {
    // Fail here, with the real cause: iterating a 401/403/404 body silently
    // deletes nothing, and the run then dies later with the misleading
    // "Expected exactly one pushauth:// registration URI" error.
    throw new Error(`Listing push devices failed: HTTP ${response.status} ${JSON.stringify(json).slice(0, 300)}`);
  }
  for (const device of json.result ?? []) {
    const id = device.uuid ?? device._id;
    // 200 with the deleted payload = success on this endpoint; 404 = already gone.
    // AM sometimes returns 500 on the FIRST delete while still removing the device
    // (observed live) — re-list to confirm rather than failing the run.
    const del = await fetch(`${baseUrl}/${id}`, {
      method: 'DELETE',
      headers: {
        Authorization: `Bearer ${token}`,
        'Accept-API-Version': 'protocol=1.0,resource=1.0',
      },
      signal: AbortSignal.timeout(30_000),
    });
    if (del.ok || del.status === 404) {
      console.log(`[push-e2e] server device ${id} deleted: HTTP ${del.status}`);
      continue;
    }
    const recheck = await fetch(`${baseUrl}?_queryFilter=true`, {
      headers: {
        Authorization: `Bearer ${token}`,
        'Accept-API-Version': 'protocol=1.0,resource=1.0',
      },
      signal: AbortSignal.timeout(30_000),
    });
    const recheckJson = await recheck.json();
    // Only a SUCCESSFUL re-list may prove absence: a failed one (503, auth
    // error) yields no result array, and treating that as "gone" would start
    // registration with the stale device still on the server.
    if (!recheck.ok) {
      throw new Error(`Re-listing push devices failed: HTTP ${recheck.status} ${JSON.stringify(recheckJson).slice(0, 300)}`);
    }
    const stillThere = (recheckJson.result ?? []).some((d) => (d.uuid ?? d._id) === id);
    if (!stillThere) {
      console.log(`[push-e2e] server device ${id} deleted despite HTTP ${del.status} (re-listed: gone)`);
    } else {
      throw new Error(`Failed to delete server device ${id}: HTTP ${del.status}, still present after re-list`);
    }
  }
}

async function launchApp() {
  // Bring the sample app to the foreground and VERIFY it owns the screen.
  // Any other app in front (a previous test app, the launcher) would make the
  // UI-dump anchors match against the wrong UI or hang.
  //
  // `am start` with the explicit component, not `monkey -p`: monkey's launcher
  // query can refuse a package in the stopped state (freshly `pm clear`-ed —
  // exit -5 "no activities found"), while am start launches it regardless. Seen
  // on a local API 36 arm64 image after a wipe-data boot; am start is immune.
  for (let attempt = 0; attempt < 3; attempt += 1) {
    await adb(['shell', 'am', 'force-stop', PKG]);
    await sleep(1_000);
    await adb(['shell', 'am', 'start', '-n', `${PKG}/.MainActivity`]);
    await sleep(4_000);
    if ((await foregroundPackage()) === PKG) {
      return;
    }
  }
  throw new Error(`Sample app ${PKG} did not reach the foreground`);
}

async function foregroundPackage() {
  // API-level dependent: newer builds print "topResumedActivity=", older ones
  // "ResumedActivity:". Both name the package as "<pkg>/<activity>" inside the
  // ActivityRecord; match either separator.
  const out = await shell('dumpsys activity activities | grep -E "ResumedActivity"');
  const match = out.match(/ResumedActivity[:=]\s*ActivityRecord\{[^}]*\s([^\s/]+)\//);
  return match ? match[1] : null;
}

async function navigateToAccounts() {
  // HOME -> MFA section -> "MFA Accounts" row (subtitle "Manage TOPT, HOTP and
  // push accounts"). The subtitle is the unique anchor: a PingOne MFA section
  // item also displays "MFA Accounts" as its title, so match the subtitle text.
  // The row sits below the fold; scroll down until it enters the accessibility
  // tree, then tap it. If the app is already on the Accounts screen (leftover
  // state), skip navigation.
  {
    const source = await uiDump();
    if (source.includes('Add Account') || source.includes('No accounts')) {
      return; // already there
    }
  }
  const deadline = Date.now() + 45_000;
  let tracedAt = 0;
  while (Date.now() < deadline) {
    const source = await uiDump();
    if (source.includes('Add Account') || source.includes('No accounts')) {
      return; // Accounts screen reached (post-tap)
    }
    // SystemUI ANR recovery: a freshly-booted CI emulator's SystemUI can stop
    // responding while GMS provisioning hammers it (run 42884871951: the
    // "System UI isn't responding" dialog covered the screen for the entire
    // 45s window and the step timed out without ever seeing the app). Tap
    // "Wait" to dismiss the dialog and give SystemUI time to catch up.
    if (source.includes("System UI isn't responding")) {
      const waitBtn = findNodeBounds(source, 'Wait');
      if (waitBtn) {
        logRun('navigateToAccounts: System UI ANR dialog detected; tapping "Wait"');
        await adb(['shell', 'input', 'tap', String(waitBtn.x), String(waitBtn.y)]);
        await sleep(3_000);
        continue;
      }
    }
    // Every ~15s, log the visible text labels so a CI failure shows what the
    // app was actually displaying (welcome screen? dialog? empty home?).
    if (Date.now() - tracedAt > 15_000) {
      tracedAt = Date.now();
      const texts = [...source.matchAll(/text="([^"]{1,60})"/g)]
        .map((m) => m[1])
        .filter((t) => t.trim() && !/^\d+$/.test(t))
        .slice(0, 15);
      const descs = [...source.matchAll(/content-desc="([^"]{1,60})"/g)]
        .map((m) => m[1])
        .filter((t) => t.trim())
        .slice(0, 10);
      logRun(`navigateToAccounts waiting; visible text=[${texts.join(' | ')}] desc=[${descs.join(' | ')}]`);
    }
    const point = findNodeBounds(source, 'Manage TOPT');
    if (point) {
      await adb(['shell', 'input', 'tap', String(point.x), String(point.y)]);
      await sleep(2_000);
      continue;
    }
    await adb(['shell', 'input', 'swipe', ...await swipeUpCoords(), '600']);
    await sleep(1_200);
  }
  throw new Error('UI anchor not found within 45000ms: "Manage TOPT" row');
}

// Screen-relative upward swipe: from 78% height to 35% height, horizontally centered.
// Hardcoded pixel coordinates break on the CI's default 320x640 AVD skin (run 8: the
// swipe went off-screen, the MFA section never entered the accessibility tree).
async function swipeUpCoords() {
  if (!swipeUpCoords.cache) {
    const size = await shell('wm size');
    // wm size prints "Physical size: WxH" and, when a display override is set,
    // an "Override size: WxH" AFTER it. The override is the active display —
    // matching the first occurrence would use the physical size and swipe
    // off-screen (run 8's 320x640 skin lesson).
    const override = size.match(/Override size:\s*(\d+)x(\d+)/);
    const physical = size.match(/Physical size:\s*(\d+)x(\d+)/);
    const match = override ?? physical;
    const width = match ? Number(match[1]) : 1080;
    const height = match ? Number(match[2]) : 2340;
    const x = Math.round(width / 2);
    swipeUpCoords.cache = [String(x), String(Math.round(height * 0.78)), String(x), String(Math.round(height * 0.35))];
  }
  return swipeUpCoords.cache;
}

async function scanQrViaApp() {
  // Accounts screen: FAB "Add Account" opens the menu with "Scan QR Code".
  await tapLabel('Add Account', { timeoutMs: 15_000 });
  await tapLabel('Scan QR Code', { timeoutMs: 10_000 });
  // Verify the scanner screen actually opened and which state it is in:
  //   "Position QR code within frame" = camera preview live
  //   "Camera permission is required" = permission was not granted
  //   neither + back on Accounts = the scanner exited immediately (crash?)
  const scannerState = await waitForScannerState();
  logRun(`scanner state: ${scannerState}`);
}

// Determines which state the scanner screen reached. Returns a human-readable
// tag; never throws. The scan succeeded the moment the QR decoded — telemetry
// about the scanner's UI state must not fail the registration step (all three
// uiautomator retries can fail transiently while the app itself is fine; the
// caller logs whatever tag it gets and the account check decides the outcome).
async function waitForScannerState({ timeoutMs = 12_000 } = {}) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    let source = '';
    try {
      source = await uiDump();
    } catch (error) {
      // Telemetry unavailable this iteration — keep polling until the window
      // closes, then report unknown instead of throwing past the caller.
      logRun(`scanner-state probe failed (will retry until window closes): ${error?.message ?? error}`);
      await sleep(1_000);
      continue;
    }
    if (source.includes('Position QR code within frame')) {
      return 'camera-preview-live';
    }
    if (source.includes('Camera permission is required')) {
      return 'PERMISSION-REQUIRED (camera permission not granted)';
    }
    if (source.includes('No accounts added yet')) {
      return 'scanner-exited-immediately (back on accounts screen)';
    }
    await sleep(1_000);
  }
  return 'scanner-state-unknown (no marker found within timeout)';
}

async function registeredAccountVisible(timeoutMs = 45_000) {
  // Success signals, in order of decisiveness:
  //   1. "Account added successfully" snackbar (shown right after registration)
  //   2. an account row on the Accounts screen — trusted because the run
  //      starts from a pm-cleared app (empty state)
  // Failure signal: the SDK's DuplicateCredentialException text — means stale
  // app state survived and the reset did not happen.
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const source = await uiDump();
    if (source.includes('Account added successfully')) {
      return true;
    }
    if (source.includes('already exists')) {
      throw new Error(
        'Registration rejected: credential already exists on the device (stale app state — resetAppData did not run?)',
      );
    }
    // Scanner closed and an account row is showing (pm-clear guarantees it's new)
    if (source.includes('ForgeRock') && !source.includes('Scan QR Code')) {
      return true;
    }
    await sleep(2_000);
  }
  return false;
}

async function dismissScannerIfOpen() {
  // The scanner may still be open when the decode wait times out (run 12: the
  // retry then failed because the FAB isn't on the scanner screen). If the
  // scanner's title is showing, press BACK to return to Accounts first; also
  // handle a decode-error dialog if one is up.
  let source = await uiDump();
  if (source.includes('Position QR code within frame')) {
    await adb(['shell', 'input', 'keyevent', 'KEYCODE_BACK']);
    await sleep(1_500);
    source = await uiDump();
  }
  if (source.includes('OK') && source.includes('dialog')) {
    const point = findNodeBounds(source, 'OK');
    if (point) {
      await adb(['shell', 'input', 'tap', String(point.x), String(point.y)]);
    }
  }
}

// --------------------------------------------------------------------------
// Push authentication approval
// --------------------------------------------------------------------------

// The in-app push list opens the response screen with an "Approve" button.
// Alternative: approve via the system notification's action button.
async function approvePush(timeoutMs = 90_000) {
  const deadline = Date.now() + timeoutMs;
  const SHADE_RECHECK_MS = 10_000; // re-open the shade at most this often
  let lastShadeCheck = 0;
  while (Date.now() < deadline) {
    const source = await uiDump();
    // 1) In-app response screen "Approve" button (PushNotificationActivity or
    //    NotificationResponseScreen).
    const point = findNodeBounds(source, 'Approve');
    if (point) {
      await adb(['shell', 'input', 'tap', String(point.x), String(point.y)]);
      return 'in-app';
    }
    // 2) Notification shade: re-inspect on EVERY poll iteration — the FCM
    //    notification (with its Approve action) can arrive long after this
    //    loop started, and a once-only check misses it. If the action button
    //    is there, TAP IT WHILE THE SHADE IS OPEN: collapsing first would put
    //    the app screen under the recorded coordinates and tap the wrong
    //    thing. If it is not there, close the shade so the in-app activity
    //    (which can start behind it) becomes visible again.
    if (Date.now() <= deadline - 20_000 && Date.now() - lastShadeCheck >= SHADE_RECHECK_MS) {
      lastShadeCheck = Date.now();
      await adb(['shell', 'cmd', 'statusbar', 'expand-notifications']);
      await sleep(1_500);
      const shade = await uiDump();
      const shadePoint = findNodeBounds(shade, 'Approve');
      if (shadePoint) {
        await adb(['shell', 'input', 'tap', String(shadePoint.x), String(shadePoint.y)]);
        await adb(['shell', 'cmd', 'statusbar', 'collapse']).catch(() => {});
        return 'notification-action';
      }
      await adb(['shell', 'cmd', 'statusbar', 'collapse']);
      await sleep(1_000);
    }
    await sleep(2_000);
  }
  throw new Error(`No Approve control appeared within ${timeoutMs}ms`);
}

async function notificationApproveAction() {
  // Notification action buttons are not in the accessibility tree of the app;
  // the shade inspection in approvePush() is the only way to see and tap them
  // (dumpsys proves the notification exists but yields no tappable bounds).
  return null;
}

// --------------------------------------------------------------------------
// Main — every step is wrapped in runStep() so the run log (and the summary
// report) shows exactly which steps succeeded before a failure.
// --------------------------------------------------------------------------

async function runStep(name, fn) {
  logRun(`step: ${name} ...`);
  const started = Date.now();
  try {
    const result = await fn();
    // Result VALUES are never logged or stored: some steps return secrets
    // (the full pushauth:// URI with its registration secret, raw tokenIds),
    // and these strings reach the world-readable run log, summary and CI
    // output. A step that wants to report detail logs a non-secret message
    // itself (e.g. the URI step's "content withheld from log").
    logRun(`step: ${name} done in ${Date.now() - started}ms`);
    stepOutcomes.push(`${name} — done in ${Date.now() - started}ms`);
    return result;
  } catch (error) {
    logRun(`step: ${name} FAILED after ${Date.now() - started}ms: ${error?.message ?? error}`);
    stepOutcomes.push(`${name} — FAILED after ${Date.now() - started}ms: ${error?.message ?? error}`);
    throw error;
  }
}

// Step outcomes of THIS invocation only, kept in memory. The run log file can
// carry step lines from PREVIOUS runs (a local rerun reuses the same path), and
// reconstructing the summary from the file would replay those stale outcomes in
// a passing run's summary.
const stepOutcomes = [];

async function main() {
  const runStarted = Date.now();
  globalThis.__runStartedAt = runStarted;
  logRun(`tenant=${HOST} realm=${REALM} reg=${TREE_REG} auth=${TREE_AUTH} user=${USER} pkg=${PKG} poster=${POSTER}`);

  // ---------- Cleanup: fresh state on device and server ----------
  await runStep('cleanup: delete server-side push devices', deleteServerDevices);
  await runStep('cleanup: reset app data (pm clear + re-grant)', async () => {
    await resetAppData();
    // Snapshot the DEVICE clock at the pm-clear boundary — the start of THIS
    // app launch. The FCM gate only accepts logcat lines stamped after it.
    // It must be taken HERE, not inside the gate: the token is typically set
    // seconds after launch (during the launch+navigate step), so a snapshot
    // taken when the gate starts would filter the evidence out (run
    // 47425060819: token set at +16s, gate started at +42s, never saw it,
    // hard-failed after 165s). pm clear kills the old process, so nothing can
    // log a token between this snapshot and the relaunch.
    globalThis.__deviceTimeAtLaunch = await currentDeviceTime();
  });

  // ---------- Push registration ----------
  // ORDER MATTERS: the AM transaction's authId expires after ~120 s (measured),
  // so the app must already be sitting on the scanner screen BEFORE the
  // transaction starts — the QR lands in the virtual scene seconds later and
  // the always-on scanner decodes it immediately.
  await runStep('app: launch + navigate to accounts', async () => {
    await launchApp();
    await navigateToAccounts();
  });

  // The QR can decode within seconds of the scanner opening — registration runs
  // right after — so the FCM device token MUST already be set by then, or
  // registration fails with DeviceTokenMissingException (observed: a decode lost
  // that race even 90 s after a fresh pm clear, once). Wait for the SDK's own
  // "Firebase device token set" line before anything can scan.
  //
  // The deadline must COVER the app's own token retry window: the sample app
  // retries getToken with backoff for 150 s (PingSampleApplication), so a gate
  // shorter than that gives up while the app is still working — a token that
  // lands at 130-150 s would then miss the scan. 165 s = 150 s retry budget +
  // margin; a token still absent at the deadline is a genuine failure, so this
  // gate now fails the step instead of warn-and-continuing past it.
  await runStep('app: wait for FCM device token', async () => {
    const status = await waitForFcmToken(165_000, globalThis.__deviceTimeAtLaunch);
    if (status !== 'token set') {
      throw new Error(`FCM device token not set within the app's 150s retry window — registration would fail with DeviceTokenMissingException (${status})`);
    }
    return status;
  });

  const regCookies = new Map();
  let regTx0 = await runStep(`AM: start registration transaction (${TREE_REG})`, () =>
    amAuthenticate(TREE_REG, { cookies: regCookies }),
  );
  const regUri0 = await runStep('AM: extract pushauth:// registration URI', () => {
    const uri = extractRegistrationUri(regTx0);
    logRun('registration URI obtained (content withheld from log)');
    return uri;
  });
  // Mutable so the stale-frame retry can replace BOTH with a fresh transaction:
  // by retry time the original authId can be past its ~120 s expiry.
  let regTx = regTx0;
  let regUri = regUri0;
  await runStep('poster: swap QR into virtual scene', () => posterSwap(regUri));

  await runStep('app: scan QR + wait for registration', () => scanQrViaApp());

  // The run starts from a pm-cleared app (empty Accounts screen), so any
  // account row visible after the scan belongs to this run's registration.
  let visible = await runStep('verify: account appears on device', () => registeredAccountVisible());
  if (!visible) {
    // Stale-frame decode errors are the POC's dominant transient failure; the
    // worker retried once there, we re-run the scan once here.
    logRun('account not visible yet; re-running scan once (stale-frame retry)');
    await runStep('retry: fresh transaction + dismiss scanner + re-swap QR + rescan', async () => {
      // A FRESH transaction: by retry time the original authId can be past its
      // ~120 s expiry (first attempt can burn ~80+ s in waits), and re-posting
      // the old URI would fail with "account never appeared" — a misleading
      // cause. Restart the AM transaction and swap the new QR.
      await dismissScannerIfOpen();
      regTx = await amAuthenticate(TREE_REG, { cookies: regCookies });
      regUri = extractRegistrationUri(regTx);
      logRun(`retry using fresh registration URI (age of original: ${Math.round((Date.now() - runStarted) / 1000)}s since run start)`);
      await posterSwap(regUri);
      await scanQrViaApp();
    });
    visible = await runStep('verify (retry): account appears on device', () => registeredAccountVisible(30_000));
    if (!visible) {
      throw new Error('Registration did not complete: account never appeared on the Accounts screen');
    }
  }
  logRun('registration confirmed on device; resuming AM transaction');

  const regToken = await runStep('AM: resume registration transaction -> tokenId', () =>
    amResumeUntilToken(TREE_REG, regTx, regCookies),
  );
  logRun('REGISTRATION OK');

  // ---------- Push authentication ----------
  const authCookies = new Map();
  const authTx = await runStep(`AM: start authentication transaction (${TREE_AUTH})`, () =>
    amAuthenticate(TREE_AUTH, { cookies: authCookies }),
  );

  const how = await runStep('push: wait for FCM push + approve', () => approvePush());
  logRun(`push approved via ${how}`);

  const authToken = await runStep('AM: resume authentication transaction -> tokenId', () =>
    amResumeUntilToken(TREE_AUTH, authTx, authCookies),
  );
  logRun('AUTH OK');

  printSummary(true, runStarted);
}

// --------------------------------------------------------------------------
// Summary report — printed at the end of EVERY run, pass or fail.
// --------------------------------------------------------------------------

function printSummary(passed, runStarted) {
  const totalSec = Math.round((Date.now() - runStarted) / 1000);
  const lines = [
    '',
    '================ PUSH E2E SUMMARY ================',
    `result:     ${passed ? 'PASSED' : 'FAILED'}`,
    `tenant:     ${HOST} (realm ${REALM}, user ${USER})`,
    `journeys:   reg=${TREE_REG} auth=${TREE_AUTH}`,
    `duration:   ${totalSec}s`,
    ...stepsSummary(),
    `run log:    ${RUN_LOG}`,
    '==================================================',
  ];
  for (const line of lines) {
    console.log(line);
    try { appendFileSync(RUN_LOG, `${line}\n`); } catch { /* best-effort */ }
  }
}

// The step outcomes of the current invocation (in-memory — see stepOutcomes).
function stepsSummary() {
  return stepOutcomes.map((l) => `  ${l}`);
}

main().catch(async (error) => {
  console.error(`[push-e2e] FAILED: ${error?.message ?? error}`);
  printSummary(false, globalThis.__runStartedAt ?? Date.now());
  // Capture what was actually on screen when the run failed: the UI dump is
  // echoed into the run log (and stdout) so a CI failure shows the screen
  // state without needing the diagnostics artifact.
  try {
    const source = await uiDump();
    const texts = [...source.matchAll(/text="([^"]{1,80})"/g)].map((m) => m[1]).filter((t) => t.trim());
    const descs = [...source.matchAll(/content-desc="([^"]{1,80})"/g)].map((m) => m[1]).filter((t) => t.trim());
    logRun(`UI at failure: text=[${texts.slice(0, 20).join(' | ')}] desc=[${descs.slice(0, 12).join(' | ')}]`);
    console.log(`[push-e2e] UI at failure: text=[${texts.slice(0, 20).join(' | ')}] desc=[${descs.slice(0, 12).join(' | ')}]`);
  } catch (dumpError) {
    logRun(`UI at failure: dump unavailable (${dumpError?.message ?? dumpError})`);
    console.log(`[push-e2e] UI at failure: dump unavailable (${dumpError?.message ?? dumpError})`);
  }
  // Screenshot + logcat BEFORE the harness's cleanup trap kills the emulator
  // (the diagnostics step runs after the script, when the emulator is gone).
  try {
    await shell(`screencap -p /data/local/tmp/push-e2e-failure.png`);
    await adb(['pull', '/data/local/tmp/push-e2e-failure.png', 'push-e2e-failure.png']);
    logRun('failure screenshot saved: push-e2e-failure.png');
  } catch (shotError) {
    logRun(`failure screenshot unavailable: ${shotError?.message ?? shotError}`);
  }
  // Camera state evidence: permission grant, CameraX/Camera2/MLKit activity, crashes.
  try {
    const perm = await shell(`dumpsys package ${PKG} | grep -A2 " CAMERA" | head -8`);
    logRun(`camera permission state: ${perm.trim().replace(/\n/g, ' | ')}`);
  } catch { /* best-effort */ }
  try {
    const logs = await shell(
      'logcat -d -t 800 | grep -iE "CameraX|Camera2CameraImpl|CameraDevice|MLKit|barcode|BarcodeScanner|AndroidRuntime|FATAL|virtualscene|emulator.*camera|cameraserver" | tail -60',
    );
    logRun(`camera/crash logcat tail:\n${logs || '(no matching lines)'}`);
  } catch {
    // best-effort
  }
  process.exit(1);
});
