#!/usr/bin/env node
/**
 * JUSTIFICATION: one headless Chromium launch plus a WebRTC handshake
 * with the nbb peer, about 25 tree rows opened by clicks (M6.5), and about
 * 15 explorer clicks on a third value. Browser startup and ICE are outside the 3 second
 * bound. The three values are small. Later fetches reuse the open channel.
 *
 * Explorer layout (the default): the explorer names value-a's items by
 * position; then, on value-c, map entries by key and collection keys by a
 * short form, selecting shows the detail pane, a collection key splits it
 * into key and value, and a detail row or a nav bar segment reroots the
 * explorer (`checkExplorer`). The toggle switches to the storage tree and
 * back. With BROWSER_E2E_SHOTS=<dir> a screenshot of the layout is saved.
 *
 * M6.5: after the first fetch, the tree of value-a is opened row by row
 * (every entry, no further get: the page already holds them) and the
 * raw/hex pane follows the chosen row (`checkTree`).
 *
 * M6.4: paste dacite://<host>#urn:dacite:<hex>, fetch that hash from the
 * named peer, then paste a second hash for the same name. A hash the
 * peer does not hold fails as unknown-hash. The fragment is not requested
 * as an HTTP path. Counts are the nbb process's printed counts for this
 * fixed fixture (three distinct values, four gets, one channel).
 *
 * Requires `npm run browser:build` first (the page bundle).
 */
import { spawn } from 'child_process';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { startServer } from './webrtc-signal-server.mjs';
import { startStatic } from './static-server.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const webRoot = path.join(root, 'examples', 'web');
const bundle = path.join(webRoot, 'browser', 'js', 'main.js');
const hostName = 'shelf';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function startNbb(wsUrl, room, page) {
  const child = spawn(
    path.join(root, 'node_modules', '.bin', 'nbb'),
    ['-m', 'dacite.examples.browser-nbb', '--ws', wsUrl, '--room', room, '--page', page],
    { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] },
  );
  const log = { out: '', err: '' };
  child.stdout.on('data', (d) => {
    log.out += d.toString();
    process.stdout.write(d);
  });
  child.stderr.on('data', (d) => {
    log.err += d.toString();
    process.stderr.write(d);
  });
  return { child, log };
}

async function waitMatch(log, re, ms, label) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    const m = log.out.match(re);
    if (m) return m;
    if (log.child && log.child.exitCode != null) break;
    await sleep(50);
  }
  throw new Error(
    'timed out waiting for ' + label + '\n--- stdout ---\n' + log.out + '\n--- stderr ---\n' + log.err,
  );
}

function askedCount(log, hex) {
  const re = new RegExp('^asked ' + hex + '$', 'gm');
  return (log.out.match(re) || []).length;
}

async function waitAsked(log, hex, n, ms) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (askedCount(log, hex) === n) return;
    if (log.child && log.child.exitCode != null) break;
    await sleep(50);
  }
  throw new Error(
    'timed out waiting for asked ' + hex + ' x' + n + '\n' + log.out,
  );
}

async function fetchHash(page, hex) {
  const uri = 'dacite://' + hostName + '#urn:dacite:' + hex;
  await page.fill('#uri', uri);
  await page.fill('#urn', '');
  await page.click('#fetch');
  await page.waitForFunction(
    (expected) => {
      const hash = document.getElementById('hash')?.dataset.hash || '';
      const code = document.getElementById('status')?.dataset.code || '';
      return hash === expected && code !== '';
    },
    hex,
    { timeout: 45000 },
  );
}

/**
 * M6.5 on value-a (a vector of a string, a map, and a set of 1 2 3). The
 * root row is the vector and the raw pane shows it. Then every row is
 * opened, one toggle (one hash) at a time, until none is left closed:
 * the rows name every entry the page counted, text and scalars read as
 * themselves, and choosing a row shows that entry in the raw pane.
 */
async function checkTree(page, eq, hex, entries) {
  const root = page.locator('#tree > li.node');
  await root.waitFor({ timeout: 10000 });
  await page.waitForFunction(() => document.getElementById('tree-status')?.dataset.code === 'shown', null, { timeout: 10000 });
  eq('tree-status-shown', (await page.locator('#tree-status').innerText()).trim(), '');
  eq('tree-root-hash', await root.getAttribute('data-hash'), hex);
  eq('tree-root-type', await root.getAttribute('data-type'), 'vector');
  eq('tree-root-summary', (await root.locator(':scope > .summary').innerText()).trim(), '3 items');
  eq('raw-shows-root', await page.locator('#raw-hash').getAttribute('data-hash'), hex);
  eq('raw-root-type', (await page.locator('#raw-type').innerText()).trim(), 'vector');
  const rawHex = await page.locator('#raw-hex').innerText();
  eq('raw-root-hex-starts', rawHex.startsWith('00000000  03 '), true);
  eq('raw-root-edn-starts', (await page.locator('#raw-edn').innerText()).startsWith('["vector" {:root ['), true);

  // Two clicks on the root's toggle while it loads open it once: the
  // second is ignored, so its one child (the vector's root page) is not
  // added twice.
  const rootRow = await root.elementHandle();
  await rootRow.evaluate((li) => {
    const b = li.querySelector(':scope > button.toggle');
    b.click();
    b.click();
  });
  await page.waitForFunction((el) => el.getAttribute('data-state') !== 'loading', rootRow, { timeout: 10000 });
  eq('root-double-click-open', await rootRow.evaluate((el) => el.getAttribute('data-state')), 'open');
  eq('root-double-click-kids', await rootRow.evaluate((el) => el.querySelectorAll(':scope > ul.kids > li').length), 1);

  // Fail the first open of the root's child (the next <li> throws), then
  // restore and retry: the empty list is hidden, the toggle is ▸, and a
  // successful retry shows the children, ▾, a visible list, and a cleared
  // #tree-status.
  const childRow = await rootRow.evaluateHandle((el) => el.querySelector(':scope > ul.kids > li.node'));
  await page.evaluate(() => {
    const make = document.createElement.bind(document);
    let thrown = false;
    document.createElement = (tag, ...rest) => {
      if (!thrown && String(tag).toLowerCase() === 'li') {
        thrown = true;
        throw new Error('e2e: first open fails');
      }
      return make(tag, ...rest);
    };
    window.__restoreCreateElement = () => { document.createElement = make; };
  });
  await childRow.evaluate((li) => li.querySelector(':scope > button.toggle').click());
  await page.waitForFunction((el) => el.getAttribute('data-state') === 'failed', childRow, { timeout: 10000 });
  eq('failed-open-toggle', await childRow.evaluate((el) => el.querySelector(':scope > button.toggle').textContent), '▸');
  eq('failed-open-kids-hidden', await childRow.evaluate((el) => !!el.querySelector(':scope > ul.kids').hidden), true);
  eq('failed-open-kids-empty', await childRow.evaluate((el) => el.querySelectorAll(':scope > ul.kids > li').length), 0);
  eq('failed-open-tree-status', (await page.locator('#tree-status').innerText()).trim(), 'tree failed: e2e: first open fails');
  eq('failed-open-tree-code', await page.locator('#tree-status').getAttribute('data-code'), 'failed');
  await page.evaluate(() => window.__restoreCreateElement());
  await childRow.evaluate((li) => li.querySelector(':scope > button.toggle').click());
  await page.waitForFunction((el) => el.getAttribute('data-state') !== 'loading', childRow, { timeout: 10000 });
  eq('retry-open-state', await childRow.evaluate((el) => el.getAttribute('data-state')), 'open');
  eq('retry-open-toggle', await childRow.evaluate((el) => el.querySelector(':scope > button.toggle').textContent), '▾');
  eq('retry-open-kids-visible', await childRow.evaluate((el) => !!el.querySelector(':scope > ul.kids').hidden), false);
  eq('retry-open-kids', await childRow.evaluate((el) => el.querySelectorAll(':scope > ul.kids > li').length > 0), true);
  eq('retry-tree-status-text', (await page.locator('#tree-status').innerText()).trim(), '');
  eq('retry-tree-status-code', await page.locator('#tree-status').getAttribute('data-code'), 'shown');

  // Open every closed row, one at a time, until none is left.
  for (let i = 0; i < 200; i += 1) {
    const closed = page.locator('li.node[data-state="closed"] > button.toggle:not([disabled])');
    if ((await closed.count()) === 0) break;
    const toggle = await closed.first().elementHandle();
    const row = await toggle.evaluateHandle((b) => b.parentElement);
    await toggle.click();
    await page.waitForFunction((el) => el.getAttribute('data-state') !== 'loading', row, { timeout: 10000 });
    eq(`row ${i} opened`, await row.evaluate((el) => el.getAttribute('data-state')), 'open');
  }
  const rows = await page.$$eval('#tree li.node', (ls) => ls.map((l) => ({
    hash: l.dataset.hash,
    type: l.dataset.type,
    label: l.dataset.label,
    summary: l.querySelector(':scope > .summary').textContent,
  })));
  const leaves = await page.$$eval('#tree li.leaf .literal', (ls) => ls.map((l) => l.textContent));
  eq('tree-every-entry', String(new Set(rows.map((r) => r.hash)).size), entries);
  const has = (type, summary) => rows.some((r) => r.type === type && r.summary === summary);
  eq('tree-map', has('map', '2 entries'), true);
  eq('tree-set', has('set', '3 elements'), true);
  for (const t of ['"via"', '"nbb"', '"milestone"', '"M6.4"']) eq(`tree-text ${t}`, has('string', t), true);
  for (const n of ['1', '2', '3']) eq(`tree-scalar ${n}`, has('i64', n), true);
  eq('tree-inline-string', leaves.includes('string "m6.4-value-a"'), true);
  eq('tree-key-value-labels', rows.some((r) => r.label === 'key') && rows.some((r) => r.label === 'value'), true);

  // Choosing a row shows that entry in the raw pane.
  const mapRow = page.locator('#tree li.node[data-type="map"]').first();
  const mapHash = await mapRow.getAttribute('data-hash');
  await mapRow.locator(':scope > button.show').click();
  eq('raw-shows-map', await page.locator('#raw-hash').getAttribute('data-hash'), mapHash);
  eq('raw-map-type', (await page.locator('#raw-type').innerText()).trim(), 'map');
  eq('raw-map-selected', await mapRow.evaluate((el) => el.classList.contains('selected')), true);
  // The i64 1: its whole hex line, every byte and the ASCII column.
  const intRow = page.locator('#tree li.node[data-type="i64"]', { has: page.locator(':scope > .summary', { hasText: /^1$/ }) }).first();
  await intRow.locator(':scope > button.show').click();
  eq('raw-i64-size', (await page.locator('#raw-size').innerText()).trim(), '11');
  eq('raw-i64-hex-line', (await page.locator('#raw-hex').innerText()).trim(),
    '00000000  00 03 08 00 00 00 00 00  00 00 01                 |...........|');
}

const xrowLabels = (page, sel) => page.$$eval(sel, (ls) => ls.map((l) => l.dataset.label));
const rootKids = '#explorer > li.xrow > ul.kids > li.xrow';
const navLabels = (page) => page.$$eval('#navbar button.seg', (bs) => bs.map((b) => b.textContent));

async function waitExplorer(page) {
  await page.waitForFunction(() => document.getElementById('explorer-status')?.dataset.code === 'shown', null, { timeout: 10000 });
}

async function clickXrow(page, label) {
  await page.locator(`${rootKids}[data-label="${label}"] > button.name`).click();
}

/**
 * The explorer layout on value-c: named keys, a collection key split into
 * key and value, reroot from the detail pane and from the nav bar, and a
 * set member reached by a key step.
 */
async function checkExplorer(page, eq, hex) {
  await waitExplorer(page);
  eq('x-layout', await page.locator('#layout-toggle').getAttribute('data-layout'), 'explorer');
  eq('x-root-label', await page.locator('#explorer > li.xrow').getAttribute('data-label'), 'root');
  eq('x-root-open', await page.locator('#explorer > li.xrow').getAttribute('data-state'), 'open');
  eq('x-labels', JSON.stringify((await xrowLabels(page, rootKids)).sort()),
    JSON.stringify(['[2 items]', 'config', 'list', 'title', '{k …}']));
  eq('x-title-summary', (await page.locator(`${rootKids}[data-label="title"] > .summary`).innerText()).trim(), '"explorer-value-c"');
  eq('x-nav-root', JSON.stringify(await navLabels(page)), JSON.stringify(['root']));
  eq('x-detail-root', (await page.locator('#detail-value .summary').first().innerText()).trim(), '5 entries');

  // Selecting an entry shows it in the detail pane.
  await clickXrow(page, 'list');
  eq('x-list-path', await page.locator('#detail-value').getAttribute('data-path'), 'list');
  eq('x-list-rows', JSON.stringify(await xrowLabels(page, '#detail-value ul.rows > li')), JSON.stringify(['0', '1', '2']));
  eq('x-list-split', await page.locator('#detail-pane').getAttribute('data-split'), 'false');
  eq('x-list-selected', await page.locator(`${rootKids}[data-label="list"]`).evaluate((el) => el.classList.contains('selected')), true);

  // A map key that is a collection splits the detail pane.
  await clickXrow(page, '{k …}');
  eq('x-split', await page.locator('#detail-pane').getAttribute('data-split'), 'true');
  eq('x-split-key-visible', await page.locator('#detail-key').isVisible(), true);
  eq('x-split-key-path', await page.locator('#detail-key').getAttribute('data-path'), '(key {k …})');
  eq('x-split-key-summary', (await page.locator('#detail-key .summary').first().innerText()).trim(), '1 entry');
  eq('x-split-key-rows', JSON.stringify(await xrowLabels(page, '#detail-key ul.rows > li')), JSON.stringify(['k']));
  eq('x-split-value-rows', JSON.stringify(await xrowLabels(page, '#detail-value ul.rows > li')), JSON.stringify(['0', '1']));
  const shots = process.env.BROWSER_E2E_SHOTS;
  if (shots) {
    fs.mkdirSync(shots, { recursive: true });
    await page.locator('#explorer-view').screenshot({ path: path.join(shots, 'explorer-split.png') });
  }

  // Reroot from the detail pane: config, then its "tags" row.
  await clickXrow(page, 'config');
  eq('x-config-rows', JSON.stringify((await xrowLabels(page, '#detail-value ul.rows > li')).sort()), JSON.stringify(['depth', 'tags']));
  await page.locator('#detail-value ul.rows button.sub[data-label="tags"]').click();
  eq('x-reroot-nav', JSON.stringify(await navLabels(page)), JSON.stringify(['root', 'config', 'tags']));
  eq('x-reroot-root', await page.locator('#explorer > li.xrow').getAttribute('data-label'), 'tags');
  eq('x-reroot-members', JSON.stringify(await xrowLabels(page, rootKids)), JSON.stringify(['0', '1']));
  eq('x-reroot-detail', (await page.locator('#detail-value .summary').first().innerText()).trim(), '2 members');

  // A set member is a key step: select it, then make it the root.
  await clickXrow(page, '0');
  const memberPath = await page.locator('#detail-value').getAttribute('data-path');
  eq('x-member-path', /^config \/ tags \/ \(key (red|blue)\)$/.test(memberPath), true);
  await page.locator('#detail-value button.reroot').click();
  eq('x-member-nav-len', (await navLabels(page)).length, 4);
  eq('x-member-nav-key', await page.locator('#navbar button.seg').nth(3).getAttribute('data-key'), 'true');
  eq('x-member-current', await page.locator('#navbar button.seg').nth(3).getAttribute('aria-current'), 'true');
  if (shots) await page.locator('#explorer-view').screenshot({ path: path.join(shots, 'explorer-key-step.png') });

  // Reroot from the nav bar.
  await page.locator('#navbar button.seg').nth(1).click();
  eq('x-nav-config', JSON.stringify(await navLabels(page)), JSON.stringify(['root', 'config']));
  eq('x-nav-config-root', await page.locator('#explorer > li.xrow').getAttribute('data-label'), 'config');
  eq('x-nav-config-current', await page.locator('#navbar button.seg').nth(1).getAttribute('aria-current'), 'true');
  await page.locator('#navbar button.seg').nth(0).click();
  eq('x-nav-root-again', await page.locator('#explorer > li.xrow').getAttribute('data-label'), 'root');

  // The storage tree is a toggle away, and back.
  await page.locator('#layout-toggle').click();
  eq('x-toggle-storage', await page.locator('#storage-view').isVisible(), true);
  eq('x-toggle-explorer-hidden', await page.locator('#explorer-view').isVisible(), false);
  eq('x-toggle-tree-root', await page.locator('#tree > li.node').getAttribute('data-hash'), hex);
  await page.locator('#layout-toggle').click();
  eq('x-toggle-back', await page.locator('#explorer-view').isVisible(), true);
  eq('x-toggle-back-layout', await page.locator('#layout-toggle').getAttribute('data-layout'), 'explorer');
}

async function main() {
  if (!fs.existsSync(bundle)) {
    throw new Error('missing ' + bundle + ' — run npm run browser:build');
  }
  const { chromium } = await import('playwright');
  const signal = await startServer({ port: 0, host: '127.0.0.1' });
  const site = await startStatic();
  const room = 'm64-' + Math.random().toString(16).slice(2);
  const pageBase = `http://127.0.0.1:${site.port}/app/browser/`;
  const nbb = startNbb(signal.url, room, pageBase);
  const urls = [];
  let browser;
  try {
    const a = await waitMatch(nbb.log, /^value-a ([0-9a-f]{64})$/m, 20000, 'value-a');
    const b = await waitMatch(nbb.log, /^value-b ([0-9a-f]{64})$/m, 5000, 'value-b');
    const c = await waitMatch(nbb.log, /^value-c ([0-9a-f]{64})$/m, 5000, 'value-c');
    const ec = await waitMatch(nbb.log, /^entries-c (\d+)$/m, 5000, 'entries-c');
    const ea = await waitMatch(nbb.log, /^entries-a (\d+)$/m, 5000, 'entries-a');
    const eb = await waitMatch(nbb.log, /^entries-b (\d+)$/m, 5000, 'entries-b');
    const absentM = await waitMatch(nbb.log, /^absent ([0-9a-f]{64})$/m, 5000, 'absent');
    await waitMatch(
      nbb.log,
      /^waiting the page joins this room when Fetch is clicked$/m,
      5000,
      'waiting',
    );
    const hexA = a[1];
    const hexB = b[1];
    const absent = absentM[1];
    const entriesA = ea[1];
    const entriesB = eb[1];
    const hexC = c[1];
    const entriesC = ec[1];
    if (hexA === hexB) throw new Error('the two values must differ');
    if (entriesA === entriesB) throw new Error('the two entry counts must differ');
    if (!(Number(entriesA) > 1) || !(Number(entriesB) > 1)) {
      throw new Error('each value needs more than one entry');
    }

    browser = await chromium.launch({
      headless: true,
      args: [
        '--disable-features=WebRtcHideLocalIpsWithMdns',
        '--no-sandbox',
        '--disable-dev-shm-usage',
      ],
    });
    const context = await browser.newContext();
    const page = await context.newPage();
    page.on('request', (req) => urls.push(req.url()));
    page.on('console', (msg) => console.log('page', msg.type(), msg.text()));
    page.on('pageerror', (err) => console.log('pageerror', err));

    await page.goto(pageBase, { waitUntil: 'domcontentloaded' });
    await page.waitForFunction(
      () => (document.getElementById('status')?.textContent || '') === 'paste a peer',
      null,
      { timeout: 20000 },
    );
    if (page.url().includes(hexA) || page.url().includes('urn:dacite')) {
      throw new Error('the page URL already carries a value: ' + page.url());
    }

    await page.fill('#signal', signal.url);
    await page.fill('#room', room);

    const problems = [];
    const eq = (name, actual, expected) => {
      if (actual !== expected) problems.push(name + ': ' + actual + ' !== ' + expected);
    };
    const shown = async () => ({
      hash: (await page.locator('#hash').innerText()).trim(),
      from: await page.locator('#hash').getAttribute('data-from'),
      fragment: (await page.locator('#fragment').innerText()).trim(),
      entries: (await page.locator('#entries').innerText()).trim(),
      entriesCount: await page.locator('#entries').getAttribute('data-count'),
      verified: (await page.locator('#verified').innerText()).trim(),
      verifiedCount: await page.locator('#verified').getAttribute('data-count'),
      code: await page.locator('#status').getAttribute('data-code'),
      connects: await page.locator('#status').getAttribute('data-connects'),
      gets: await page.locator('#status').getAttribute('data-gets'),
      peer: (await page.locator('#peer').innerText()).trim(),
    });
    const expectValue = (label, snap, hex, entries, gets) => {
      eq(label + '-hash', snap.hash, hex);
      eq(label + '-from', snap.from, 'fragment');
      eq(label + '-fragment', snap.fragment, 'urn:dacite:' + hex);
      eq(label + '-code', snap.code, 'verified');
      eq(label + '-entries', snap.entries, entries);
      eq(label + '-entries-count', snap.entriesCount, entries);
      eq(label + '-verified', snap.verified, entries);
      eq(label + '-verified-count', snap.verifiedCount, entries);
      eq(label + '-connects', snap.connects, '1');
      eq(label + '-gets', snap.gets, gets);
      eq(label + '-peer', snap.peer, hostName);
    };

    await fetchHash(page, hexA);
    await waitAsked(nbb.log, hexA, 1, 5000);
    expectValue('first', await shown(), hexA, entriesA, '1');

    // The explorer layout is the default: value-a's items by position.
    await waitExplorer(page);
    eq('a-explorer-labels', JSON.stringify(await xrowLabels(page, rootKids)), JSON.stringify(['0', '1', '2']));
    eq('a-storage-hidden', await page.locator('#storage-view').isVisible(), false);

    // M6.5: the tree and the raw/hex pane, on value-a, behind the toggle.
    await page.locator('#layout-toggle').click();
    eq('a-toggle-storage', await page.locator('#layout-toggle').getAttribute('data-layout'), 'storage');
    await checkTree(page, eq, hexA, entriesA);
    expectValue('first-after-tree', await shown(), hexA, entriesA, '1');

    // A tree that cannot render (here every <li> throws) leaves the Fetch
    // verified and shows its own error under the Tree heading.
    await page.evaluate(() => {
      const make = document.createElement.bind(document);
      window.__restoreCreateElement = () => { document.createElement = make; };
      document.createElement = (tag, ...rest) => {
        if (String(tag).toLowerCase() === 'li') throw new Error('e2e: no rows');
        return make(tag, ...rest);
      };
    });
    await fetchHash(page, hexB);
    await waitAsked(nbb.log, hexB, 1, 5000);
    await page.waitForFunction(() => document.getElementById('tree-status')?.dataset.code === 'failed', null, { timeout: 10000 });
    await page.waitForFunction(() => document.getElementById('explorer-status')?.dataset.code === 'failed', null, { timeout: 10000 });
    await page.evaluate(() => window.__restoreCreateElement());
    eq('second-explorer-status', (await page.locator('#explorer-status').innerText()).trim(), 'explorer failed: e2e: no rows');
    expectValue('second', await shown(), hexB, entriesB, '2');
    eq('second-tree-status', (await page.locator('#tree-status').innerText()).trim(), 'tree failed: e2e: no rows');
    eq('second-tree-empty', await page.locator('#tree > li').count(), 0);

    await fetchHash(page, absent);
    await waitAsked(nbb.log, absent, 1, 5000);
    const miss = await shown();
    eq('miss-hash', miss.hash, absent);
    eq('miss-from', miss.from, 'fragment');
    eq('miss-fragment', miss.fragment, 'urn:dacite:' + absent);
    eq('miss-code', miss.code, 'unknown-hash');
    eq('miss-entries', miss.entries, '—');
    eq('miss-entries-count', miss.entriesCount, '');
    eq('miss-verified', miss.verified, '—');
    eq('miss-verified-count', miss.verifiedCount, '');
    eq('connects', miss.connects, '1');
    eq('gets', miss.gets, '3');
    eq('peer', miss.peer, hostName);
    eq('asked-a', String(askedCount(nbb.log, hexA)), '1');
    eq('asked-b', String(askedCount(nbb.log, hexB)), '1');
    eq('asked-absent', String(askedCount(nbb.log, absent)), '1');

    // The explorer layout on value-c (the storage tree is still showing).
    await fetchHash(page, hexC);
    await waitAsked(nbb.log, hexC, 1, 5000);
    expectValue('third', await shown(), hexC, entriesC, '4');
    await page.locator('#layout-toggle').click();
    await checkExplorer(page, eq, hexC);

    const leaked = urls.filter((u) =>
      u.includes(hexA) || u.includes(hexB) || u.includes(hexC) || u.includes(absent) ||
      u.includes('urn:dacite') || u.includes('/node/'));
    if (leaked.length) problems.push('fragment requested over HTTP: ' + leaked.join(' | '));
    if (page.url().includes(hexA) || page.url().includes(hexB) || page.url().includes(hexC) || page.url().includes(absent)) {
      problems.push('page URL carries a hash: ' + page.url());
    }
    if (problems.length) throw new Error(problems.join('\n'));

    console.log('ok', JSON.stringify({
      entriesA: Number(entriesA),
      entriesB: Number(entriesB),
      entriesC: Number(entriesC),
      connects: 1,
      gets: 4,
      'unknown-hash': true,
    }));
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (nbb.child.exitCode == null) nbb.child.kill('SIGTERM');
    await signal.close().catch(() => {});
    await site.close().catch(() => {});
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
