/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

// Unit tests for tenant-user.mjs - the code that DELETES users on the shared tenant, so the
// selection gates are tested hard, and the sweep runs against a fake IDM over real HTTP.
//   node --test .github/scripts/tenant-user.test.mjs

import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { afterEach, beforeEach, describe, mock, test } from 'node:test';

import {
  buildQueryFilter,
  buildUserName,
  compilePattern,
  createSession,
  deleteById,
  parseUserName,
  rejectionReason,
  resolveCleanupOptions,
  resolveSweepOptions,
  runTag,
  sweep,
} from './tenant-user.mjs';

const HOUR = 3_600_000;
const NOW = 1_800_000_000_000; // fixed "now" (13 digits)
const name = (overrides = {}) =>
  buildUserName({ sdk: 'android', suite: 'journey', tag: '123-1', epochMillis: NOW - 10 * HOUR, random: 'abcdef012345', ...overrides });
const options = (argv = []) => resolveSweepOptions({ env: {}, argv });

describe('naming convention', () => {
  test('builds and parses a universal name', () => {
    const userName = name();
    assert.equal(userName, 'e2e-android-journey-123-1-1799964000000-abcdef012345');
    assert.deepEqual(parseUserName(userName), {
      format: 'universal',
      sdk: 'android',
      suite: 'journey',
      tag: '123-1',
      createdAtMs: NOW - 10 * HOUR,
    });
  });

  test('local run tag', () => {
    assert.equal(parseUserName(name({ tag: 'local' })).tag, 'local');
  });

  test('refuses to build names that violate the grammar', () => {
    assert.throws(() => name({ sdk: 'macos' }));
    assert.throws(() => name({ suite: 'my-suite' })); // a hyphen would make the grammar ambiguous
    assert.throws(() => name({ suite: 'Journey' }));
    assert.throws(() => name({ epochMillis: 1_700_000_000 })); // seconds, not millis
    assert.throws(() => name({ random: 'x' })); // too short to be collision-proof
    assert.throws(() => name({ tag: 'abc' }));
  });

  test('recognises the legacy push POC grammar (seconds)', () => {
    const parsed = parseUserName('push-e2e-123-1-1799964000');
    assert.equal(parsed.format, 'legacy-push');
    assert.equal(parsed.createdAtMs, 1_799_964_000_000);
    assert.equal(parseUserName('push-e2e-local-1799964000').tag, 'local');
  });

  test('rejects everything else', () => {
    for (const bad of [
      'user1799964000000', // legacy journey test user
      'sdkuser',
      'e2e-',
      'e2e-android-journey-123-1-1799964000000', // no random suffix
      'e2e-android-journey-123-1-1799964000-abcdef012345', // seconds
      'E2E-android-journey-123-1-1799964000000-abcdef012345',
      'e2e-android-journey-123-1-1799964000000-abcdef012345-extra',
      'x-e2e-android-journey-123-1-1799964000000-abcdef012345',
      '',
      null,
    ]) {
      assert.equal(parseUserName(bad), null, String(bad));
    }
  });

  test('runTag', () => {
    assert.equal(runTag({}), 'local');
    assert.equal(runTag({ GITHUB_RUN_ID: 'abc' }), 'local');
    assert.equal(runTag({ GITHUB_RUN_ID: '42' }), '42-1');
    assert.equal(runTag({ GITHUB_RUN_ID: '42', GITHUB_RUN_ATTEMPT: '3' }), '42-3');
    assert.equal(runTag({ GITHUB_RUN_ID: '42', GITHUB_RUN_ATTEMPT: 'x' }), '42-1');
  });
});

describe('pattern and options', () => {
  test('compilePattern', () => {
    const { prefix, matcher } = compilePattern('e2e-android-*');
    assert.equal(prefix, 'e2e-android-');
    assert.ok(matcher.test('e2e-android-journey-1'));
    assert.ok(!matcher.test('e2e-ios-journey-1'));
    assert.ok(compilePattern('e2e-*-journey-*').matcher.test('e2e-js-journey-1'));
  });

  test('compilePattern rejects over-broad or unsafe patterns', () => {
    for (const bad of ['*', 'e2*', '*e2e-*', 'E2E-*', 'e2e-"*', 'e2e-*)', 'e2e- *', '']) {
      assert.throws(() => compilePattern(bad), undefined, JSON.stringify(bad));
    }
  });

  test('defaults', () => {
    const o = options();
    assert.equal(o.pattern, 'e2e-*');
    assert.equal(o.minAgeHours, 6);
    assert.equal(o.maxDeletes, 10_000);
    assert.equal(o.dryRun, false);
  });

  test('empty env values (unset workflow inputs) fall back to defaults', () => {
    const o = resolveSweepOptions({ env: { E2E_SWEEP_PATTERN: '', E2E_SWEEP_MIN_AGE_HOURS: '', E2E_SWEEP_MAX_DELETES: '' }, argv: [] });
    assert.equal(o.pattern, 'e2e-*');
    assert.equal(o.minAgeHours, 6);
  });

  test('env and flags; flags win', () => {
    const env = { E2E_SWEEP_PATTERN: 'e2e-ios-*', E2E_SWEEP_DRY_RUN: 'true', E2E_SWEEP_MIN_AGE_HOURS: '12' };
    assert.deepEqual(
      [resolveSweepOptions({ env, argv: [] }).pattern, resolveSweepOptions({ env, argv: [] }).dryRun, resolveSweepOptions({ env, argv: [] }).minAgeHours],
      ['e2e-ios-*', true, 12],
    );
    assert.equal(resolveSweepOptions({ env, argv: ['--pattern', 'e2e-js-*'] }).pattern, 'e2e-js-*');
  });

  test('the age floor cannot be lowered below 1 hour', () => {
    assert.throws(() => options(['--min-age-hours', '0']));
    assert.throws(() => options(['--min-age-hours', '-5']));
    assert.throws(() => options(['--min-age-hours', 'abc']));
    assert.equal(options(['--min-age-hours', '1']).minAgeHours, 1);
  });

  test('max deletes must be a positive integer', () => {
    assert.throws(() => options(['--max-deletes', '0']));
    assert.throws(() => options(['--max-deletes', '1.5']));
  });

  test('unknown flags are rejected', () => {
    assert.throws(() => options(['--force']));
  });
});

describe('rejectionReason (the safety gates)', () => {
  const ok = () => ({ userName: name(), mail: `${name()}@example.invalid` });

  test('a well-formed, aged, disposable user is a candidate', () => {
    assert.equal(rejectionReason(ok(), options(), NOW), null);
  });

  test('outside the pattern', () => {
    assert.equal(rejectionReason(ok(), options(['--pattern', 'e2e-ios-*']), NOW), 'outside-pattern');
  });

  test('matches the pattern but not the convention', () => {
    const user = { userName: 'e2e-sdkuser', mail: 'x@example.invalid' };
    assert.equal(rejectionReason(user, options(), NOW), 'not-convention');
  });

  test('wrong or missing mail domain', () => {
    assert.equal(rejectionReason({ ...ok(), mail: 'a@example.com' }, options(), NOW), 'wrong-mail');
    assert.equal(rejectionReason({ ...ok(), mail: 'a@example.invalid.evil.com' }, options(), NOW), 'wrong-mail');
    assert.equal(rejectionReason({ userName: name() }, options(), NOW), 'wrong-mail');
  });

  test('too fresh, including the exact boundary and the future', () => {
    const at = (ageMs) => {
      const userName = name({ epochMillis: NOW - ageMs });
      return rejectionReason({ userName, mail: `${userName}@example.invalid` }, options(), NOW);
    };
    assert.equal(at(5 * HOUR), 'too-fresh');
    assert.equal(at(6 * HOUR - 1), 'too-fresh');
    assert.equal(at(6 * HOUR), null);
    assert.equal(at(-HOUR), 'too-fresh'); // timestamp in the future
  });

  test('pattern can narrow but never widen beyond the convention', () => {
    // `e2e-*` matches the legacy-looking, non-conforming name textually, yet it is not swept.
    assert.equal(rejectionReason({ userName: 'e2e-anything', mail: 'a@example.invalid' }, options(), NOW), 'not-convention');
  });

  test('legacy push users are swept only when the pattern asks for them', () => {
    const legacy = { userName: `push-e2e-1-1-${(NOW - 10 * HOUR) / 1000}`, mail: 'a@example.invalid' };
    assert.equal(rejectionReason(legacy, options(), NOW), 'outside-pattern');
    assert.equal(rejectionReason(legacy, options(['--pattern', 'push-e2e-*']), NOW), null);
  });
});

describe('run cleanup (Layer 1)', () => {
  const cleanup = (argv = [], env = { GITHUB_RUN_ID: '123' }) => resolveCleanupOptions({ env, argv });
  const user = (overrides = {}) => {
    const userName = name({ epochMillis: NOW - 1000, ...overrides }); // seconds old: age must not matter
    return { userName, mail: `${userName}@example.invalid` };
  };

  test('defaults to this run and the android sdk', () => {
    const o = cleanup();
    assert.equal(o.runId, '123');
    assert.equal(o.pattern, 'e2e-android-*');
    assert.equal(o.dryRun, false);
    assert.equal(buildQueryFilter(o), 'userName sw "e2e-android-"');
  });

  test('suite and sdk narrow the query', () => {
    assert.equal(buildQueryFilter(cleanup(['--suite', 'journey'])), 'userName sw "e2e-android-journey-"');
    assert.equal(buildQueryFilter(cleanup(['--sdk', 'ios'])), 'userName sw "e2e-ios-"');
    assert.throws(() => cleanup(['--sdk', 'macos']), /sdk must be one of/);
    assert.throws(() => cleanup(['--suite', 'my-suite']), /invalid suite/);
  });

  test('refuses to run without a numeric run id (never the shared local tag)', () => {
    assert.throws(() => cleanup([], {}), /numeric run id/);
    assert.throws(() => cleanup([], { GITHUB_RUN_ID: 'local' }), /numeric run id/);
    assert.throws(() => cleanup(['--run-id', 'local'], {}), /numeric run id/);
    assert.throws(() => cleanup(['--run-id', '12x'], {}), /numeric run id/);
    assert.equal(cleanup(['--run-id', '999'], {}).runId, '999');
  });

  test('selects this run, any attempt, any age', () => {
    const o = cleanup();
    assert.equal(rejectionReason(user({ tag: '123-1' }), o, NOW), null);
    assert.equal(rejectionReason(user({ tag: '123-2' }), o, NOW), null); // a rerun's earlier attempt
  });

  test('leaves other runs, local runs and other sdks alone', () => {
    const o = cleanup();
    assert.equal(rejectionReason(user({ tag: '1234-1' }), o, NOW), 'other-run'); // prefix of the id is not a match
    assert.equal(rejectionReason(user({ tag: '12-1' }), o, NOW), 'other-run');
    assert.equal(rejectionReason(user({ tag: 'local' }), o, NOW), 'other-run');
    assert.equal(rejectionReason(user({ sdk: 'ios', tag: '123-1' }), o, NOW), 'outside-pattern');
  });

  test('keeps the convention and mail guards', () => {
    const o = cleanup();
    assert.equal(rejectionReason({ userName: 'e2e-android-sdkuser', mail: 'x@example.invalid' }, o, NOW), 'not-convention');
    assert.equal(rejectionReason({ ...user({ tag: '123-1' }), mail: 'a@example.com' }, o, NOW), 'wrong-mail');
    assert.equal(rejectionReason({ userName: 'sdkuser', mail: 'sdkuser@example.com' }, o, NOW), 'outside-pattern');
  });
});

describe('guard override (one-time cleanups)', () => {
  const override = (argv = []) => options(['--override-guards', ...argv]);

  test('relaxed patterns allow legacy name characters, strict ones still do not', () => {
    assert.ok(compilePattern('testuser+*', { relaxed: true }).matcher.test('testuser+1460752554-1129086740-4071368648'));
    assert.ok(compilePattern('*', { relaxed: true }).matcher.test('8fbfbd66-93e4-4111-bf8e-2a3df63312cf'));
    assert.ok(compilePattern('Test@Auto.com', { relaxed: true }).matcher.test('test@auto.com')); // case-insensitive
    assert.ok(!compilePattern('a.b-*', { relaxed: true }).matcher.test('axb-1')); // "." is literal, not a regex dot
    assert.throws(() => compilePattern('testuser+*'), /invalid pattern/);
    for (const bad of ['a"b*', 'a b*', 'a)*', "a'*", 'a/b*']) {
      assert.throws(() => compilePattern(bad, { relaxed: true }), /invalid pattern/, bad);
    }
  });

  test('is off by default', () => {
    assert.equal(options().overrideGuards, false);
    assert.equal(resolveSweepOptions({ env: { E2E_SWEEP_OVERRIDE_GUARDS: 'false' }, argv: [] }).overrideGuards, false);
  });

  test('is refused on scheduled runs, whatever asks for it', () => {
    const env = { GITHUB_EVENT_NAME: 'schedule' };
    assert.throws(() => resolveSweepOptions({ env: { ...env, E2E_SWEEP_OVERRIDE_GUARDS: 'true' }, argv: [] }), /refused on scheduled runs/);
    assert.throws(() => resolveSweepOptions({ env, argv: ['--override-guards'] }), /refused on scheduled runs/);
    // ...but a scheduled run without it is unaffected, and a manual run may use it.
    assert.equal(resolveSweepOptions({ env, argv: [] }).overrideGuards, false);
    assert.equal(resolveSweepOptions({ env: { GITHUB_EVENT_NAME: 'workflow_dispatch' }, argv: ['--override-guards'] }).overrideGuards, true);
  });

  test('a mail pattern needs the override', () => {
    assert.throws(() => options(['--mail-pattern', 'test@auto.com']), /only applies together with --override-guards/);
  });

  test('it needs a selective pattern', () => {
    assert.throws(() => override(['--pattern', '*']), /3 literal characters/);
    assert.throws(() => override(['--pattern', '*', '--mail-pattern', '*@auto.com']), /3 literal characters/);
    assert.doesNotThrow(() => override(['--pattern', '*', '--mail-pattern', 'test@auto.com']));
    assert.doesNotThrow(() => override(['--pattern', 'user*']));
  });

  test('server-side filter uses the literal leading parts only', () => {
    assert.equal(buildQueryFilter(options()), 'userName sw "e2e-"');
    assert.equal(buildQueryFilter(override(['--pattern', 'user*'])), 'userName sw "user"');
    assert.equal(buildQueryFilter(override(['--pattern', '*', '--mail-pattern', 'test@auto.com'])), 'mail eq "test@auto.com"');
    assert.equal(
      buildQueryFilter(override(['--pattern', 'testuser+*', '--mail-pattern', 'testuser+*@example.com'])),
      'userName sw "testuser+" and mail sw "testuser+"',
    );
  });

  test('matches the legacy shapes the guards would reject', () => {
    const legacyJourney = { userName: 'user1794969393581', mail: 'user1794969393581@example.com' };
    const plus = { userName: 'testuser+1460752554-1129086740-4071368648', mail: 'testuser+1460752554-1129086740-4071368648@example.com' };
    const uuid = { userName: '8fbfbd66-93e4-4111-bf8e-2a3df63312cf', mail: 'test@auto.com' };

    assert.equal(rejectionReason(legacyJourney, options(['--pattern', 'user*']), NOW), 'not-convention'); // guards on
    assert.equal(rejectionReason(legacyJourney, override(['--pattern', 'user*']), NOW), null);
    assert.equal(rejectionReason(plus, override(['--pattern', 'testuser+*']), NOW), null);
    assert.equal(rejectionReason(uuid, override(['--pattern', '*', '--mail-pattern', 'test@auto.com']), NOW), null);
    assert.equal(rejectionReason(uuid, override(['--pattern', '*', '--mail-pattern', 'TEST@auto.com']), NOW), null);
  });

  test('the patterns still decide: other users are untouched', () => {
    const opts = override(['--pattern', '*', '--mail-pattern', 'test@auto.com']);
    assert.equal(rejectionReason({ userName: 'someone', mail: 'real@auto.com' }, opts, NOW), 'wrong-mail');
    assert.equal(rejectionReason({ userName: 'someone' }, opts, NOW), 'wrong-mail');
    assert.equal(rejectionReason({ userName: 'x1', mail: 'a@example.com' }, override(['--pattern', 'user*']), NOW), 'outside-pattern');
  });

  test('the age guard is off (brand-new users match too)', () => {
    const userName = name({ epochMillis: NOW - 1000 });
    assert.equal(rejectionReason({ userName, mail: 'a@example.com' }, override(['--pattern', 'e2e-*']), NOW), null);
    assert.equal(rejectionReason({ userName, mail: 'a@example.com' }, options(), NOW), 'wrong-mail');
  });

  test('the shared static user is protected even with the guards overridden', () => {
    const sdkuser = { userName: 'sdkuser', mail: 'sdkuser@example.com' };
    assert.equal(rejectionReason(sdkuser, override(['--pattern', 'sdk*']), NOW), 'protected');
    assert.equal(rejectionReason({ ...sdkuser, userName: 'SDKUser' }, override(['--pattern', '*', '--mail-pattern', 'sdkuser@*']), NOW), 'protected');
  });
});

// ---------------------------------------------------------------------------
// sweep against a fake IDM over HTTP
// ---------------------------------------------------------------------------

describe('sweep against a fake IDM', () => {
  let server;
  let ctx;
  let store; // _id -> { _id, userName, mail }
  let deleted;
  let seenQueries;
  let validTokens;
  let deleteStatus;

  const addUser = (id, userName, mail = `${userName}@example.invalid`) => store.set(id, { _id: id, userName, mail });
  const old = (suite, i) => name({ suite, epochMillis: NOW - 30 * HOUR - i, random: `rnd${String(i).padStart(6, '0')}` });
  const fresh = (i) => name({ epochMillis: NOW - HOUR, random: `fre${String(i).padStart(6, '0')}` });

  beforeEach(async () => {
    store = new Map();
    deleted = [];
    seenQueries = [];
    validTokens = new Set(['t1']);
    deleteStatus = 200;
    server = createServer((req, res) => {
      const url = new URL(req.url, 'http://x');
      const send = (status, body) => {
        res.writeHead(status, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify(body));
      };
      const token = /^Bearer (.+)$/.exec(req.headers.authorization ?? '')?.[1];
      if (!validTokens.has(token)) {
        return send(401, { message: 'expired' });
      }
      if (req.method === 'GET') {
        const filter = url.searchParams.get('_queryFilter');
        seenQueries.push(filter);
        // Understands `<field> sw|eq "<value>"` terms joined by ` and ` (case-insensitive, like DS).
        const terms = filter.split(' and ').map((t) => /^(userName|mail) (sw|eq) "(.*)"$/.exec(t));
        assert.ok(terms.every(Boolean), `unsupported filter: ${filter}`);
        const all = [...store.values()].filter((u) =>
          terms.every(([, field, op, value]) => {
            const have = String(u[field] ?? '').toLowerCase();
            return op === 'sw' ? have.startsWith(value.toLowerCase()) : have === value.toLowerCase();
          }),
        );
        const offset = Number(url.searchParams.get('_pagedResultsCookie') ?? 0);
        const page = all.slice(offset, offset + 2); // tiny pages to force the cookie loop
        const next = offset + 2 < all.length ? String(offset + 2) : null;
        return send(200, { result: page, pagedResultsCookie: next, remainingPagedResults: -1 });
      }
      if (req.method === 'DELETE') {
        const id = url.pathname.split('/').pop();
        if (deleteStatus !== 200) {
          return send(deleteStatus, { message: 'nope' });
        }
        if (store.delete(id)) {
          deleted.push(id);
          return send(200, {});
        }
        return send(404, { message: 'gone' });
      }
      return send(405, {});
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    ctx = {
      base: `http://127.0.0.1:${server.address().port}/openidm/managed/alpha_user`,
      session: createSession(async () => 't1'),
    };
  });

  afterEach(async () => {
    await new Promise((resolve) => server.close(resolve));
  });

  test('deletes only well-formed, aged, disposable users, across pages', async () => {
    for (let i = 0; i < 5; i += 1) addUser(`old-${i}`, old('journey', i));
    addUser('fresh-1', fresh(1)); // too fresh
    addUser('real-user', 'e2e-sdkuser'); // pattern matches, convention does not
    addUser('wrong-mail', old('journey', 99), 'x@example.com'); // right name, wrong mail
    addUser('other-prefix', 'sdkuser'); // outside the server-side prefix query entirely

    const stats = await sweep(ctx, options(), { nowMs: NOW, retryDelayMs: 0 });

    assert.deepEqual(deleted.sort(), ['old-0', 'old-1', 'old-2', 'old-3', 'old-4']);
    assert.equal(stats.deleted, 5);
    assert.equal(stats.failed, 0);
    assert.equal(stats['too-fresh'], 1);
    assert.equal(stats['not-convention'], 1);
    assert.equal(stats['wrong-mail'], 1);
    assert.ok(store.has('fresh-1') && store.has('real-user') && store.has('wrong-mail') && store.has('other-prefix'));
    assert.deepEqual(seenQueries.slice(0, 1), ['userName sw "e2e-"']);
    assert.ok(seenQueries.length >= 3, 'followed the paged-results cookie');
  });

  test('a narrower pattern only deletes what it names', async () => {
    addUser('a', old('journey', 1));
    addUser('b', old('davinci', 2));
    const stats = await sweep(ctx, options(['--pattern', 'e2e-android-journey-*']), { nowMs: NOW, retryDelayMs: 0 });
    assert.deepEqual(deleted, ['a']);
    assert.equal(stats['outside-pattern'], 0); // the server-side prefix already excluded it...
    assert.ok(store.has('b'));
  });

  test('dry run deletes nothing', async () => {
    addUser('a', old('journey', 1));
    const stats = await sweep(ctx, options(['--dry-run']), { nowMs: NOW, retryDelayMs: 0 });
    assert.equal(stats.candidates, 1);
    assert.equal(stats.deleted, 0);
    assert.deepEqual(deleted, []);
    assert.ok(store.has('a'));
  });

  test('dry run lists EVERY candidate with its mail, not a sample', async () => {
    const total = 250; // well past the old 100-line preview
    for (let i = 0; i < total; i += 1) addUser(`u${i}`, old('journey', i));
    const lines = [];
    const spy = mock.method(console, 'error', (line) => lines.push(String(line)));
    let stats;
    try {
      stats = await sweep(ctx, options(['--dry-run']), { nowMs: NOW, retryDelayMs: 0 });
    } finally {
      spy.mock.restore();
    }
    const listed = lines.filter((l) => l.includes('[dry-run] would delete'));
    assert.equal(stats.candidates, total);
    assert.equal(listed.length, total);
    assert.equal(new Set(listed).size, total);
    assert.ok(listed.every((l) => l.includes('@example.invalid>')), 'each line shows the mail');
    assert.ok(!lines.some((l) => l.includes('more')), 'no truncation marker');
    assert.deepEqual(deleted, []);
  });

  test('dry run lists exactly what a capped live run would delete', async () => {
    for (let i = 0; i < 5; i += 1) addUser(`u${i}`, old('journey', i));
    const lines = [];
    const spy = mock.method(console, 'error', (line) => lines.push(String(line)));
    try {
      await sweep(ctx, options(['--dry-run', '--max-deletes', '3']), { nowMs: NOW, retryDelayMs: 0 });
    } finally {
      spy.mock.restore();
    }
    assert.equal(lines.filter((l) => l.includes('[dry-run] would delete')).length, 3);
  });

  test('the cap deletes the oldest first and defers the rest', async () => {
    for (let i = 1; i <= 4; i += 1) {
      const userName = name({ epochMillis: NOW - (10 + i) * HOUR, random: `cap${i}xxxxx` });
      addUser(`u${i}`, userName); // u4 is the oldest
    }
    const stats = await sweep(ctx, options(['--max-deletes', '2']), { nowMs: NOW, retryDelayMs: 0 });
    assert.deepEqual(deleted.sort(), ['u3', 'u4']);
    assert.equal(stats.deferred, 2);
  });

  test('re-mints the token once when it expires mid-sweep (401)', async () => {
    addUser('a', old('journey', 1));
    let mints = 0;
    ctx.session = createSession(async () => {
      mints += 1;
      validTokens.add(`t${mints + 1}`);
      return mints === 1 ? 'stale' : `t${mints}`;
    });
    // first token is not in validTokens -> 401 -> refresh -> valid
    const stats = await sweep(ctx, options(), { nowMs: NOW, retryDelayMs: 0 });
    assert.equal(stats.deleted, 1);
    assert.equal(mints, 2);
  });

  test('a 4xx on delete is not retried and counts as failed; the sweep aborts on systemic failure', async () => {
    for (let i = 0; i < 40; i += 1) addUser(`u${i}`, old('journey', i));
    deleteStatus = 403;
    const stats = await sweep(ctx, options(), { nowMs: NOW, retryDelayMs: 0 });
    assert.equal(stats.deleted, 0);
    assert.ok(stats.failed >= 25 && stats.failed < 40, `failed=${stats.failed}`);
    assert.equal(stats.aborted, true);
    assert.equal(store.size, 40);
  });

  test('a failed query fails the sweep instead of reporting success', async () => {
    validTokens.clear(); // every request is a 401, even after the refresh
    await assert.rejects(sweep(ctx, options(), { nowMs: NOW }), /HTTP 401/);
  });

  test('override: deletes legacy users selected by name and by mail, nothing else', async () => {
    addUser('legacy-1', 'user1794969393581', 'user1794969393581@example.com');
    addUser('legacy-2', 'user1794969393999', 'user1794969393999@example.com');
    addUser('plus', 'testuser+1460752554-1129086740-4071368648', 'testuser+1460752554-1129086740-4071368648@example.com');
    addUser('uuid-test', '8fbfbd66-93e4-4111-bf8e-2a3df63312cf', 'test@auto.com');
    addUser('uuid-real', '0789ffa7-7cab-456e-aeb4-7e04d86eb487', 'someone@company.com');
    addUser('static', 'sdkuser', 'sdkuser@example.com');
    addUser('modern', fresh(1)); // a fresh, convention-following user of a run in flight

    // 1) by name
    let stats = await sweep(ctx, options(['--override-guards', '--pattern', 'user*']), { nowMs: NOW, retryDelayMs: 0 });
    assert.deepEqual(deleted.sort(), ['legacy-1', 'legacy-2']);
    assert.equal(stats.deleted, 2);

    // 2) by mail only
    deleted = [];
    stats = await sweep(ctx, options(['--override-guards', '--pattern', '*', '--mail-pattern', 'test@auto.com']), { nowMs: NOW, retryDelayMs: 0 });
    assert.deepEqual(deleted, ['uuid-test']);

    // 3) names with "+"
    deleted = [];
    await sweep(ctx, options(['--override-guards', '--pattern', 'testuser+*']), { nowMs: NOW, retryDelayMs: 0 });
    assert.deepEqual(deleted, ['plus']);

    assert.deepEqual([...store.keys()].sort(), ['modern', 'static', 'uuid-real']);
  });

  test('run cleanup: deletes exactly this run\'s users, however fresh, and nothing else', async () => {
    const mine = (i, tag = '777-1') => name({ tag, epochMillis: NOW - 5000, random: `mine${String(i).padStart(6, '0')}` });
    for (let i = 0; i < 5; i += 1) addUser(`mine-${i}`, mine(i));
    addUser('mine-rerun', mine(9, '777-2')); // another attempt of the same run
    addUser('other-run', mine(1, '778-1'));
    addUser('other-sdk', name({ sdk: 'ios', tag: '777-1', random: 'ios000000' }));
    addUser('local', mine(2, 'local'));
    addUser('old-sweepable', old('journey', 1)); // aged, but belongs to run 123: not this run's
    addUser('static', 'sdkuser', 'sdkuser@example.com');

    const stats = await sweep(ctx, resolveCleanupOptions({ env: { GITHUB_RUN_ID: '777' }, argv: [] }), { nowMs: NOW, retryDelayMs: 0 });

    assert.deepEqual(deleted.sort(), ['mine-0', 'mine-1', 'mine-2', 'mine-3', 'mine-4', 'mine-rerun']);
    assert.equal(stats.deleted, 6);
    assert.equal(stats['other-run'], 3); // other-run, local, old-sweepable (ios is excluded server-side)
    assert.deepEqual([...store.keys()].sort(), ['local', 'old-sweepable', 'other-run', 'other-sdk', 'static']);
  });

  test('run cleanup: dry run deletes nothing', async () => {
    addUser('mine', name({ tag: '777-1', epochMillis: NOW - 5000 }));
    const stats = await sweep(ctx, resolveCleanupOptions({ env: { GITHUB_RUN_ID: '777' }, argv: ['--dry-run'] }), { nowMs: NOW });
    assert.equal(stats.candidates, 1);
    assert.deepEqual(deleted, []);
  });

  test('override: dry run still deletes nothing', async () => {
    addUser('legacy-1', 'user1794969393581', 'user1794969393581@example.com');
    const stats = await sweep(ctx, options(['--override-guards', '--dry-run', '--pattern', 'user*']), { nowMs: NOW });
    assert.equal(stats.candidates, 1);
    assert.deepEqual(deleted, []);
  });

  test('deleteById treats 404 as success and refuses suspicious ids', async () => {
    assert.equal((await deleteById(ctx, 'does-not-exist')).ok, true);
    assert.equal((await deleteById(ctx, '../other')).ok, false);
    assert.equal((await deleteById(ctx, 'a?x=1')).ok, false);
  });
});
