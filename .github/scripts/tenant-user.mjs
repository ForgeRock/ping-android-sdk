#!/usr/bin/env node
/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

// Disposable e2e test users on the shared AIC tenant: create / delete / sweep.
// Shared by every e2e suite (push e2e, the scheduled tenant-wide sweep, ...).
//
// Universal user-name convention (all SDK repos, see SDKS-5506):
//
//   e2e-<sdk>-<suite>-<run-id>-<attempt>-<epoch-millis>-<secure-random>
//
//   <sdk>           android | ios | js   (attribution only)
//   <suite>         journey, davinci, push, oath, ...   ([a-z0-9]+)
//   <run-id>-<attempt>   GitHub run id / attempt, or the literal `local` for developer runs
//   <epoch-millis>  creation time, 13 digits
//   <secure-random> collision-proof suffix ([a-z0-9]{6,32})
//
// `mail` is always <userName>@example.invalid. The sweep only ever deletes users whose
// userName matches this grammar AND whose mail ends with @example.invalid AND that are
// older than the age floor - whatever pattern it is given. The pattern can only NARROW
// the set; it can never widen it beyond well-formed disposable users.
// (The legacy push POC grammar `push-e2e-<tag>-<epoch seconds>` is still recognised so
// old leftovers can be cleaned by passing --pattern 'push-e2e-*'.)
//
// ONE-TIME CLEANUPS: --override-guards (E2E_SWEEP_OVERRIDE_GUARDS=true) switches the
// convention / mail-domain / age guards OFF, so legacy users that never followed the
// convention can be removed. Then ONLY --pattern (userName glob) and --mail-pattern (mail
// glob) decide, both case-insensitive, `*` is the only wildcard, and at least one of them
// needs 3+ leading literal characters (they become the server-side query). Still protected:
// PROTECTED_USER_NAMES (the shared static test user). It is refused on `schedule` events.
// Always run it with --dry-run first and read the list.
//
// Usage:
//   node tenant-user.mjs create   create a user named per the convention (best-effort sweep first)
//   node tenant-user.mjs delete   delete the user in PUSH_E2E_RUN_USER_ID (never fails the job)
//   node tenant-user.mjs sweep    tenant-wide aged sweep of disposable users
//   node tenant-user.mjs cleanup-run   delete the disposable users of ONE finished CI run
//
// Inputs (env):
//   SVCACCT_ID, SVCACCT_JWK   service account used to mint a token (needs the fr:idm:* scope)
//   AIC_HOST                  tenant host (PUSH_E2E_HOST is accepted as a fallback)
//   AIC_REALM                 realm, default alpha (PUSH_E2E_REALM is accepted as a fallback);
//                             users live in the <realm>_user managed object
//   create:  E2E_SDK (default android), E2E_SUITE (default push); GITHUB_RUN_ID /
//            GITHUB_RUN_ATTEMPT form the run tag (absent -> `local`)
//   delete:  PUSH_E2E_RUN_USER_ID   managed object id returned by `create`
//   cleanup-run: GITHUB_RUN_ID (or --run-id), E2E_SDK (default android), --suite (optional),
//            --dry-run. Layer 1 of SDKS-5506: run it ONCE, after every job of the run that
//            creates users has finished. It deletes users whose name carries this run id
//            (any attempt: attempts of one run never overlap) and the sdk, ignoring age.
//            It refuses the shared `local` tag and NEVER fails the job: problems become
//            warnings, and the scheduled sweep removes whatever was left.
//   sweep:   E2E_SWEEP_PATTERN          userName glob, `*` wildcard only (default e2e-*)
//            E2E_SWEEP_MIN_AGE_HOURS    age floor in hours, >= 1 (default 6)
//            E2E_SWEEP_DRY_RUN          `true` = list what would be deleted, delete nothing
//            E2E_SWEEP_MAX_DELETES      cap per run (default 10000; the rest goes next time)
//            E2E_SWEEP_OVERRIDE_GUARDS  `true` = one-time cleanup mode, see above (manual runs only)
//            E2E_SWEEP_MAIL_PATTERN     mail glob, only together with the override
//          The same can be given as flags: --pattern, --min-age-hours, --dry-run, --max-deletes,
//          --override-guards, --mail-pattern.
//
// Output of `create`:
//   - in GitHub Actions (GITHUB_ENV set): PUSH_E2E_RUN_USER / PUSH_E2E_RUN_PASSWORD (masked) /
//     PUSH_E2E_RUN_USER_ID are written to GITHUB_ENV and user_id to GITHUB_OUTPUT.
//   - locally: `export ...` lines on stdout, for `eval "$(node tenant-user.mjs create)"`.
// Diagnostics go to stderr. Neither the token nor the password is ever logged.

import { execFile } from 'node:child_process';
import { randomBytes, randomInt } from 'node:crypto';
import { appendFileSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs, promisify } from 'node:util';

const execFileAsync = promisify(execFile);

// ---------------------------------------------------------------------------
// Naming convention
// ---------------------------------------------------------------------------

export const SDKS = Object.freeze(['android', 'ios', 'js']);
export const DISPOSABLE_MAIL_DOMAIN = 'example.invalid';
export const DEFAULT_PATTERN = 'e2e-*';
export const DEFAULT_MIN_AGE_HOURS = 6;
export const MIN_AGE_FLOOR_HOURS = 1;
export const DEFAULT_MAX_DELETES = 10_000;
// Never deleted, not even with the guards overridden: the static user every e2e suite logs in as.
export const PROTECTED_USER_NAMES = Object.freeze(['sdkuser']);

const UNIVERSAL_NAME = /^e2e-(android|ios|js)-([a-z0-9]+)-(local|\d+-\d+)-(\d{13})-([a-z0-9]{6,32})$/;
const LEGACY_PUSH_NAME = /^push-e2e-(local|\d+-\d+)-(\d{10})$/;

// Run tag: `<run-id>-<attempt>` in GitHub Actions, `local` everywhere else.
export function runTag(env = process.env) {
  if (!/^\d+$/.test(env.GITHUB_RUN_ID ?? '')) {
    return 'local';
  }
  const attempt = /^\d+$/.test(env.GITHUB_RUN_ATTEMPT ?? '') ? env.GITHUB_RUN_ATTEMPT : '1';
  return `${env.GITHUB_RUN_ID}-${attempt}`;
}

export function buildUserName({ sdk, suite, tag, epochMillis, random }) {
  const name = `e2e-${sdk}-${suite}-${tag}-${epochMillis}-${random}`;
  if (!UNIVERSAL_NAME.test(name)) {
    throw new Error(`refusing to build a user name that violates the convention: ${name}`);
  }
  return name;
}

// Returns { format, sdk, suite, tag, createdAtMs } for a well-formed disposable name, else null.
export function parseUserName(name) {
  const text = String(name ?? '');
  let match = UNIVERSAL_NAME.exec(text);
  if (match) {
    return { format: 'universal', sdk: match[1], suite: match[2], tag: match[3], createdAtMs: Number(match[4]) };
  }
  match = LEGACY_PUSH_NAME.exec(text);
  if (match) {
    return { format: 'legacy-push', sdk: 'android', suite: 'push', tag: match[1], createdAtMs: Number(match[2]) * 1000 };
  }
  return null;
}

// ---------------------------------------------------------------------------
// Sweep selection (pure, unit-tested)
// ---------------------------------------------------------------------------

// Pattern = lowercase alphanumerics, `-` and `*` (the only wildcard). The literal part before
// the first `*` must be >= 3 chars: it becomes the server-side `sw` filter, and a pattern like
// `*` must never mean "the whole tenant".
//
// `relaxed` (guard-override mode only) additionally allows A-Z _ . + @ and, for the userName,
// a bare `*`; matching becomes case-insensitive. Quotes, spaces and anything else that could
// alter the query filter or the regex stay rejected.
const escapeRegExp = (text) => text.replace(/[.*+?^${}()|[\]\\-]/g, '\\$&');

export function compilePattern(pattern, { relaxed = false } = {}) {
  const allowed = relaxed ? /^[A-Za-z0-9*+_.@-]+$/ : /^[a-z0-9*-]+$/;
  if (!allowed.test(pattern)) {
    throw new Error(
      `invalid pattern "${pattern}": only ${relaxed ? 'letters, digits, "-_.+@"' : 'a-z, 0-9, "-"'} and "*" are allowed`,
    );
  }
  const parts = pattern.replace(/\*+/g, '*').split('*');
  const prefix = parts[0];
  if (!relaxed && prefix.length < 3) {
    throw new Error(`invalid pattern "${pattern}": it must start with at least 3 literal characters (e.g. e2e-*)`);
  }
  const matcher = new RegExp(`^${parts.map(escapeRegExp).join('.*')}$`, relaxed ? 'i' : '');
  return { prefix, matcher };
}

export function resolveSweepOptions({ env = process.env, argv = [] } = {}) {
  const { values } = parseArgs({
    args: argv,
    options: {
      pattern: { type: 'string' },
      'min-age-hours': { type: 'string' },
      'max-deletes': { type: 'string' },
      'dry-run': { type: 'boolean' },
      'override-guards': { type: 'boolean' },
      'mail-pattern': { type: 'string' },
    },
    strict: true,
  });
  const pattern = values.pattern ?? (env.E2E_SWEEP_PATTERN || DEFAULT_PATTERN);
  const minAgeHours = Number(values['min-age-hours'] ?? (env.E2E_SWEEP_MIN_AGE_HOURS || DEFAULT_MIN_AGE_HOURS));
  const maxDeletes = Number(values['max-deletes'] ?? (env.E2E_SWEEP_MAX_DELETES || DEFAULT_MAX_DELETES));
  const dryRun = values['dry-run'] ?? env.E2E_SWEEP_DRY_RUN === 'true';
  const overrideGuards = values['override-guards'] ?? env.E2E_SWEEP_OVERRIDE_GUARDS === 'true';
  const mailPattern = values['mail-pattern'] ?? (env.E2E_SWEEP_MAIL_PATTERN || '');

  // The override is for deliberate, manual, one-time cleanups. The workflow already withholds
  // it from scheduled runs; this makes the script refuse it too, whatever calls it.
  if (overrideGuards && env.GITHUB_EVENT_NAME === 'schedule') {
    throw new Error('--override-guards is for manual one-time cleanups and is refused on scheduled runs');
  }
  if (mailPattern && !overrideGuards) {
    throw new Error('--mail-pattern only applies together with --override-guards');
  }

  if (!Number.isFinite(minAgeHours) || minAgeHours < MIN_AGE_FLOOR_HOURS) {
    throw new Error(`min age must be a number >= ${MIN_AGE_FLOOR_HOURS} hour (it protects other runs' in-flight users)`);
  }
  if (!Number.isInteger(maxDeletes) || maxDeletes < 1) {
    throw new Error('max deletes must be a positive integer');
  }
  const name = compilePattern(pattern, { relaxed: overrideGuards });
  const mail = mailPattern ? compilePattern(mailPattern, { relaxed: true }) : null;
  if (overrideGuards && name.prefix.length < 3 && !(mail && mail.prefix.length >= 3)) {
    throw new Error('with --override-guards, --pattern or --mail-pattern must start with at least 3 literal characters');
  }
  return {
    pattern,
    prefix: name.prefix,
    matcher: name.matcher,
    mailPattern,
    mailPrefix: mail?.prefix ?? '',
    mailMatcher: mail?.matcher ?? null,
    minAgeHours,
    maxDeletes,
    dryRun,
    overrideGuards,
  };
}

// Server-side narrowing: only the literal leading parts of the patterns can be pushed to IDM.
export function buildQueryFilter(options) {
  const terms = [];
  if (options.prefix) {
    terms.push(`userName sw "${options.prefix}"`);
  }
  if (options.mailMatcher) {
    if (!options.mailPattern.includes('*')) {
      terms.push(`mail eq "${options.mailPattern}"`);
    } else if (options.mailPrefix) {
      terms.push(`mail sw "${options.mailPrefix}"`);
    }
  }
  return terms.join(' and ');
}

// Options for `cleanup-run`: same engine as the sweep, selected by run id instead of by age.
export function resolveCleanupOptions({ env = process.env, argv = [] } = {}) {
  const { values } = parseArgs({
    args: argv,
    options: {
      'run-id': { type: 'string' },
      sdk: { type: 'string' },
      suite: { type: 'string' },
      'dry-run': { type: 'boolean' },
    },
    strict: true,
  });
  const runId = values['run-id'] ?? env.GITHUB_RUN_ID ?? '';
  if (!/^\d+$/.test(runId)) {
    // `local` is shared by every developer machine: it must never be cleaned up here.
    throw new Error('a numeric run id is required (GITHUB_RUN_ID or --run-id); the shared `local` tag is never cleaned up');
  }
  const sdk = values.sdk ?? (env.E2E_SDK || 'android');
  if (!SDKS.includes(sdk)) {
    throw new Error(`sdk must be one of ${SDKS.join(', ')} (got "${sdk}")`);
  }
  const suite = values.suite ?? '';
  if (suite && !/^[a-z0-9]+$/.test(suite)) {
    throw new Error(`invalid suite "${suite}"`);
  }
  const pattern = `e2e-${sdk}-${suite ? `${suite}-` : ''}*`;
  return {
    pattern,
    ...compilePattern(pattern),
    mailPattern: '',
    mailPrefix: '',
    mailMatcher: null,
    minAgeHours: 0,
    maxDeletes: DEFAULT_MAX_DELETES,
    dryRun: values['dry-run'] ?? env.E2E_SWEEP_DRY_RUN === 'true',
    overrideGuards: false,
    runId,
  };
}

// Why a user is NOT swept (or null when it is a candidate). Order matters: cheapest first.
export function rejectionReason(user, options, nowMs) {
  const name = String(user.userName ?? '');
  if (options.overrideGuards) {
    // One-time cleanup: only the explicit patterns decide (no convention / mail domain / age).
    if (PROTECTED_USER_NAMES.includes(name.toLowerCase())) {
      return 'protected';
    }
    if (!options.matcher.test(name)) {
      return 'outside-pattern';
    }
    if (options.mailMatcher && !options.mailMatcher.test(String(user.mail ?? ''))) {
      return 'wrong-mail';
    }
    return null;
  }
  if (!options.matcher.test(name)) {
    return 'outside-pattern';
  }
  const parsed = parseUserName(name);
  if (!parsed) {
    return 'not-convention'; // matches the pattern but is not a well-formed disposable name
  }
  if (!String(user.mail ?? '').toLowerCase().endsWith(`@${DISPOSABLE_MAIL_DOMAIN}`)) {
    return 'wrong-mail';
  }
  if (options.runId) {
    // Run cleanup: the run is over, so age is irrelevant; only its own users qualify.
    return parsed.tag.split('-')[0] === options.runId ? null : 'other-run';
  }
  if (!(parsed.createdAtMs <= nowMs - options.minAgeHours * 3_600_000)) {
    return 'too-fresh'; // also catches timestamps in the future
  }
  return null;
}

// ---------------------------------------------------------------------------
// IDM access
// ---------------------------------------------------------------------------

function log(message) {
  console.error(`[tenant-user] ${message}`);
}

function fail(message) {
  console.error(`[tenant-user] ERROR: ${message}`);
  process.exit(1);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// Mint a token with ONLY the IDM scope (least privilege for user management).
async function mintToken(host) {
  const script = fileURLToPath(new URL('./mint-admin-token.mjs', import.meta.url));
  try {
    const { stdout } = await execFileAsync(process.execPath, [script], {
      env: { ...process.env, AIC_HOST: host, SVCACCT_SCOPE: 'fr:idm:*' },
      maxBuffer: 1 << 20,
    });
    return stdout.trim();
  } catch (error) {
    // One meaningful line (not a stack trace). Node's key errors quote the message
    // with ANSI styling; strip quotes and color codes first.
    const lines = String(error.stderr || error.message)
      .trim()
      // eslint-disable-next-line no-control-regex
      .replace(/\x1b\[[0-9;]*m/g, '')
      .replace(/^['"`]+|['"`]+$/g, '')
      .split('\n');
    const line = lines.find((l) => /Error|failed|Missing|invalid/i.test(l)) ?? lines.at(-1) ?? 'unknown error';
    throw new Error(`token exchange failed: ${line.trim().slice(0, 300)}`);
  }
}

// Lazily minted token that can be re-minted when it expires mid-run (a tenant-wide sweep can
// outlive one token). `refresh(stale)` is single-flight and a no-op if someone already renewed.
export function createSession(mint) {
  let token = null;
  let inflight = null;
  return {
    async token() {
      token ??= await mint();
      return token;
    },
    async refresh(stale) {
      if (token !== stale) {
        return token;
      }
      inflight ??= mint()
        .then((fresh) => {
          token = fresh;
          return fresh;
        })
        .finally(() => {
          inflight = null;
        });
      return inflight;
    },
  };
}

async function request(ctx, token, path, init) {
  const response = await fetch(`${ctx.base}${path}`, {
    ...init,
    headers: {
      Authorization: `Bearer ${token}`,
      'Accept-API-Version': 'resource=1.0',
      'Content-Type': 'application/json',
      ...(init.headers ?? {}),
    },
    signal: AbortSignal.timeout(30_000),
  });
  const text = await response.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    // non-JSON body: keep the raw text for the error message
  }
  return { status: response.status, json, text };
}

async function idm(ctx, path, init = {}) {
  let token = await ctx.session.token();
  let res = await request(ctx, token, path, init);
  if (res.status === 401) {
    token = await ctx.session.refresh(token);
    res = await request(ctx, token, path, init);
  }
  return res;
}

function describe(res) {
  return (res.json?.message || res.text || '(empty body)').toString().slice(0, 200);
}

// 24 chars with every character class, from a set that is safe in headers and shells.
function randomPassword() {
  const sets = ['ABCDEFGHJKLMNPQRSTUVWXYZ', 'abcdefghijkmnopqrstuvwxyz', '23456789', '#%+-_='];
  const all = sets.join('');
  const chars = sets.map((set) => set[randomInt(set.length)]);
  while (chars.length < 24) {
    chars.push(all[randomInt(all.length)]);
  }
  for (let i = chars.length - 1; i > 0; i -= 1) {
    const j = randomInt(i + 1);
    [chars[i], chars[j]] = [chars[j], chars[i]];
  }
  return chars.join('');
}

const PAGE_SIZE = 1000;

// All users matching an IDM query filter, following the paged-results cookie. Everything is
// collected BEFORE anything is deleted, so deletions cannot shift the pages being read.
async function queryAll(ctx, queryFilter, fields) {
  const users = [];
  let cookie = null;
  do {
    const params = new URLSearchParams({ _queryFilter: queryFilter, _fields: fields, _pageSize: String(PAGE_SIZE) });
    if (cookie) {
      params.set('_pagedResultsCookie', cookie);
    }
    const res = await idm(ctx, `?${params}`);
    if (res.status !== 200) {
      throw new Error(`user query returned HTTP ${res.status} (${describe(res)})`);
    }
    users.push(...(res.json?.result ?? []));
    cookie = res.json?.pagedResultsCookie || null;
  } while (cookie);
  return users;
}

// DELETE by managed-object _id. 200/204/404 = gone. Retries only transient failures
// (429, 5xx, transport errors); a 4xx such as 403 will not get better by waiting.
export async function deleteById(ctx, userId, { attempts = 3, retryDelayMs = 2_000 } = {}) {
  if (!/^[A-Za-z0-9_-]+$/.test(String(userId))) {
    return { ok: false, detail: 'refusing to delete: suspicious _id' };
  }
  let detail = '';
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    let transient = true;
    try {
      const res = await idm(ctx, `/${userId}`, { method: 'DELETE', headers: { 'If-Match': '*' } });
      if (res.status === 200 || res.status === 204 || res.status === 404) {
        return { ok: true, detail: `HTTP ${res.status}` };
      }
      detail = `HTTP ${res.status} (${describe(res)})`;
      transient = res.status === 429 || res.status >= 500;
    } catch (error) {
      detail = String(error?.message ?? error).slice(0, 200);
    }
    if (!transient) {
      break;
    }
    if (attempt < attempts) {
      await sleep(retryDelayMs);
    }
  }
  return { ok: false, detail };
}

async function runPool(items, concurrency, worker) {
  let next = 0;
  await Promise.all(
    Array.from({ length: Math.min(concurrency, items.length) }, async () => {
      while (next < items.length) {
        const item = items[next];
        next += 1;
        await worker(item);
      }
    }),
  );
}

// ---------------------------------------------------------------------------
// Sweep
// ---------------------------------------------------------------------------

const DELETE_CONCURRENCY = 8;
// A systemic problem (missing scope, tenant outage) would otherwise burn through the whole
// backlog failing one by one; stop after this many failures.
const MAX_FAILURES = 25;

// Delete well-formed, aged, disposable users matching the options. Returns the stats.
export async function sweep(ctx, options, { nowMs = Date.now(), retryDelayMs } = {}) {
  const stats = {
    scanned: 0,
    'outside-pattern': 0,
    'not-convention': 0,
    'wrong-mail': 0,
    'too-fresh': 0,
    'other-run': 0,
    protected: 0,
    candidates: 0,
    deferred: 0,
    deleted: 0,
    failed: 0,
    aborted: false,
    dryRun: options.dryRun,
  };

  // _id must be requested explicitly: with _fields set, the response contains
  // ONLY the listed fields, and the DELETE below needs user._id.
  if (options.overrideGuards) {
    log(`WARNING: guards overridden (pattern=${options.pattern} mail-pattern=${options.mailPattern || '(any)'}): only the patterns decide`);
  }
  const users = await queryAll(ctx, buildQueryFilter(options), 'userName,mail,_id');
  const candidates = [];
  for (const user of users) {
    stats.scanned += 1;
    const reason = rejectionReason(user, options, nowMs);
    if (reason) {
      stats[reason] += 1;
    } else {
      // Overridden users need not follow the convention, so there may be no embedded time.
      candidates.push({ id: user._id, name: user.userName, mail: user.mail, createdAtMs: parseUserName(user.userName)?.createdAtMs ?? 0 });
    }
  }
  candidates.sort((a, b) => a.createdAtMs - b.createdAtMs); // oldest first
  stats.candidates = candidates.length;
  if (candidates.length > options.maxDeletes) {
    stats.deferred = candidates.length - options.maxDeletes;
    candidates.length = options.maxDeletes;
    log(`${stats.deferred} more candidate(s) exceed the cap of ${options.maxDeletes}; they are left for the next sweep`);
  }

  if (options.dryRun) {
    // List EVERY user the live run would delete (the list is already capped by maxDeletes):
    // with the guards overridden, this list is the only review the operator gets, so it must
    // not be a sample. Each line starts with the log prefix, so a user name or mail can never
    // be read as a workflow command.
    console.error(`::group::[dry-run] ${candidates.length} user(s) would be deleted`);
    candidates.forEach((c) => log(`[dry-run] would delete ${c.name} <${c.mail ?? ''}>`));
    console.error('::endgroup::');
    return stats;
  }

  await runPool(candidates, DELETE_CONCURRENCY, async (candidate) => {
    if (stats.failed >= MAX_FAILURES) {
      stats.aborted = true;
      return;
    }
    const result = await deleteById(ctx, candidate.id, { retryDelayMs });
    if (result.ok) {
      stats.deleted += 1;
    } else {
      stats.failed += 1;
      log(`could not delete ${candidate.name}: ${result.detail}`);
    }
  });
  if (stats.aborted) {
    log(`aborted after ${MAX_FAILURES} failed deletions; check the service account scope / tenant health`);
  }
  return stats;
}

function reportSweep(stats, options) {
  const lines = [
    ...(options.overrideGuards ? [`GUARDS OVERRIDDEN (one-time cleanup): mail-pattern=${options.mailPattern || '(any)'}`] : []),
    ...(options.runId ? [`run cleanup: run-id=${options.runId} (every attempt)`] : []),
    `pattern=${options.pattern} min-age=${options.overrideGuards || options.runId ? 'not applied' : `${options.minAgeHours}h`} max-deletes=${options.maxDeletes}${stats.dryRun ? ' (DRY RUN)' : ''}`,
    `scanned=${stats.scanned} candidates=${stats.candidates} ${stats.dryRun ? 'would-delete' : 'deleted'}=${stats.dryRun ? stats.candidates - stats.deferred : stats.deleted} failed=${stats.failed} deferred=${stats.deferred}`,
    `skipped: outside-pattern=${stats['outside-pattern']} not-convention=${stats['not-convention']} wrong-mail=${stats['wrong-mail']} too-fresh=${stats['too-fresh']} other-run=${stats['other-run']} protected=${stats.protected}`,
  ];
  lines.forEach((line) => log(line));
  if (process.env.GITHUB_STEP_SUMMARY) {
    appendFileSync(process.env.GITHUB_STEP_SUMMARY, `### ${options.runId ? 'E2E run user cleanup' : 'Tenant e2e user sweep'}\n\n${lines.map((l) => `- \`${l}\``).join('\n')}\n`);
  }
}

// ---------------------------------------------------------------------------
// create / delete
// ---------------------------------------------------------------------------

async function createUser(ctx, env = process.env) {
  const sdk = env.E2E_SDK || 'android';
  const suite = env.E2E_SUITE || 'push';
  if (!SDKS.includes(sdk)) {
    throw new Error(`E2E_SDK must be one of ${SDKS.join(', ')} (got "${sdk}")`);
  }
  const userName = buildUserName({
    sdk,
    suite,
    tag: runTag(env),
    epochMillis: Date.now(),
    random: randomBytes(6).toString('hex'),
  });
  const password = randomPassword();
  const body = JSON.stringify({
    userName,
    givenName: 'E2E',
    sn: suite,
    mail: `${userName}@${DISPOSABLE_MAIL_DOMAIN}`,
    password,
    description: 'Disposable e2e test user - deleted automatically at the end of the run',
  });

  // POST /create can fail AMBIGUOUSLY: a lost response (timeout, gateway 5xx
  // after the save) leaves the user committed server-side with no _id returned.
  // Before retrying (which would create a duplicate) or failing (which leaks
  // the committed user), query by the attempt-unique userName and adopt the
  // committed record if it exists.
  async function findCommittedUser() {
    const q = new URLSearchParams({ _queryFilter: `userName eq "${userName}"`, _fields: 'userName,_id' });
    const res = await idm(ctx, `?${q}`);
    if (res.status === 200) {
      const hit = (res.json?.result ?? []).find((u) => u.userName === userName);
      if (hit?._id) {
        log(`create response was lost but the user WAS committed; adopting ${userName} (${hit._id})`);
        return hit._id;
      }
    }
    return null;
  }

  let res;
  try {
    res = await idm(ctx, '?_action=create', { method: 'POST', body });
    if (res.status >= 500) {
      log(`create returned HTTP ${res.status}; reconciling, then retrying once`);
      const committedId = await findCommittedUser();
      if (committedId) {
        return { userName, password, userId: committedId };
      }
      await sleep(2_000);
      res = await idm(ctx, '?_action=create', { method: 'POST', body });
    }
  } catch (error) {
    // Transport-level failure (timeout/abort): the save MAY have committed.
    log(`create request failed at transport level (${error.message}); reconciling`);
    const committedId = await findCommittedUser();
    if (committedId) {
      return { userName, password, userId: committedId };
    }
    throw new Error(`create failed: ${error.message} (no committed user found)`);
  }
  if ((res.status !== 201 && res.status !== 200) || !res.json?._id) {
    throw new Error(`create failed: HTTP ${res.status} (${describe(res)})`);
  }
  return { userName, password, userId: res.json._id };
}

function publish({ userName, password, userId }) {
  if (process.env.GITHUB_ENV) {
    console.log(`::add-mask::${password}`); // before the value is written anywhere
    appendFileSync(
      process.env.GITHUB_ENV,
      `PUSH_E2E_RUN_USER=${userName}\nPUSH_E2E_RUN_PASSWORD=${password}\nPUSH_E2E_RUN_USER_ID=${userId}\n`,
    );
    if (process.env.GITHUB_OUTPUT) {
      appendFileSync(process.env.GITHUB_OUTPUT, `user_id=${userId}\n`);
    }
  } else {
    console.log(`export PUSH_E2E_RUN_USER='${userName}'`);
    console.log(`export PUSH_E2E_RUN_PASSWORD='${password}'`);
    console.log(`export PUSH_E2E_RUN_USER_ID='${userId}'`);
  }
  log(`created test user ${userName} (${userId})`);
}

async function deleteUser(ctx, userId) {
  const result = await deleteById(ctx, userId);
  if (result.ok) {
    log(`deleted test user ${userId} (${result.detail})`);
    return true;
  }
  console.error(`::warning::could not delete test user ${userId}: ${result.detail}; the next sweep will remove it`);
  return false;
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------

function makeContext() {
  const host = process.env.AIC_HOST || process.env.PUSH_E2E_HOST;
  const realm = process.env.AIC_REALM || process.env.PUSH_E2E_REALM || 'alpha';
  if (!host || !/^[A-Za-z0-9.-]+$/.test(host)) {
    throw new Error('AIC_HOST (or PUSH_E2E_HOST) is not set or is not a plain host name');
  }
  if (!/^[A-Za-z0-9_-]+$/.test(realm)) {
    throw new Error(`invalid realm "${realm}"`);
  }
  return { base: `https://${host}/openidm/managed/${realm}_user`, session: createSession(() => mintToken(host)) };
}

async function main() {
  const command = process.argv[2];
  if (!['create', 'delete', 'sweep', 'cleanup-run'].includes(command)) {
    fail('usage: tenant-user.mjs create|delete|sweep|cleanup-run');
  }
  const hasCredentials = Boolean(process.env.SVCACCT_ID && process.env.SVCACCT_JWK);

  // Teardown FIRST, before strict validation: `delete` must never fail the job -
  // not even for missing configuration. With no user ID there is nothing to do;
  // with an ID but no credentials we warn and let the next sweep handle it.
  if (command === 'delete') {
    const userId = process.env.PUSH_E2E_RUN_USER_ID;
    if (!userId) {
      log('no PUSH_E2E_RUN_USER_ID: nothing to delete');
      return;
    }
    try {
      if (!hasCredentials) {
        throw new Error('missing service-account credentials');
      }
      await deleteUser(makeContext(), userId);
    } catch (error) {
      console.error(`::warning::cannot delete test user ${userId} (${error.message}); the next sweep will remove it`);
    }
    return;
  }

  // Same contract as `delete`: cleanup is housekeeping and must never replace the result of
  // the run it cleans up after. Anything that goes wrong becomes a warning.
  if (command === 'cleanup-run') {
    try {
      const options = resolveCleanupOptions({ argv: process.argv.slice(3) });
      if (!hasCredentials) {
        throw new Error('missing service-account credentials');
      }
      const stats = await sweep(makeContext(), options);
      reportSweep(stats, options);
      if (stats.failed > 0) {
        console.error(`::warning::${stats.failed} test user(s) of run ${options.runId} could not be deleted; the scheduled sweep will remove them`);
      }
    } catch (error) {
      console.error(`::warning::run cleanup skipped (${error.message}); the scheduled sweep will remove leftover users`);
    }
    return;
  }

  // create/sweep: strict validation is correct here.
  if (!hasCredentials) {
    fail('SVCACCT_ID and SVCACCT_JWK are required');
  }

  try {
    const ctx = makeContext();

    if (command === 'sweep') {
      const options = resolveSweepOptions({ argv: process.argv.slice(3) });
      const stats = await sweep(ctx, options);
      reportSweep(stats, options);
      if (stats.failed > 0) {
        process.exitCode = 1; // surface partial failures in the scheduled job
      }
      return;
    }

    // Pre-create sweep is BEST-EFFORT on the create path: a transient failure must not
    // abort provisioning, and it is capped so a big backlog never slows a PR run (the
    // scheduled sweep does the heavy lifting). Stale users are >= 6h old.
    try {
      const options = resolveSweepOptions({ env: {}, argv: ['--max-deletes', '200'] });
      const stats = await sweep(ctx, options);
      log(`pre-create sweep: ${stats.deleted} stale user(s) removed, ${stats.failed} failed`);
    } catch (error) {
      console.error(`::warning::pre-create sweep failed (continuing with user creation): ${error.message}`);
    }

    // publish() failure = the workflow never learns the user_id and the always()
    // teardown skips - the fresh user would leak until the next sweep. Delete it
    // here instead, then surface the original publication error.
    const user = await createUser(ctx);
    try {
      publish(user);
    } catch (publishError) {
      console.error(`::warning::publish failed; deleting the just-created user ${user.userId}`);
      try {
        await deleteUser(ctx, user.userId);
      } catch (deleteError) {
        console.error(`::warning::cleanup delete also failed (${deleteError.message}); the next sweep will remove ${user.userName}`);
      }
      throw publishError;
    }
  } catch (error) {
    fail(error.message);
  }
}

// Only run as a CLI; importing the module (unit tests) has no side effects.
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  await main();
}
