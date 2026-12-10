# Changelog

All notable changes to the Dacite reference implementation are documented here.
The project follows [Semantic Versioning](https://semver.org/) with an **alpha**
stability promise: public APIs may still change before 1.0.

## Unreleased

- **A value whose literal fits the cap is sent as a literal (fix).** `pack/build-literal` built a literal only when `store.bound`'s upper bound was at most the cap (4,096). The bound charges a 6-byte run header to a lone value (it costs 1) and counts repeats every time, so literals that fit were sent as nodes: 300 x `[str4]` (literal 3,948 B, bound 5,448) went out as 309 items and 26,566 B (the property held up to N = 311, the gate stopped at 224), and `[[b b]]` x 500 (literal 68 B, bound 15,048) as 10 items and 4,636 B. The literal of a vector, map or set is now built whenever its bound and its stored size are within one frame payload (16,378) and the real size check enforces the cap, which is unchanged (4,096 for the whole item): both go out as one literal (3,948 B and 68 B). A string, a blob and the finger-tree and HAMT nodes inside a value keep the cap as their gate: a string's and a blob's bound is the exact size of the literal, and a page of a long value is covered by the literal of the value when that fits (building and dropping every page cost a 64 KB blob sync 5 times as long on nbb). A literal built and dropped over the cap costs time (about 0.2 s for a 16 KB vector of 1,000 strings on the JVM), so `*on-bound-miss*` now carries `:bound` and `:max-literal` and reports every one; only `bound <= cap` is a bug, and the three miss-detector tests and `a-node-whose-stored-size-is-over-the-cap-is-not-walked-for-a-bound` say so. A bound over a frame payload is still not built. Checks: `a-cold-value-whose-literal-fits-the-cap-is-one-literal-item`, `a-repeated-value-is-one-literal-whatever-its-bound`, `a-small-subtree-deep-in-a-larger-value-is-sent-as-a-literal`, `a-string-or-blob-bound-is-exact-and-one-over-the-cap-is-not-built` (small caps, JVM and nbb), the 4,096 B pins at N = 224, 225, 300, 311 and 312, and two JVM properties over generated shapes. The wire and storage bench headlines are unchanged.

- **Perf follow-ups from the #96 review (P3-3, P3-4, P3-6).** Packet means in the wire headline are printed with one decimal (stored as tenths of a packet, integers, so the JVM and nbb agree). The smoke headline checks use a 150 B payload in place of 300 B, so every realistic fixture's data message spans several packets. The in-memory transport's `:sent` message log is now opt-in (`:log-sent? true` in `mem/connect`; off by default), so production mem connections do not grow a log forever; the bench turns it on.

- **The one-packet target is measured on data-message packets (#96 follow-up).** Jonathan's decision: the target, a single-value edit fits in one packet, applies to the data-msg packets column; packets per sync (request + data + ack) is informational only. The doc and the headline footer say so, and say "edit sync (re-sync or stream op)" where they meant three messages: a cold read larger than the 16 KB frame splits its data across several messages.

- **Real packets per message in the wire headline (follow-up to benchmark PR 2).** Jonathan's decision on the review's P2-2: packets are counted per message. Each wire message of a sync is rounded up to whole packets, `ceil(message bytes / payload)`, and the packets are summed per sync. The wire headline replaces its packets-from-total-bytes column with four columns, mean / max: Dacite packets/sync (every message, both directions), Dacite data-msg packets (the messages the responder sends, which carry the items), and the same two for raw. Raw is one data message of the edit's novel bytes, so its two counts are equal. The in-memory transport records each message it sends (`:sent` in `mem/stats`), and wire rows carry each transfer's messages (`:messages`; a stream's `:op-messages`). The payload stays 1,200 B by default and is set with `--payload`; 0, negative, non-numeric and missing values are now rejected with a clear error instead of dividing by zero. Smoke-scale checks run the real wire headline on every realistic fixture at 1,200 B and at 300 B.

- **Realistic fixtures, the novelty generator, and worst rows as the perf headline (benchmark PR 2).** Four seeded, portable fixtures are the targets: `records` (100 log records), `text-document` (300 lines), `time-series` (2,000 floats) and `nested-config` (24 services). New `dacite.bench.novelty`: fresh leaves of the same type and size in place of eligible ones (integers, floats, strings of 6+ bytes), scattered or clustered, operation streams, and the multiset checks of the design. A realistic fixture's change is one scattered edit, and it has a stream of 64 single scattered edits with a sync after each (smoke: 2). Storage rows in memory gain `edit` (what the changed value adds to a store holding the value) and, for the realistic fixtures, `stream`; wire rows gain `stream`. Each run prints and saves the worst row of every non-edge fixture (`perf/worst-rows`, `:worst`), now the headline of `docs/design/perf-baseline.md`: for the realistic fixtures a single edit costs 3.1 to 6.6 KB on the wire for 9 to 60 novel bytes, and the time series' stream is worst at 65,800%. The bench now takes about 70 s on the JVM and about 12 min on nbb. Smoke rows of the realistic fixtures are pinned in `perf_golden.cljc` (`wire-realistic`).
- **Raw counts each maximal run of one leaf type in a vector (#94 review r3).** A vector is cut into runs of integers, floats, bools, nulls, strings or blobs (a map or vector element ends a run), each counted as its `lit/chunk-run` items, as Dacite's `rle-lits` stores it. Vectors that mixed types in blocks fell back to standalone literals and went below the bytes sent: 500 strings and an integer (-4.8%), strings then blobs (-5.0%), 1,000 bools (-35.7%). They are now +8.0%, +8.0% and +27.9%. Bools are not bit-packed: a run of them is one byte each; the negative came from counting 2 bytes per bool literal. Pinned in `raw-is-the-leaf-only-encoding`, and `mixed-and-bool-vectors-stay-above-raw` checks the stored bytes.
- **Raw counts a vector of strings or of blobs as the run Dacite stores (#94 re-review).** `raw/run-type` treated only integer and float vectors as runs, so a vector of short strings or small blobs was the sum of standalone literals (5 bytes of tag and length each) and could come out above the bytes sent (500 x 3-character strings: 4,000 raw against 3,787 sent). It is now the sum of its `lit/chunk-run` items, as for number vectors: 3,506, 8.0% under the cold send. New `string-vector` and `blob-vector` fixtures, and a check that a cold read of 300 distinct short strings sends at least its raw. The `raw.cljc` docstring now cites revision (e) only and says that the run headers of leaf chunks are included.
- **Raw baseline: Dacite's encoding of just the leaves, in the perf baselines.** Raw is the plain data's leaves in Dacite's own encoding, with no inner nodes, hashes, references or item and frame headers, and no dedup (spec revision e): a scalar is its literal (an integer or float 9, a string 5 plus its UTF-8 bytes; map keys count), a string or blob over a page and a vector of one number type are the sum of their `lit/chunk-run` items (the leaf pages `ft-from-run` builds), maps and mixed vectors the sum of their leaves. So `bytes - raw` is the tree and protocol cost. A resync's raw is the same encoding of what is novel to the client (new scalar values by value; strings and blobs by one literal of the bytes that differ at the same place). Rows carry `excess` (`bytes - raw`) and `ovh-bp` (overhead in integer basis points, the same on the JVM and nbb) instead of a float percentage; wire rows carry `h`, the handshake floor (the cold read of `[0]`, 290 bytes), and `p0-bytes` (asking again for a held root: 0). New `zero-blob` fixture; it and `repeated-subvalues` are edge fixtures, flagged `edge` and excluded from targets (negative overhead there is `dedup won`). Smoke rows are pinned in `dacite.bench.perf-golden` and compared on the JVM and nbb. A whole-number float is refused in the benchmark data on the JVM (nbb reads it as an integer; Dacite itself is unchanged). Comments that said spine pages hold 32 refs or 1 KiB are corrected (pages fill to 4,096 bytes, up to 127 refs). New `dacite.bench.raw`; `docs/design/perf-baseline.md` has the new tables and why a one-element edit of a long vector re-sends a wide pointer page.
- **A literal credits the receiver only with what it stores; `done?` checks the tree.** The responder recorded, for a literal it sent, every node the sender's store reaches under it. The receiver rebuilds a literal from its body, and the hash does not depend on tree shape (a string the sender stores as its own entry is inline in the rebuild; a store keeps the entry of the last build that wrote a hash), so the record could hold nodes the receiver never stored, and a later `get` in the same session skipped them: `done?` was true with dangling entries (6 of 90 seeded sessions of 40 to 2,000-line vectors with the cap off; the 4096 cap hid it). The literal item now carries `:realized`, the nodes the receiver's rebuild stores (`pack/literal-realization`, the round-trip check that was already run), and `:covers` is that. The client's `done?` needs the root's children and theirs stored, not only the root (a peer that sends the root alone is not asked again for it). The receiver also rebuilds a literal once instead of twice (`verify/accept-item!`). No wire change; bench bytes and stored bytes are unchanged. New checks `a-literal-is-credited-only-with-what-the-receiver-stores` (JVM: seeded sessions of values built with edits; fails on the old record in 5 of 90 seeds of the same shape) and `done-needs-the-roots-tree`; `a-literal-records-every-node-it-realizes` now says the record is exactly what the client stored.
- **The responder sends literals; the client acks only the roots it asked for.** A `get` is answered with `items/encode-value`'s choice per value: a literal when it is at most the cap (`:max-literal-bytes`, default 4096 wire bytes, one leaf page; `nil` is the frame payload) and shorter than the node items the receiver still needs, else a node item and the children decided the same way. A value over the cap is always node items, so a large blob, vector or map streams, resumes and dedups, and only its small missing subtrees are literals. What the receiver holds is the responder's sent-hash record (C19-C23), where a literal records every node it realizes; `ack` stays a hint. The root is always sent (C20). The receiver already rebuilt, re-fused and verified literals; a hash mismatch is `error bad-entry`. `literal-entries` now keeps only the entries reachable from the root, so the client's store equals the sender's (it had kept the rebuild's intermediate writes). The client acks the requested root once, not every page. No wire or version change. Full-scale cold fetch of the small map is 545 bytes (was 11,731) and of the deep map 3,591 (was 110,504); the large vector is 17,509 (was 18,828) at 107 ms on the JVM and 363 ms on nbb (77 and 227 before; without the cap 446 and 4,961); see `docs/design/perf-baseline.md` for the before and after tables. `encode-value` gains `:held`, `:literals?` and `:max-literal-bytes`, the responder options `:literals?` and `:max-literal-bytes` (`:literals?` default true; the peer test harness sets it false so flow checks keep many small node items for pacing), the wire bench a `stored-bytes` column. New checks `cold-fetch-sends-a-literal`, `a-literal-with-the-wrong-hash-is-rejected`, `a-resync-keeps-node-items-where-the-peer-holds-children`, `acks-name-only-the-requested-roots`, `a-literal-records-every-node-it-realizes`, `the-root-is-sent-even-when-the-peer-holds-all-of-it`, `a-value-over-the-cap-is-node-items-with-small-literals`, `a-value-under-the-cap-is-a-literal`, `a-large-value-is-node-items-by-default`, `the-responder-cap-option-flips-the-behavior` (`dacite.peer.literal-checks`; JVM `literal-test`, nbb `peer:test`).
- **Overhead against the raw payload in the perf baselines.** Each storage row and each wire phase now has `raw-bytes` and an overhead percentage, `(stored or sent - raw) / raw`: for wire bytes and disk bytes per backend in storage, for the whole value in a cold fetch, and for only the changed data in a re-sync. Raw is the plain data as compact EDN in UTF-8 bytes (a blob counted as its own bytes), computed structurally so the JVM and nbb agree. A `flag` column marks overhead over 100% with `!` and under 10% with `ok`. The fixtures are now defined as plain data and converted to Dacite values (same hashes, same entries and bytes as before). New checks `overhead-is-measured-against-the-raw-payload` and more in the storage and wire checks; `docs/design/perf-baseline.md` defines raw, changed data and the targets and has the refreshed JVM and nbb tables.
- **Storage and wire performance baselines.** `npm run bench:storage` and `npm run bench:wire` (nbb), and `cd impl/clojure && clojure -M:bench -- all` (JVM, with LMDB), measure five seeded fixtures (small map, deep nested map, large vector, large blob, many repeated subvalues). Storage: entries and bytes reachable, size on disk, and build, write and read time on the memory, file and LMDB stores. Wire: a client reads each fixture from a responder over the in-memory transport (messages, bytes, entries, time), then the fixture is changed a little and re-synced on the same connection, next to the same change read cold, to show what dedup saves. Each run prints aligned tables and saves an EDN file (time, git SHA, host, every number) under the git-ignored `bench-results/`. Not part of `npm test` or CI; `--scale smoke` and `--only` run a part. New `dacite.bench.perf` and `dacite.bench.perf-run` (`.cljc`), a smoke check at trivial sizes (JVM `perf-test`, nbb `examples:test`), and `docs/design/perf-baseline.md`.

- **Explorer layout follow-up (#89 review).** The e2e page-URL leak check now includes value-c's hash. Checks cover the 200-child cap (`… 5 more`), a blob label (`<3 bytes>`), and an empty set (`#{}`). A second Fetch bumps `:explorer-gen` so an in-flight explorer copy or render is ignored and does not write the store or the DOM (check `stale-explorer-copy-is-ignored`).

- **Value Browser explorer layout (first pass).** The default view after Fetch is an explorer pane (the value named by map keys and by vector and set positions; a collection key gets a short label like `{k …}` or `[2 items]`), a detail pane for the selection (split into key and value when the key is a collection), and a nav bar of the path from the original root, where `(key k)` marks a step into a key and a set member is a key step. Choosing a subvalue in the detail pane, or a nav bar segment, reroots the explorer. The M6.5 storage tree is behind a "Show storage layout" toggle. New pure `dacite.examples.value-explorer` with checks `labels-are-nameified`, `paths-step-into-values-and-keys`, `reroot-and-nav-bar`, and `detail-splits-a-compound-key` (JVM `value-explorer-test`, nbb `npm run examples:test`). The nbb peer holds a third value, value-c, and `browser:e2e` covers the explorer on it (`BROWSER_E2E_SHOTS=<dir>` saves screenshots). See `docs/plan/peering.md` (M6.5, explorer layout).

- **M6.5 leftover tree P3s (#87 review).** A run or repeat of u64s in a tree leaf prints unsigned on every host (`18 × u64 #dacite/u64 "18446744073709551615"`, never `u64 -1`; check `u64-run-and-repeat-leaves-are-unsigned`). After a failed open, the empty child list is hidden. A successful open or a retry clears `#tree-status`. `browser:e2e` fails a child's first open, then retries: children render, the toggle is ▾, the list is visible, and the status is cleared.

- **M6.5 review fixes (#86 review).** Text cuts count code points, so an emoji at the 200 (or 120 for a literal) limit is kept whole, never a lone surrogate (`value-view/cut`, `code-point-count`; check `cut-counts-code-points`). Opening a tree row is idempotent: a click while it loads is ignored and a retry after a failure starts empty, so children are never duplicated. A Fetch is `verified` before its tree renders, and a tree error shows in the new `#tree-status`, not the Fetch status. The raw pane prints a u64 unsigned on the JVM (`#dacite/u64 "18446744073709551615"`, as on nbb, not `-1`; check `raw-edn-u64-is-unsigned`). `browser:e2e` checks the i64's whole hex line, a double click on a loading row, and a tree that fails to render.
- **M6.5: Value Browser rendering.** After Fetch, the Value Browser shows the value as a tree of its stored entries: one row per entry with its type and a summary (a scalar or a string as itself, a collection by its count), and ▸ opens a row's children one hash at a time, each read with `client/request!` (a `get` to the same peer for a hash the page does not hold). Literals inlined in a finger-tree page are leaves. A raw/hex pane shows the chosen entry as EDN and as a hex dump of its stored bytes. New pure `dacite.examples.value-view` (`.cljc`) with checks on the JVM and nbb (`value-view-checks`); `npm run browser:e2e` opens the tree of value-a row by row. See `docs/plan/peering.md` M6.5.
- **Packaging slice 6: Safari hand run.** Jonathan ran `npx dacite` in Safari on Nov 20, 2026: an informal pass. Firefox is deferred. The library page's full read and the peer page's read cannot run against `npx dacite` yet (no catalog; the read is not served), so their token path was the check. `docs/design/packaging.md` §P5 now describes the real no-token check (`failed: no-token` with `&token=…` removed; `failed: signaling socket error (signaling-error)` on the library and peer pages) instead of a no-fragment page and a 401 the peer does not log.
- **Packaging slice 5: bundles at pack time.** `npm run build` builds every bundle (new `web:build` and `explorer:build`); `prepack` runs it and `prepublishOnly` runs the dacite tests. The todo, explorer, and library bundles are no longer committed (untracked and in `.gitignore`). `package.json` `files` lists what `npx dacite` needs, `scripts/dacite-args.mjs` included, and leaves out `js/out/`. A checkout with no Value Browser bundle exits 1 with `no app bundle: run npm run build (needs Java 21)`. CI packs, installs the tarball into an empty project, and runs `dacite:e2e` against it (`DACITE_E2E_BIN`). The peer and library pages read the `/signal` token from the fragment like the Value Browser (`dacite.examples.page-token`). Own host treats `localhost`, `127.0.0.1`, and `[::1]` as one host. A new data dir's parents keep the default mode; the platform default data dir and `run/` are tightened to 0700 on POSIX when we own them; a `--store` dir is never chmodded. Reuse matches stores by real path. See `docs/design/packaging.md` slice 5.
- **Packaging slice 4: port reuse.** The server answers `GET /dacite/version` with `{"dacite": "<package version>", "proto": 1, "pid": <pid>}` (Host-checked, no token, no CORS headers). A peer writes `<data dir>/run/<port>.json` (its URL, token, pid, store, and value; atomic, mode 0600 on POSIX) and removes it on a clean exit when it is still its own. `npx dacite` on a taken port probes `/dacite/version`: our peer, same version and same store, prints the URL from its run file and exits 0; another version, another program, another store, or a missing or stale run file (dead pid, or not the pid on the port) exits 1 saying which. On POSIX the data dir and `run/` are created mode 0700; a `--store` dir is left alone. New `dacite.cli.run`. Tests in `npm run dacite:server-test`, `npm run dacite:store-test` (`dacite.cli.run-checks`), and `npm run dacite:e2e`. See `docs/design/packaging.md` §P2.

- **Packaging slice 3: a persistent store.** `npx dacite` keeps its store in `<data dir>/store`: `DACITE_HOME`, else macOS `~/Library/Application Support/Dacite`, Linux `${XDG_DATA_HOME:-~/.local/share}/dacite`, Windows `%LOCALAPPDATA%\Dacite`. `--store <dir>` picks any directory (created if missing); `--memory` keeps the old in-memory store and writes nothing; passing both is a usage error (`scripts/dacite-args.mjs`). The engine is LMDB when the optional `lmdb` loads, else the file store with a warning; the store dir records it with its store format version in `ENGINE` (one line: `lmdb 2`, LMDB data format 2 as the `lmdb` prebuilds write it, or `file 1`). A dir marked `lmdb` is refused when `lmdb` does not load; an unknown engine, another version (`store <dir> uses lmdb format 3; this dacite supports lmdb 2`), or a marker that is not `<engine> <version>` is refused. One peer per store: `LOCK` holds the pid (mode 0600 on POSIX); a live pid is refused, naming it, and a dead one is taken over with `taking over a stale LOCK from pid <pid>` (rename `LOCK.<pid>.tmp` over it, read it back). The welcome value is put once, into an empty store; the printed `value` is the root when one is set. The startup line `store <engine> <dir>` names both. New `dacite.cli.store`; `dacite.cli.peer/start!` takes `{ws, room, token, store}`. Tests: `npm run dacite:store-test` (argument parsing; the data dir from env, platform, and home; the marker and the fallback warning; `LOCK` fresh, live, `EPERM`, dead, and a lost takeover; a value kept across a restart on the file store and on LMDB) and `npm run dacite:e2e` (the default store in a temp `DACITE_HOME`, a second launch refused, a killed peer's `LOCK` taken over, and the same value fetched after the restart). See `docs/design/packaging.md` §P3.

- **Packaging slice 2: the `/signal` token.** `npx dacite` makes a per-run secret (`crypto.randomBytes(32)`, base64url) and prints the Value Browser URL with `signal`, `room`, and `token` in the fragment, which never reaches a request or a `Referer`. A `/signal` upgrade must carry the subprotocol `dacite.token.<token>` (checked with `crypto.timingSafeEqual` after Host, Origin, and the path), with or without an `Origin`; otherwise it is 401 before the relay does any work. The server answers `dacite.v1` only and sends `Referrer-Policy: no-referrer`. The Value Browser keeps the token in `sessionStorage`, strips it from the address bar, and sends it only to its own host; the nbb peer sends it too (`dacite.peer.transport/signal-protocols`). See `docs/design/packaging.md` §P1.

- **P3 cleanup.** `store/lru` keeps its recency order as a monotonic counter plus a sorted map, so a touch, an eviction, and a delete are O(log n) instead of O(n); eviction order is unchanged (check `lru-order-matches-a-model-test` against a vector model). On the JVM, a `dacite.rooted` var that does not resolve now throws `ex-info` naming the namespace to require instead of calling nil. `wire.binary/signed-from-be` asserts it gets at most 4 bytes. The peer responder decodes a frame's message once. Docs: `portable-core.md` (Word representation) re-wrapped; the durable store check says "entry count (`local-stats`)", not "key scan".

- **A raw host BigInt is an i64 (#64 follow-up).** On nbb a plain `BigInt` given where a value is taken (`v/set`, `v/map`, `v/vector`, `conj`, `assoc`, ...) threw "Cannot coerce to dacite value"; it is now an `i64` when it is -2^63..2^63 - 1, and out of range it throws `ex-info` `{:type "i64" :value "<n>" :reason :below-min | :above-max}` (`types/check-i64`, `host/min-i64`, `host/max-i64`), never wrapping and never becoming a u64. A whole Number is an `i64` too, classified with `Number.isInteger`, so one written in exponent notation (`1e21`, `1e300`) is no longer silently an `f64`; past the i64 range it throws the same way instead of wrapping. On the JVM a `BigInt` N or `BigInteger` takes the same check (it threw `IllegalArgumentException` out of range); longs are unchanged. Check `raw-host-bigints-coerce-to-i64` (JVM `dacite.value-test`, nbb `npm run value:test`).

- **nbb: an i64 is a BigInt, built or decoded (#64 follow-up).** On nbb the wire decoder read an `i64` scalar as a Number (`get-i64`), which rounds beyond 2^53, and the builder held whatever integer it was given. An `i64` entry is now a signed `BigInt` on nbb on both paths (`types/scalar-entry` with new `host/->i64`; `get-i64` returns `BigInt.asIntN(64, …)`), so a decoded i64 is `=` to the built one up to min and max i64. `realize` (and `v/native`) of an i64 is always that `BigInt` on nbb, even when it is small, so there is one representation (`types/scalar-data`); `realize` of a vector of integers is a seq of `BigInt`s. New `v/native-int` is an integer field as a native host integer for host arithmetic, indexing, and printing (a Number on nbb when it is a safe integer, else the `BigInt`; new `host/i64->native`); the lens path key, `peer/msg` literal decoding, and the examples (`config`, `event_log`, `hello`, `library`, `notes`, `sync`) use it. A `BigInt` now hashes on ClojureScript (`dacite.host` installs `-hash` for `"bigint"`; `cljs.core/hash` threw on one), so realized i64s and u64s work as set members and map keys; shared check `realized-integers-are-set-members-and-map-keys`. The EDN wire (`dacite.wire`) keeps the sign of a negative `BigInt` (`#dacite/u64 "-5"`; the JVM reader and `store.file` accept it), and `read-edn` brings an `i64` or `u64` entry or literal body to the host representation (on the JVM a u64 entry holds the word and a u64 literal body the value; `store.file` keeps its own word reader). The JVM keeps longs. The shared check `a-decoded-node-is-the-built-node` now builds ±(2^53 + 1) and min / max i64 and realizes them built and decoded; new shared check `an-i64-read-from-edn-is-the-built-i64`.

- **nbb: public counts and sizes are BigInt; u64 above 2^64 - 1 throws (#64 follow-up).** On nbb `v/count`, `coll/coll-count`, `ft/ft-count`, `ft/ft-size-bytes`, `hamt/hamt-count`, `hamt/hamt-size-bytes`, and `types/dacite-size` (every method) now return the host word they read, a `BigInt`, where they converted to a Number. The JVM still returns longs. `v/empty?` tests the word with `host/word-zero?`. New `v/native-count` is the count as a native integer (a Number on nbb) for host arithmetic and indexing; the examples (`library`, `notes`, `event_log`, `explorer`, `todo`, `config`, `hello`, and the todo and library browser pages) use it, and their own counts (`log-count`, `version-count`, explorer rows) stay native. Every u64 made from host data now throws `ex-info` on a value outside 0..2^64 - 1 (`host/max-u64`) on both hosts, whatever `*assert*` is, instead of wrapping: new `types/check-u64`, called from `types/scalar-entry`, so it covers the public constructors (`v/u64`, `scalar/u64-with-store`, `scalar/u64`), the generic `scalar-with-store "u64"`, literal materialization (`pack/materialize-literal!`), and page-body lit interning (`lit/intern-lit-item!`). The ex-data is `{:type "u64" :value "<n>" :reason :negative | :above-max | :not-an-integer}`. Decoded wire bytes cannot be out of range and are not checked. So that a literal can carry 2^64 - 1 through that check on the JVM, a u64 literal body is now its unsigned value, not the long word: `pack/literal-of` and the lit decoder give 18446744073709551615N, never -1 (nbb unchanged), and `dacite.wire` tags such a JVM BigInt `#dacite/u64` as nbb does; on the JVM its `read-edn` reads `#dacite/u64` as the unsigned value too (a BigInt N at or above 2^63), so a u64 literal read from EDN materializes (`store.file` still reads words). Shared check `max-u64-round-trips-through-edn`. Tests compare counts with `(host/word n)`.

- **Docs: measure overflow open question.** `docs/design/portable-core.md` (Word representation) records that structural sharing can make a logical `:size-bytes` or `:count` pass 2^64 while storage stays small; the options (throw, saturate, a varint for counts and sizes in wire v2; Jonathan leans toward the varint), and today's indexing limits through `host/word->long` (exact below 2^63 on the JVM, 2^53 on nbb). No code change.

- **u64: unsigned on the JVM, counts as words on nbb (#64 follow-up).** On the JVM a u64 >= 2^63 built from a BigInt was held as that BigInt but decoded as a negative long, so built and decoded were not `=`, and a decoded 2^64 - 1 realized as `-1`. A u64 entry is now a long word on both paths (`types/scalar-entry`), and `realize` gives the unsigned value (`types/scalar-data`, new `host/word->unsigned`): 18446744073709551615N, never -1. On nbb every count and byte size is now a `BigInt` host word, built and decoded: `:count` and `:size-bytes` of a collection node and of every `ft/*` and `hamt/*` measure (the u64 fields of wire-v1 other than hash words, fuse cells, and the u64 scalar, which were words already). Measures add with `host/add64`; readers that index or compare take a count through new `host/word->long`, and `v/count`, `ft-count`, `hamt-count`, and `dacite-size` still return a native integer. The JVM keeps longs. The shared check `a-decoded-node-is-the-built-node` now builds 2^64 - 1 on the JVM too, realizes it built and decoded, and checks that every count and size is a host word. No hashing was optimized.

- **nbb: one host word, built or decoded (#64).** On nbb a `hamt/bitmap` bitmap decoded from the wire was a Number where the node the library built held a `BigInt`, so `(= built decoded)` was false; a `u64` scalar was the other way round (a Number when built from a Number, a `BigInt` when decoded). The wire decoder now reads a bitmap as a host word (`host/word`; a long on the JVM, unchanged), and a `u64` scalar is stored as a host word (`dacite.value.types/scalar-entry`, used by `put-scalar!` and literal interning; new `host/->word`, modulo 2^64). On nbb `(v/realize (v/u64 ctx 0))` is now `0n`. Counts and byte sizes stay a Number there, on both sides. The per-site workarounds are gone: `peer/verify` compares a split-51 bitmap with `=` (it sent both sides through `host/word`, parity slice 7), the nbb branch of `the-wire-layout-of-a-bitmap-node`, and the u64 case of the wire round trip's `entry-canon`. New shared check `a-decoded-node-is-the-built-node` (`wire/binary_checks.cljc`, the JVM suite and `npm run wire:test`): every node of a store holding each public value, with bitmap nodes and a bitmap using chunk 31, decodes `=` to the built entry as a node payload, as a node item, and as the LMDB / IndexedDB store value. The split-51 check also verifies the node decoded from the wire. No hashing was optimized (that is a WASM / C++ kernel, later). Design note: `docs/design/portable-core.md` (Word representation).

- **Packaging slice 1: `npx dacite` on one port.** `bin/dacite.mjs` (the package `bin`; `npx dacite [--port 8790]` from a clone) binds 127.0.0.1 and serves the static app code (`examples/web` at `/app/`), WebSocket signaling at `/signal` (the room relay, now `createRelay` in `scripts/webrtc-signal-server.mjs`), and an nbb peer, `dacite.cli.peer`, that answers in a room made for the launch and holds one welcome value in memory. It prints the Value Browser URL and that value's hash. `scripts/dacite-server.mjs` checks Host on every request and upgrade and rejects a `/signal` upgrade with a foreign Origin (403). The static server (`staticHandler` in `scripts/static-server.mjs`) also checks the real path, so a symlink cannot leave the served root. `npm run dacite:server-test` and `npm run dacite:e2e` run in CI. `nbb` is now a runtime dependency. See `docs/design/packaging.md` "Slices".

- **Placeholder pages open no store.** The todo (`/app/`) and explorer (`/app/explorer/`) pages' `init!` now only shows the placeholder status and hides the controls; it no longer opens `dacite.store.browser` or sends `/root` and `/node/` requests (the old wiring is `start-http-mode!`, not called). The todo tagline and both footers no longer describe an HTTP store. The two committed bundles are rebuilt. `docs/plan/parity.md` notes that `store/browser.cljs` is the last HTTP code, kept only for these placeholders.

- **HTTP removal, slice 3: the archive and the leftovers. HTTP removal is complete.** Removed `impl/clojure/archive` (the old HTTP client, server, demo and example stack, and the archived multi-user `service.clj` and `service_test.clj`; a multi-user layer will be designed fresh) and the deps.edn note about it. The todo (`/app/`) and explorer (`/app/explorer/`) pages stay as placeholders and say "No working mode yet: this page will run over peering later."; the docs use the same line. `scripts/static-server.mjs` redirects `/app` and any directory without its trailing slash to the slash form (301, query kept) and keeps its 127.0.0.1 bind and path-traversal check; `npm run web:serve-test` checks it in CI. The committed library, todo and explorer bundles are rebuilt from current sources. `docs/plan/parity.md` ticks the archive and #65 (its flaky HTTP/3 test went in slice 2).

- **HTTP removal, slice 2: the JVM HTTP data API.** Removed: the JVM service `dacite.service`, `dacite.service.main` (the `:service` alias), `dacite.service.throttle` and `dacite.service.reveal` (`POST /reveal`); the JVM clients `dacite.store.remote` and `dacite.store.reveal` (HTTP/3) and `store/remote-rooted-store`; the Jetty server, HTTP/3, QUIC and client deps and `slf4j-nop`; `service_test`, `service/reveal_test`, `service/throttle_test` and `store/remote_test`; the HTTP tests in `pack_test` (7), `rate_limit_test` (1) and the example tests (config, sync, explorer, event log, library, including the static-index checks); the examples' `--url` modes (config, notes, event log `watch`/`contend`, sync `push`/`pull`); and the live HTTP scenarios of `dacite.bench.todo-bw`, which keeps the local encode sweep. The writer's page encoder and `accept-items!` moved from `dacite.service.reveal` to `dacite.reveal.pages`, unchanged. The library page reads over peering only: its HTTP store, `DACITE_API_BASE`, reload button and origin counters are gone. The todo (`/app/`) and explorer (`/app/explorer/`) pages, and `dacite.store.browser` that they use, are left in place with no working mode until they are deleted or ported to peering. `npm run web:serve` (`scripts/static-server.mjs`, the static server the e2e scripts now share) serves `examples/web` for hand runs. The book drops the HTTP service reference, "Same domain, local or HTTP", and the two-client tutorial. `impl/clojure/archive` is slice 3.

- **HTTP removal, slice 1: the browser origin path.** Peering is the only transport, so the browser pages no longer read an HTTP origin. Removed: `dacite.peer.origin` and `origin_test`, the JVM origins `dacite.examples.peer-origin` and `dacite.examples.library-origin` with their `:peer-origin` and `:library-origin` aliases, `library_test/origin-publishes-the-seed-library`, the peer page's origin-only mode and `origin-absent!` 404 check, and the library page's `GET /root` and origin fallback in peer mode. The library page now takes `root` in the query with `signal` and `room` (`dacite.examples.library-nbb` prints it), and a peer timeout fails the read. `npm run peer:e2e` and `npm run library:e2e` serve the pages statically and check the peer read only. `browser:test` verifies its IndexedDB value with `dacite.peer.verify` directly. The HTTP service, `store/remote`, `store/reveal`, and the examples' `--url` modes are later slices.

- **nbb parity, peer items.** `dacite.peer.items` is portable `.cljc`. A node item's bytes are `dacite.reveal/encode-page`; the JVM reveal service delegates to that and still returns the bytes it already measured. The 20 `peer_items_test` checks, and `node-items-over-a-payload-are-reported-by-default-and-throw-on-request` from `literal_limits_test`, run on the JVM and on nbb (`npm run items:test`, `peer/items_checks.cljc`). The other 33 `literal_limits_test` checks stay on the JVM.

- **Peer v1 C07 and C05.** A responder that receives `cancel` stops the stream that frame names, frees its share, and writes nothing more for it. A `cancel` for a stream that is not open is ignored, and a stream still completes when none arrives. A response stream ends at its clamped lifetime `tau · ln(peak / floor)`, the instant interest reaches the floor: the last frame is FIN, and PARTIAL when pages remain. That is the same instant the responder already dropped the stream's state (C10). At the floor the responder always sends FIN+PARTIAL on that tick: it finishes the current item even when credit runs out or the channel is over the high mark, then drops the state. A blocked channel does not extend the lifetime. JVM `flow_test` and nbb `npm run peer:test`.

- **nbb parity, LRU store.** `LruStore` keyed its map and its recency order by the hash vector. The existing `lru_test` uses small integers and passed on nbb. A real hash on nbb is a vector of BigInts: an array map holds eight, and the ninth `s-put` promotes it to a hash map and throws (`Cannot create property 'closure_uid_…' on bigint …`). Both stores call `dacite.store/mkey` (the hash vector on the JVM, the canonical hex on ClojureScript). The same checks run on the JVM (`dacite.store.lru-test`) and on nbb (`npm run lru:test`, `dacite.store.lru-checks`): the three small-integer tests, plus a nine-hash roundtrip (get, has?, delete, reset), eviction once the map has promoted, and sweep. No `IStore` method was added. Not this slice: file and LMDB.

- **`s-merge` is removed from `IStore`.** A bulk `{hash value}` merge does not fit a content-addressable store. A store is a hash-addressed bank. The public operations are `s-get`, `s-put`, `s-has?`, and `s-delete`. `s-reset` stays. Nothing outside the store layer called `s-merge`. `merge-store!` is gone. IndexedDB and LMDB (JVM and nbb) still write a batch in one transaction, as `write-batch` on that backend, not on `IStore`. Tests that seeded with `s-merge` put each pair. The in-memory checks keep the init-map keying from #50. The merge checks are gone.

- **Peering plan, Nov 10: nbb parity is the goal, and peering has two phases.** `docs/plan/peering.md` records that work through M6.4 was implicitly nbb and Clojure parity, and that this parity is now the stated goal. The first slice is done (PR #50, mem-store merge and init keying). Next is LRU store keying, then file and LMDB. Peering phase 1 is interest-based transmission over WebRTC. It is largely complete and closes with a final review, which follows this plan update. Peering phase 2 is ICE-based discovery for peer lists, after the roots layer. Demos and apps are parked until parity, including Value Browser rendering (M6.5) and the root URL (M6.6). M6.4 (PR #49) stays done. No code change.

- **nbb parity, in-memory store.** The JVM tests that seed or merge a `{hash → value}` map on `mem-store` (`mem-store-merge-test`, `mem-store-init-test`, and the layered read-through, backfill, fast-wins, has?, reads, and merge tests) now run on nbb as well (`npm run mem:test`, `dacite.store.mem-checks`). They were failing there: `s-get` looks a hash up by `mkey` (the hash vector on the JVM, the canonical hex on ClojureScript), and `s-merge` and the init map stored the pair's own key. On nbb that key is a vector of BigInts, so the later get missed. A sequence of pairs, which is how nbb passes hashes that cannot be a hash-map key, was handed to `merge` and threw. `MemStore` now stores both under `mkey`. The same eight tests still run in the JVM suite (`dacite.store.mem-test`). No `IStore` method was added. Not this slice: the LRU store (its own map still keys by the hash vector; the existing `lru_test` uses small integers and passes), file and LMDB tests, and the rest of the JVM suite.

- **M6.4 hand run:** `dacite.examples.browser-nbb` waits for Fetch with no signaling clock. The page joins the room on that click, which is after the process has printed the page URL. Relay errors (`room-full`, `role-taken`, `peer-left`, `bad-room`, a closed socket) still exit with `signaling-failed`. The default `signal-over-ws!` timeout stays 20 seconds for callers that do not pass `:timeout-ms`.

- **M6.4: paste a peer and fetch its hash.** The Value Browser is `examples/web/browser` (`dacite.examples.browser-web`). Local page: `http://127.0.0.1:8080/app/browser/` (the example server mounts `examples/web` at `/app/`). Intended public path: `dacite.io/browser`. This change does not deploy dacite.io. The field takes `dacite://<host>#urn:dacite:<hex>` and `dacite://<host>` together with `urn:dacite:<hex>`. The host is a name. The fragment is a Dacite digest with no algorithm token, and it is not sent as an HTTP path. Introduce stays the slice-3 room or a pasted answer. One peer-v1 `get` follows, under the existing interest and rate rules. Entries are verified before they are stored. The page shows the hash, the entry count, and the verification status. A second hash for the same name reuses the open channel. A hash the peer does not hold fails as `unknown-hash`. `npm run browser:e2e`. No new peer-v1 message. No `IStore` change. Rendering and roots are M6.5 and M6.6.

- **Peering plan, Nov 9: Phase 6 is the Value Browser, and origin-integrated signaling is set aside.** `docs/plan/peering.md` records the layers Jonathan stated (stores, values, peers, roots, then later layers on roots). Peering is a channel to a named peer and a fetch by hash. The next demo pastes `dacite://<peer>#urn:dacite:<hex>` (a Dacite digest; the URN carries no algorithm name), renders scalars and text, walks collections as hashes, and shows a raw pane. A root URL is the following slice. A peer list is a value at a root. The old M6.1–M6.3 (offer/answer/ICE relay, origin suggest, `/signal`) stay set aside. PR #47 at `58a3b28` is that docs-only spec and is not merged or closed by this change. No code change.

- **M5.3: the library reader loads a chapter and a plate from the nbb peer.** `dacite.examples.library-web` still uses the HTTP store. With `signal` and `room` it asks the nbb peer (`dacite.examples.library-nbb`) for the origin's root and renders that value. If the peer does not deliver before `peer-timeout`, it reads the same root from the origin. The seed catalog carries a 16×16 public-domain PNG (`seed-plate`) and the chapter page shows it. `npm run library:e2e` records origin-only against peer-assisted (round trips, bytes, time to first render) in `docs/plan/measurements.md`. No `IStore` change and no Phase 6 discovery. `tau` stays 10 s.

- **M5.2: the browser reads a value held only by the nbb peer.** The page is the WebRTC offerer and `dacite.examples.peer-nbb` is the answerer. They exchange offer, answer, and ICE through the slice-3 room relay (a shared token; no origin discovery). The browser creates `dacite-peer` in-band, which is what the nbb answerer already receives. The page requires `GET /node/{root}` to be 404, then the client verifies every item into IndexedDB and checks each reachable entry. `npm run peer:e2e` runs that in headless Chromium. Safari and Firefox are a one-time hand check, written under M5.2 in `docs/plan/peering.md`. The 4096 frame clamp stays on node-datachannel. `IStore` is unchanged.

- **`s-keys` is removed from `IStore`.** This is the follow-up after #43, not M5.2. A store is a hash-addressed bank. The public operations are `s-get`, `s-put`, `s-has?`, and `s-delete`. `s-merge` and `s-reset` stay. Nothing on the public protocol lists every hash. Garbage collection marks from a root with `s-get`, then the backend that holds the entries deletes the rest (`sweep-unmarked`) and does not return the key list. Pack skip and origin hole-finding walk from a root or use `s-has?`. A literal's nodes are the ones `materialize-literal!` wrote. IndexedDB's internal sweep still does not fill the read cache.

- **`s-snapshot` is removed from `IStore`.** This is the follow-up after M5.1, not M5.2. A content store is addressed by hash, so it no longer dumps every node as a `{hash → value}` map. `snapshot-store` is gone. `with-store` returns `[store last-value]`. `s-merge` and `s-reset` are unchanged.

- **M4.2: ack, one encode per page, a linear frame reader, a bounded IndexedDB cache, bounded reveal session state.** The responder keeps a sent-hash record (16 384, oldest first). `ack` is a hint. The root of a `get` is always sent, so a missing page is recovered by asking for that hash. The wire `forget` message (type `0x05`) is withdrawn. A reveal page is encoded once. The frame reader refuses a length past `max-item` before buffering the payload, and joins an item's bytes once. IndexedDB's read cache stays within its limit across a snapshot, touches in constant time, and does not keep misses outside `drive`. A reveal session's `:sent` and `:reveals` are capped. A responder stream is dropped by its clamped lifetime (at most about 276 s). Local `forget-pages` is unchanged.

- **CI runs the nbb suites.** `.github/workflows/test.yml` on pull requests and
  pushes to `main`: Node 20, `npm ci`, then `reveal:test`, `idb:test`,
  `peer:test`, `webrtc:test`, `lmdb:v1`, and `store:test`. Format v1 is compiled before the
  durable-store checks. The JVM suite stays local.

- **M3.3: file, LMDB and IndexedDB behind the same peer.** The nbb peer
  (`dacite.peer.link`, the responder and the client) serves the library fixture
  from `dacite.store.nbb`, `dacite.store.nbb.lmdb` and `dacite.store.idb`
  (`fake-indexeddb`). One check covers get, put, has?, snapshot, eviction and a
  write that is still there after close and reopen; a second check has a client
  with an empty store read that reopened library over the in-memory transport
  and verify every entry. No wire-protocol change. The WebRTC frame clamp stays
  4096. `npm run store:test`. LMDB format v1 is `npm run lmdb:v1` (a from-source
  compile; `npm rebuild` keeps the format-v2 prebuild, and Node loads
  `build/Release` ahead of it). `lmdb` 3.5's range method is `iterate`; the nbb
  store was calling `iterator` and could not open an environment.

- **M3.2 slice 3: thin WebSocket signaling.** `scripts/webrtc-signal-server.mjs`
  relays offer, answer, and ICE candidates between two peers that share a room
  token. A room holds one offerer and one answerer; a third socket is closed
  with `room-full`, and a duplicate role with `role-taken`. The server does not
  replace a peer that is still connected. Signals that arrive before the other
  peer are queued and flushed on join. `create-peer` takes
  `:ws {:url :room}` (`signal-over-ws!`). `scripts/webrtc-transfer.mjs` takes
  `--ws` and `--room` and still runs in-process and with `--dir` file signaling.
  `npm run webrtc:signal` starts the relay; `npm run webrtc:signal-test` checks
  the room policy and a 5 MB transfer over the room. The peer wire protocol and
  the 4096 `max-frame` clamp are unchanged. No discovery, no TURN, no
  authentication beyond the room token.

- **M3.2 slice 2: WebRTC over `node-datachannel`.** `dacite.peer.transport.webrtc`
  (nbb) implements `ITransport` with named reliable ordered data channels. In-process
  `connect-peers` for tests; `create-peer` plus `scripts/webrtc-transfer.mjs` for
  manual two-process signaling (offer/answer files, optional `--stun`). `max-frame`
  is clamped to `maxMessageSize`, then to 4096. That second cut is a known limit of
  `node-datachannel` 0.33.6: 16 KiB frames plus a full SCTP buffer caused silent
  payload corruption (hash mismatch) in our tests; 4 KiB frames with 4/1
  `bufferedAmount` marks were fine. The in-memory transport does not apply it and
  keeps 16384. Raise the clamp when upstream is fixed. On this library version
  `sendMessageBinary` returning false still queues the frame; the transfer script
  and the transport do not send it again (a retry duplicated bytes and the hash
  failed). 4/1 flow control uses `bufferedAmount`; a channel close ends the peer
  session. `open-client-channel!`
  accepts the promise WebRTC's `open-channel!` returns. `npm run webrtc:test` and
  `npm run webrtc:transfer`. Prebuilds worked on Linux x64; werift remains the
  documented fallback if they fail.

- **Fix #30: nbb `get-u32` is unsigned.** On ClojureScript, `bit-or` / `bit-shift-left`
  are 32-bit signed, so a `hamt/bitmap` with bit 31 set (chunk 31 in use) decoded as a
  negative Number and failed hash verification across peers. `get-u32` now finishes with
  `unsigned-bit-shift-right` by 0 (`>>> 0`). nbb peer test covers a 60-entry map that uses
  chunk 31. Also clarifies `dacite.peer.link`: links are keyed by peer id (one connection
  per peer for now), and a close from this side fires this side's own close callback.


- **M3.1 slice 1: `ITransport` with named channels, and an in-memory connection.**
  `dacite.peer.transport` defines a connection that opens named channels
  (`dacite-peer` for the peer protocol; `dacite-roots` reserved), each with `send!`,
  `on-message!`, `buffered-amount` and `close!`. `dacite.peer.transport.mem` is an
  in-memory connection (auto or manual delivery); `dacite.peer.link` wires a client
  or responder to a `dacite-peer` channel. The `hello`'s `max-frame` is clamped to the
  channel's `max-message-size` (`msg/clamp-hello`, an optional argument of both
  `open-session!`s), so no frame is split at the transport; the responder's 4/1 marks
  read the channel's `buffered-amount`; a channel or connection close ends the session
  (new `responder/close-session!`). No WebRTC yet (slices 2 and 3 of the plan in
  `docs/plan/peering.md`). Eight new checks, JVM and nbb.

- **M1.3c: two IndexedDB nits.** `s-reset` outside `drive` clears the in-memory cache
  before it clears the database, and reads (`s-get`, `s-has?`) made while it runs wait for
  it, so a concurrent read can no longer return a node the reset deleted. A promise
  that `store/await` abandons (the unsettled read in `with-reads`' fast path) is marked
  handled, so a later store failure does not surface as an unhandled rejection. New tests:
  a database closed under the peer rejects `:unavailable` and the peer fails that hash
  locally with `:store-failed` and keeps the session open; a read right after a reset
  sees nothing.

- **M1.3b: the IndexedDB store returns real promises outside `drive`.**
  `dacite.store.idb`'s `s-get`, `s-put`, `s-has?`, `s-delete`, `s-snapshot`, `s-merge`
  and `s-reset`, called outside `drive`, return a JavaScript promise (fulfilling with the
  node, `nil`, a boolean, the map or the store, as each method says; a failure rejects
  `:unavailable`) instead of throwing `:dacite/suspend`. A cache hit is still a settled
  promise. Inside `drive` nothing changed: it still suspends and replays, which is what
  the synchronous layers above the store (`chunk/chunked`, `rooted`, the value API,
  `IdbRooted`) need, so no existing caller changes. The peer client of M1.3 now works
  against `idb-store` with no replay adapter. Tests (`npm run idb:test`): the methods
  return unsettled promises that settle, and the peer client receives and verifies a
  whole value into IndexedDB (fake-indexeddb) and a reopened store holds every node.
  Not here: the rooted store (`idb/open`) and `dacite.store.browser` (HTTP) still
  suspend and need `drive`.
- **M1.3: the peer chains on store promises.** New portable `dacite.store.chain`
  (`then`, `guard`, `each`, `with-reads`, `store-op`, `native`, a small `Deferred`):
  `dacite.peer.client`, `.responder` and `.verify` no longer unwrap store calls with
  `store/await`, which only works on a promise that has already settled, so a store
  that settles later (a `CompletableFuture`, a `js/Promise`) works too. A step is the
  plain value when the store answered at once, which is always so for `mem-store`
  (nothing changes for a caller), or a `Deferred` (`chain/native` makes a host promise
  of it). The client does one thing at a time (a frame, `request!`, `close-session!`):
  one that arrives while an earlier one waits for the store is queued, so items are
  verified and stored in the order they arrive and a bad one is never put. A store call
  that fails (a put refused for quota) is not a bad entry: that hash fails locally
  (`client/failed`), its stream is closed on this side, and the session lives. The
  responder reads through `chain/with-reads` (a late store costs a couple of passes of
  the synchronous reveal walk), and answers `error internal` on that stream when the
  store cannot be read. No protocol change. `store/await` now says `:reason :not-settled`
  for an unsettled promise. Tests: `async_checks.cljc` (the 28 M1.2 client and flow checks
  again over a store that settles late, three new checks, and a host-promise store; JVM
  and nbb). Not here: the real IndexedDB store, which still suspends and replays through
  `drive`; async pack, HTTP and reveal-service; M4.1.
- **M1.2 slice 2: rates, flow control, token buckets, the read-only rule and
  protocol violations.** New portable `dacite.peer.rates` (C01 split by interest,
  C02 redistribution above `send-max` caps, C03 session rate, C45 `recv-max`),
  `dacite.peer.bucket` (a pure token bucket) and `dacite.peer.responder` (a sans-I/O
  answering side: paces each session at `min(send-max, latest recv-max)` split by
  interest, never writes into a channel holding 4 frames until it is down to 1,
  gives a blocked stream no share and at most one frame of credit, limits `get`s
  with a bucket per session (`rate-limited`, the session lives), answers from its
  own store only, and ends the session on a protocol violation). The client
  (`dacite.peer.client`) now says `hello`, waits for the peer's before it asks,
  sets each `get`'s `recv-max` to the peer's C01/C02 share (C45, relaxed: the other
  peers' older `recv-max`s are not subtracted, so a new peer starts at its fair
  share and the client can be over `R_max` until the others' next `get` or until
  their interest decays, the accepted gap of option A; `default-recv-max` is gone), never sends a `get` to a peer whose
  bucket is empty (C41, `tick!` sends the waiting ones), ends the session on a
  protocol violation (a frame before `hello`, a second `hello`, a malformed frame, an
  item for a stream it never opened: C16, C35; an item for a closed stream is ignored),
  and caches per session what it verified, with the entry it stored, so `have?` does not recompute it (the cache is checked against the store and dropped when the session ends). A new
  option `:now` and `tick!` carry the clock. Tests: `flow_checks.cljc` (14 checks, JVM
  and nbb). Deferred to M4: interest ending a stream at its floor (C05 to C12),
  `cancel`, `ack` and `forget` (the responder ignores them), literal items from the
  responder (it sends node items).
- **M1.2 slice 1: verify before store, a bad item ends the session, and its
  streams are re-asked.** New portable `dacite.peer.verify` (the checks and the
  receiver of `dacite.peer.items`, moved to `.cljc`; `items` re-exports them) and
  `dacite.peer.client` (a sans-I/O requesting side: per-session stream tables and
  receivers, no item reaches the store except through `accept-item!`, a
  verification failure sends a fatal `bad-entry` on stream 0, closes that session
  and re-asks its outstanding hashes of another peer; other sessions are not
  touched). Spec C13, C14, C15 and C27 to C31 and C33 now have tests, which run
  on the JVM (`client_test.clj`) and on nbb (`npm run peer:test`), including a
  lying-peer and honest-peer integration test. `dacite.reveal/page-order` no longer
  throws on nbb for a value of more than eight pages (it keyed a persistent set by
  vectors of BigInts, which `hash` cannot take; it keys by hex now). Flow control,
  token buckets and the read-only rule are slice 2.
  A collection header another session stored but has not checked no longer stands
  in for this session's copy: each session stores, tracks and checks its own
  (`accept-item!` no longer skips an already stored header; `verify/checked?`
  asks whether a header matches its root; a session giving up removes only its own
  copy), so a liar's early header cannot leave a hash unserved. The client and
  verify code call the store synchronously: mem-store only, until async store
  calls land before the browser peer.
- **Rename: peer message 0x05 `release` is now `forget`** (fixture `forget`,
  `dacite.reveal/forget-pages`), so "release" no longer also means `cancel`.
  Same type id; draft wire, no version bump.
- **`get` carries a required `recv-max`** (bytes per second, at least 1): the
  latest `get` on a session sets the responder's budget for it (spec C03). New
  fixtures `reject-get-recv-max-zero` and `reject-get-missing-recv-max`; the `get`
  fixtures are regenerated with the field. Draft wire, no version bump.
- **M1.2 spec: peer policy rules and the conformance list.**
  `docs/spec/peer-v1.md` gains section 12 (policy rules) and section 13 (44 numbered
  rules, C01 to C45 with C04 withdrawn: 41 MUSTs and 3 SHOULDs, each mapped to a
  planned test, suite and milestone), and `docs/plan/peering.md` marks open
  question 2 answered and 1, 3 and 4 deferred. Decided by Jonathan on Nov 4: one
  shared `R_max` split by interest across all peers, each peer's send max as a cap
  with the unused share redistributed; rate control by `recv-max` in each `get`
  (option A, no `rate` message; a stale `recv-max` is a known, accepted gap, and a client SHOULD send each new `get` the peer's current share, C45: relaxed on Nov 4 in M1.2 slice 2 review, so the gap stays); a
  stream's life is its decaying interest (no idle timeout, `cancel` optional,
  renewal is a new request); the sent-hash record is an optimization only (16 384
  hashes); a deterministic reveal order (breadth-first by level, a fixed order within a level; the stochastic shuffle and a bloom-filter record are deferred until a working peering demo); `bufferedAmount` marks of 4 and 1 frames;
  clamps on `floor`, `tau` and `peak` that bound a stream's life to about 276 s; a
  cap of 64 open streams; the read-only rule; token buckets (20 a second, burst
  40); and the deferrals; then the C01 split formula, C13 (any verification failure
  ends the session), C16 (session end on a protocol violation), C20 and C23 (root
  always sent, `ack` as a hint), C26 and the verification MUSTs C27 to C33. Every
  numbered rule is Decided or Existing.
- **Fix #17: the `ref->state` cache is a bounded LRU.** It used to empty itself
  wholesale at 65,536 entries, dropping every hot ref at once. It is now
  `dacite.cache/lru` (portable `.cljc`: a `LinkedHashMap` in access order behind
  a lock on the JVM, a `Map` on nbb), same 65,536 limit, evicting the least
  recently used entry one at a time. Hashes are unchanged. Memoizing the fuse of
  a node's children was benchmarked and not kept, and the cache itself was
  benchmarked against no cache (on the JVM, no cache is 1.25x to 1.6x slower on
  the vector, conj, rebuild and overflow rows; roadmap, `docs/design/fuse-sl2.md`).
  About 0.8 KB per entry, so a full cache is about 50 MB of JVM heap; one lock
  covers reads too, so threads serialize on it (issue #20). Browser bundles are
  rebuilt (cache busters api-13, explorer-27, library-15).
- **Fix #16: a string is a sequence of code points, on every host; a lone
  surrogate is refused.** A string was walked as UTF-16 code units on the JVM and on
  nbb, so an emoji (U+1F600) was two elements, two lone surrogates, which the JVM
  encoded as `?` and a JS `TextEncoder` as U+FFFD: the same string was two different
  values on the two hosts (BMP text agreed, which is why no vector caught it). Now
  `count`, `nth`, `slice`, `remove-nth`, page and run counts, and the `n` of a
  `run` of `char` on the wire are in **code points**; the hash of `a😀b` is one
  value on the JVM, nbb and in the browser. Design, with the lone-surrogate
  decision and its reasons: `docs/design/text-code-points.md`; the rule in
  `docs/spec/wire-v1.md` ("Text") and the book (03 values).
  - **A lone surrogate throws** `ex-info` with `:reason :lone-surrogate` (`:index`,
    `:code-unit`), the same on both hosts: building a `string` or `char` from it,
    `host/utf8-bytes`, and the size functions. It is not turned into `?` or U+FFFD,
    because that silently changes the text (and is not injective: `"\uD83D"` and
    `"\uFFFD"` would be one value) and UTF-8, the wire format, has no form for it.
    Repair text first (JS: `toWellFormed()`).
  - **Malformed UTF-8 is a decode error** (`:reason :invalid-utf8`) instead of
    becoming U+FFFD (wire-v1 already said so; the code did not do it). A `char` that
    decodes to other than one code point is `:bad-char`. A leading U+FEFF is text:
    `TextDecoder` used to drop it on nbb and in the browser (`ignoreBOM` is now set, here and
    in the browser store's HTTP bodies).
  - **Pages hold whole code points.** `chunk-run` and `split-body-at` cut at
    code point boundaries and count each character's 1 to 4 UTF-8 bytes against the
    budget (the old code could cut between the halves of a pair). `lit/utf8-len-upper`
    is gone: with no split pairs, `lit/utf8-len` is the exact size.
  - **Host forms.** On the JVM a character outside the BMP is a one-code-point
    `String` (a `Character` has 16 bits), a BMP character is still a `char`, and
    `(v/char ctx s)` takes either; in ClojureScript every character is a
    one-code-point string. `DaciteString`'s `CharSequence` indexes code points like
    `count`; `charAt` of a non-BMP character throws `:non-bmp-char`.
    `dacite.host` gets `cp-count`, `cp-offset`, `cp-subs`, `chars-of`, `char-at`,
    `code-point-at`, `code-point->char`, `one-char?`, `lone-surrogate-index` and
    `check-text!`.
  - **Hashes.** The hashes of BMP-only strings and chars are unchanged on both
    hosts. A string with a character outside the BMP changes on **both**: the JVM
    hashed `?` per half, nbb U+FFFD per half; now they agree. No wire or
    store-format version bump (draft, no values in the wild, as for #12 and #14).
  - **Page layout of non-ASCII BMP text changes on nbb** (hashes do not: a hash
    does not depend on paging). nbb paged such text wrongly before: it sized a
    character through `(utf8-len (nth s i))`, which saw no character on
    ClojureScript, so 3-byte CJK text was cut at 192 bytes (64 characters) per page
    against a 74-byte budget. It now cuts at the budget as the JVM does (21
    characters), so pages nbb wrote before differ in layout from pages it writes
    now, for the same values. The JVM's layout of BMP text is unchanged.
  - **Speed.** `count` and `nth` inside a page use `String.codePointCount` and
    `offsetByCodePoints` on the JVM, and on JS skip the scan for a page with no
    surrogate, so `nth` and `slice` on BMP text are as fast as before this change
    (200,000 characters, JVM: ASCII `nth` x 2,000 243 -> 60 ms, `slice` x 200 9.6 -> 2.7 s;
    mixed BMP 139 -> 81 ms and 8.1 -> 2.8 s; main: 59 ms and 2.7 s). No hash changes.
  - **Messages.** `msg/problems` reports a lone surrogate in a string field
    ("not valid Unicode") and `msg/cut-text` (so the encoder, for free text)
    replaces it with U+FFFD, instead of throwing while a sender reports another
    error. The browser store decodes HTTP bodies with a strict `TextDecoder`
    (`fatal`, `ignoreBOM`), as `host/utf8-decode` does.
  - **Tests and fixtures.** `fixtures/fuse-sl2/vectors.edn` gets `:strings` (emoji,
    mixed BMP and non-BMP, a BOM, the highest code point, and five strings whose
    page ends inside non-BMP characters), non-BMP chars in `:scalars`, `:utf8`,
    `:invalid-utf8` and `:rejected-strings` (lone surrogates), checked by the JVM
    (`unicode_test`), nbb (`npm run peer:test`, 0.2 s) and `reference.py` (which
    computes the string hashes from the code points on its own).
    `dacite.string-vectors/problems` is the shared checker. `unicode_test` also pages
    one text at ten page budgets and checks `count`, `nth`, `slice` against the
    JDK's `codePoints`, cuts a run of 4-byte characters at every offset, and checks
    the wire. The `utf8-len` property now generates code points (not raw UTF-16
    units); the `utf8-len-upper` test became a test that runs cut at code points add
    up. Browser bundles are rebuilt (cache busters api-10, explorer-24, library-12).
- **Fix #14: the fuse is a product in SL(2, F_p) (hash version 2, store format 2).**
  The old fuse (a 4x4 unitriangular matrix over Z/2^64) is a nilpotent group, so
  collisions come in families: for any `a`, `b`, `x`, `y`, `z`, the sequences
  `x a b y b a z` and `x b a y a b z` had one hash. A state is now a 2x2 matrix
  over F_p with determinant 1, with a **256-bit prime**
  p = 75509794529310452520362503714625764980405239500720831432010267419866053829067
  (p - 1 = 2 * 3 * a 253-bit prime; p + 1 = 2^2 * a 254-bit prime; found by
  `fixtures/fuse-sl2/find_prime.py`). The design, with the prime, both
  factorizations, how to verify them, the security analysis and the reasons, is
  `docs/design/fuse-sl2.md`.
  - **Security: the margin is about 2^128, one attack, no proof.** Words in the
    upper-triangular subgroup collide by a birthday search at about
    60 * sqrt(p) multiplications (found and measured by Grok Bot in the review
    of this change at 2^20 to 2^32; 2^36 and 2^40 added here), not the ~p of the
    subgroup search this change first measured: a 127-bit prime would have given
    only ~2^70. So p is 256 bits (~2^134 for this attack; the 32-byte ref is
    bounded by 2^128). `fixtures/fuse-sl2/attack/` has the code and numbers;
    `small-prime-collision.edn` is a 36-bit collision that `hash_test` replays.
    **An outside cryptographic review is required before Dacite trusts hashes
    from untrusted peers** (roadmap, "Review gate").
  - **Every value hash changes.** The 256 byte generators are SL(2, F_p)
    matrices derived from the old byte table's seeds (label
    `dacite/fuse-sl2/v2`), each of order at least 2^252 (exact test,
    `dacite.sl2-table`). A ref is still 32 bytes: the digest
    `a xor rotl64(b) xor rotl128(c) xor rotl192(d)` of the state's four 256-bit
    cells. A ref enters a fuse as the product of the generators of its 32 bytes
    (`ref->state`, memoized in a bounded LRU of 65,536 entries; it was first emptied
    wholesale when full, issue #17). `value_hash = digest(fuse(type_state, data_state))`. A HAMT bitmap
    node is `digest(fuse(fuse(type_state, elements_fuse), fuse_bytes(bitmap_be8 ++ [split])))`.
    The low-entropy guard is gone (nothing to guard: `A^n` is the identity only
    at a multiple of the order, above 2^252).
  - **A measure keeps its full 128-byte state** (`elements-fuse`): on the wire a
    measure is **144 bytes** (was 48). A receiver checks each cell is below p and
    the determinant is 1; otherwise the decoder throws an ex-info with
    `:reason :bad-state` (message "bad fuse state"), and the peer item reader
    reports `bad-entry` with `:detail :bad-state`. A writer handed an invalid
    state throws `:reason :invalid-state`. Refs, stores, the HAMT key hash and hex
    are unchanged in shape (32 bytes).
  - **Versions.** `dacite.hash/hash-version` 2; `dacite.store/store-format` 2: a
    store written under 1 is refused, never read with wrong addresses. The wire
    chunk `version` and the `hello` versions are **not** bumped (draft; no values
    in the wild, as for #12): the format did change, and the first release with
    users must bump them.
  - **Portable, behind one boundary.** The kernel is five hex-in, hex-out
    functions (`dacite.hash/kernel`: `:state-mul`, `:bytes->state`,
    `:ref->state`, `:state->ref`, `:state-valid?`), built on `sl2-mul`,
    `sl2-inverse`, `sl2-valid?`, `sl2->bytes` and `sl2-digest-words` in
    `dacite.host` (`BigInteger` on the JVM, `BigInt` on nbb and in the browser
    bundles); nothing else reads a cell, so a WASM or native implementation can
    replace the arithmetic. `fixtures/fuse-sl2/vectors.edn` `:kernel` tests
    exactly that boundary (101 answers, also recomputed by `reference.py`;
    `dacite.kernel-vectors/problems` runs them on any implementation). Reduction
    is the host's `mod`; a Montgomery reference (R = 2^264) is in the tests and
    was not benchmarked.
  - **Cost (measured end to end, one core, this box; the first draft's "as
    fast" was wrong).** Building a value and hashing it, JVM, main -> 256-bit:
    3,000-entry map 186 -> 595 ms; 10,000-element vector 199 -> 598 ms; 100,000-char
    string 53 -> 180 ms; 500 KB blob 69 -> 687 ms; 500 assocs on a 1,000-entry
    map 77 -> 260 ms. nbb is about the same as main for collections (6.2 -> 6.5 s
    for the map) and faster for the blob (3.5 -> 1.3 s). A blob costs 1.01
    products per byte: `ft-from-run` used to measure every page twice (2.03),
    and `as-node!` and `as-digit!` now reuse the measure the page holds. A fuse step is about 1.7 us on the JVM and 1.9 us
    on nbb. An element of a sequence costs 31 products. The harness is
    `impl/clojure/dev/bench_ops.cljc`; the table is in the design doc. The JVM
    suite takes about 65 s (main: 46 s).
  - **Tests and fixtures.** The #14 collisions, through values and refs; the
    36-bit Borel collision; every string of length 0 to 5 over `abcde` distinct;
    the digits 0000 to 9999 distinct; associativity, identity and inverse; a run
    of one element squared to 2^40 against the identity and every shorter run;
    `A^n = I` only at a multiple of the order; the digest; state validation; the
    kernel boundary; the prime and both factorizations; `:bad-state` at the wire
    decoder, in a serialized measure, in the peer item reader and on nbb.
    `fixtures/fuse-sl2/reference.py` re-derives the table and checks every
    vector in pure Python. The wire (79 cases) and peer (51 cases) fixtures are
    regenerated; the HAMT test keys and the telescoped-bitmap fixture keys changed
    because their colliding hash groups moved; the 3000-char string series is rebuilt at
    1 KiB pages (a 4 KiB page holds it in one). The leaf-budget pins in
    `literal_limits_test` are new hashes, checked at both budgets; the property
    tests there run 10 samples per frame size (was 30) to stay near 3 s. Browser
    bundles are rebuilt (cache busters api-9, explorer-23, library-11).
- **Fix #12: a telescoping HAMT (peer-v1 wire change).** Keys whose hashes share
  their first 5-bit chunks made a chain of one-child `hamt/bitmap` nodes holding
  the same entries; two nodes of a chain with the same chunk had one hash, so a
  node was its own child. Now no bitmap node has one child, and each stores
  `split`, the index (0..51) of the hash chunk it branches on: the first chunk
  at which its keys differ. The shape is canonical: a node is the HAMT of its
  own key set, whatever the history of `assoc` and `dissoc` and whichever map
  holds it: the shape is a function of the key set, and equal entries (the same
  keys with the same values) give byte-identical nodes. `assoc` branches
  directly where two keys first differ; `dissoc` replaces a node left with one
  child by that child. Lookup reads chunk `split` at each node and compares the
  whole key hash at an entry. Two keys with one 256-bit hash are treated as one key (no
  collision bucket); distinct hashes differ at a chunk 0..51, so the last chunk
  is a split like any other. (An earlier commit on this branch folded the child's
  hash into one-child nodes; that is removed.)
  - **The bug hit ordinary data, not only forged hashes.** On the old code 1,142
    sequential i64 keys from 89891 gave a map whose `count` was right but whose
    `get` lost 2 keys and whose `seq` overflowed the stack, and a 4-key set
    (9422, 19429, 22349, 25338) had a different hash for each insertion order and
    `get` found none of the 4.
  - **Value hashes of correct maps do not change.** A map's hash is the fuse of
    its entries in key-hash order, not of the tree. Checked against main
    (`d1a0455`) on 20 maps of 1 to 2,000 string and i64 keys: 20 of 20 equal.
    A map the bug corrupted can change: the 4-key set had one hash per insertion
    order on main and has one hash now, equal to neither. The 1,142-key map
    kept its value hash (only its tree was corrupt, its fuse was not).
  - **Every `hamt/bitmap` node hash changes.** It is now
    `fuse(node_hash(type, elements_fuse), fuse_bytes(bitmap_be8 ++ [split]))`. In
    the same 20 maps no bitmap node kept its hash (entries, scalars and value
    hashes did). A map's root node hash changes, so a stored map's node
    addresses change. Maps of 500 or more keys have about 0.3 to 0.7% fewer
    nodes (the removed one-child nodes).
  - **Wire bytes change: `hamt/bitmap` gains one byte.** The layout is
    `measure, bitmap u32, split u8, n u8, children Hash32 x n` (was
    `measure, bitmap u32, n u8, children`); an item with two children is 157
    bytes, was 156. A receiver checks the hash, `split` in 0..51 and
    `n >= 2` with `n = popcount(bitmap)` (at split 51, exactly bits 0 and 16),
    and, for an entry, `key-hash = key-ref`, from the node's own bytes
    (`bad-hash` or `bad-entry`). The rule that a child's split is greater than
    its parent's is checked when the tree is walked (`bad-hamt-node`), not when
    nodes arrive: a node does not know its parent. Every other node and every value hash is as
    before. An old peer and a new peer reject each other's bitmap nodes;
    peer-v1 is a draft.
  - **Persisted stores carry a format tag.** One constant,
    `dacite.store/store-format` (1), is written when a file, LMDB or IndexedDB store
    is created and checked when it opens: file `{base}/FORMAT`; LMDB meta key
    `format`; IndexedDB `meta` key `format` (written in the schema upgrade). A store
    with nodes and no tag (an older build's), or another number, is refused with
    `ex-data {:reason :store-format-mismatch :expected :found :where}` instead of
    failing a node-hash check; rebuild it from its source data (a store the bug
    corrupted keeps its cyclic nodes). The wire and `hello` versions are not
    bumped (draft). An older file store's bitmap nodes lack `:split`; an older
    LMDB or IndexedDB store holds the old byte layout.
  - Every `hamt/bitmap` literal now round-trips to its own hash, so an inner
    HAMT node no longer falls back to a node item for that reason.
  - Tests (store tags: new store tagged, reopen passes, untagged and wrong-version
    refused, on the JVM and in the idb suite): forged-chunk pairs `[1 1 2]/[1 1 3]` and `[1 2 1 4]/[1 2 1 5]`, the
    issue's repro, a property over assoc/dissoc histories (same key set, same
    root bytes and node set; no node ever stored with one child), the last-chunk
    case, tampered `split`, bitmap and shape, a forged store with splits out of
    order, and a wire fixture (`chunk-node-hamt-bitmap-telescoped`).
- **`pack/default-budget` is 4 KiB** (the leaf page size; HTTP and peers), tested
  `(>= default-budget lit/page-budget)`. Durable stores (file, LMDB,
  IndexedDB) keep 1 KiB as `chunk/durable-budget`, a constant of their own.
- **M1.1a: page and literal sizes (PR #9, Fixes #8).** A leaf page is 4 KiB
  (`lit/page-budget`), counted in wire bytes: a string or blob its length + 5,
  other single elements their body and a tag, a run or repeat its header
  (never below the wire size). A literal is at most one frame payload; a blob
  inside a literal page body now works (#8); a string or blob is read inside
  its page (`v/nth` touches one element); `encode-value` caches a literal per
  hash and cap, reports node items over one frame (`:oversized`), and
  `frame/min-max-frame` is 8192. Page building is linear (`lit/append-item`,
  an incremental page size kept per thread, an allocation-free `lit/utf8-len`),
  and encoding a 100 KB blob takes 2 s, not 107 s. Value hashes do not change.
- **M1.1b: a node bound replaces the literal gate.** `dacite.store.bound` bounds
  the wire size of a node's literal from the node alone (a sum with no run or
  repeat compression, kept in memory per call; never stored, sent or hashed).
  A literal is built only when its bound is at or under the cap, and then it
  fits. `pack/literal-gate` is gone. Value hashes do not change.
- **Peer protocol v1 draft (M1.1)** — `docs/spec/peer-v1.md`. Every peer
  message is a small Dacite value: a control message is the wire-v1
  literal of a string-keyed map, with no item header, hash or store
  entry. A 6-byte frame envelope adds a message type, flags and a u32
  stream id that the requester picks and that is never the hash (the
  protocol side of N1). Frames are at most 16 KiB, the RFC 8831 limit
  for senders without message interleaving. An item stream is wire-v1
  items packed whole into frames: a node item, or a literal when that
  is shorter and fits one frame payload (16 378 bytes), so a literal
  never spans frames. Every item is verified from its own bytes and
  nothing waits for a child (`dacite.peer.items`). Messages: `hello`,
  `get`, `item-stream`, `ack`, `release`, `cancel`, `error`.
  Senders cut free text to 256 UTF-8 bytes (`msg/cut-text`); integers are
  within ±(2^53 − 1) on both hosts; `msg/negotiate` combines two `hello`
  values. A collection header goes first, is stored on arrival, and has its
  hash, count and size recomputed when its root arrives (a bare-leaf root
  included). v1 assumes good actors: branch nodes are not bound to their
  children (spec section 11).
- **Tests:** no test over about 3 s without a `JUSTIFICATION` comment (`CONTRIBUTING.md`, `dev/time_tests.clj`); `pack/host-string` walks leaves once (the JVM suite: about 261 s to about 45 s).
  `dacite.peer.frame` and `dacite.peer.msg` are portable `.cljc`.
  `fixtures/peer-v1/` holds 50 golden cases made by the real encoder
  (`clojure -M:dev -m gen-peer-fixtures`), checked on the JVM and on nbb
  (`npm run peer:test`). New public helpers: `bin/item-header`,
  `ft/page-body-measure`.
- **Reveal order and interest** — `dacite.reveal` names the pages a default
  reveal would send, and the share of the ceiling each open reveal gets.
  The share is `R_max * I / max(peak, sum I)`. Above one peak the shares
  fill the ceiling. At one peak and below, the clock integrates the
  exponential, so a lone reveal decays from the open. Below the floor a
  reveal pauses. Cancel drops its share at once and removes the reveal.
  A session clock spends those shares in wire-item bytes, one whole page
  at a time, and reads the next page when it is about to be sent.
  Offering a page does not hold it. `ack-pages` records the hold, and
  `release-pages` queues a reset or evicted page again. A hash already
  held, or still offered, is skipped. Asking for a hash still open
  resumes the pages the client does not hold and restarts that clock at
  the peak. Credit already earned stays.
- **Reveal stream** — `POST /reveal` on the Jetty handler, over HTTP/3
  and HTTP/1.1. The body is EDN `{:hash "<64 hex>"}`. The response is
  `application/vnd.dacite.item-stream.v1`: concatenated wire-v1 node
  items, no chunk envelope, and no `Content-Length`. One connection
  keeps one `dacite.reveal` session. On HTTP/3 that connection is the
  QUIC session, not the request stream. A stream that finishes
  acknowledges the pages it wrote. A stream that fails cancels the
  reveal and releases those offers. There is no client ack or release
  message yet. `remote-store` opts into the stream with `:reveal` and
  keeps one HTTP/3 connection; the default read is still pack
  `GET /node/{hex}`. A second POST on that connection, while the
  first response is still open, is a focused child: the parent stays
  open, and a hash either stream has offered is not sent again.
  `GET /events` stays up while that parent and child are both open.
  A second POST for a hash that is already open waits on that reveal
  and does not replace the stream that is writing it. A focused read
  waits for pages still in flight on another reveal of that connection. A reveal that
  pauses, or that cannot cover its next page, ends the response and
  stays open so a later request resumes. That re-ask keeps credit
  already earned and the remainder of the clock it replaces, so a page
  larger than one budget is covered across asks. The 20 second bound is
  idle time with no new page. A lone decay can send at most `r-max * tau`
  bytes; the default `tau` is `1.0e6`.
  `peak`, `tau`, `floor`, and `r-max` are server
  placeholders. A missing hash is 404. A malformed body is 400.
- **IndexedDB store** — `dacite.store.idb` is a page-local dictionary.
  `idb-store` is the content store. `open` is a rooted store with the
  same pack-literal flush as `s/file`. Methods suspend until IndexedDB
  completes, and `drive` replays the operation. `s-merge` writes its
  batch in one transaction. The cache keeps a bounded number of nodes
  (1024 by default; `{:cache-limit 0}` does not evict). A hit stays
  until it is the oldest past that limit. A miss is remembered only for
  the current `drive`, so the next drive sees a put from another tab or
  worker. One browser `drive` covers this store and HTTP together, so
  the page can put IndexedDB in front of the remote store.
- **Asynchronous `IStore`** — every store method returns a promise.
  `s-get` fulfills with nil when the hash is absent. A required read
  fails as `:missing`. A store that cannot answer rejects as
  `:unavailable`. The JVM and babashka block inside `await`, so
  `v/nth`, `v/get`, `v/conj`, and `v/seq` still return values there.
  ClojureScript walks still replay through `drive`.
- **HTTP/3 server** — `dacite.service` is Jetty. Cleartext HTTP/1.1 is
  still `base-url`. HTTP/3 listens on UDP at that same port number and
  responses carry `Alt-Svc: h3=":<port>"`. The certificate is a local
  self-signed keystore (`localhost` and `127.0.0.1`). Pack GET still
  sends `Content-Length`. Java 21's `HttpClient` has no `HTTP_3`.
- **Browser `fetch`** — `dacite.store.browser` no longer uses synchronous
  XHR. `drive` runs a value op, reads `response.body` as bytes arrive, and
  reruns the op against the cached exchange. Todo, explorer, and library
  call `drive`, so a miss does not block the tab. Pack decode still waits
  for the full Content-Length body.
- **1k literal pages** — `ft/digit` and `ft/node` are pages of about
  1,024 payload bytes: a sequence literal (`run` / `repeat` / nested
  lits / `ref`) of the direct children. Collection value hashes are
  unchanged (`elements_fuse` of the logical leaves). Strings and blobs
  pack a book without one store entry per character. Wire-v1: nested
  `ref` (`0x52`); packed digit/node nodes use `n = 0` plus a Lit body.
  A u8 run payload is a copied byte buffer, measured by fusing the 256
  `u8` scalar hashes in place.
- **`s/lens`** — a lens over a rooted store at a path. Same `root` /
  `cas-root!` / `v/root` API; the document cell is unchanged. Client
  convenience (hygiene in one process), not an HTTP path. `path` is a
  Dacite vector of keys (or a host seq). Empty path is the original
  store. Nested lenses concatenate. Over `s/remote` the lens still
  CASes the document hash.

## [0.2.0-alpha] — 2026-09-14

### Public API (breaking, alpha)

- One constructor family: `(v/vector ctx …)`, `(v/map ctx …)`, `(v/i64 ctx n)`,
  … — context is a store, `v/root`, or another value. Dropped `*-via`,
  `*-with-store`, and implicit `*store*` constructors.
- `v/type` and `v/hash` replace `v/value-type` and `v/dacite-hash`.
- Root handle: `v/root`, `v/deref`, `v/swap!`, `v/cas!`, `v/swap-info!`,
  `v/add-watch`. Dropped `ref-` prefix and `ref-reset!`.
- Dropped `v/as-str` (use `v/native`). `dac->clj` / `clj->dac` stay on
  `dacite.convert`, not `dacite.value`.
- Application stores are rooted: `s/mem`, `s/file`, `s/lmdb`, `s/remote`.
  Apps should not call `IStore` (`s-get`, `s-snapshot`, …).
- Removed `dacite.core` and the `dacite.value.api` alias. Require
  `dacite.value` + `dacite.store` only.
- Examples live in `impl/clojure/src/dacite/examples/` (compiled and tested
  with the library). They open stores with `s/mem` / `s/file` / `s/lmdb` /
  `s/remote`.
- `v/slice` replaces `v/subvec`: `[start, end)` of a vector, string, or
  blob, same type, shared leaves.
- **`dacite.examples.library`** — public-domain catalog: `epubs` / `books`
  sets (tables), `indexes.title` vector (sorted records). Display pages use
  `v/nth` per character (not `v/slice` of the reading string); shelf uses
  `v/slice` on the title index. Duplicate file ingest is identity.
  Browser reader at `/app/library/` (shelf → TOC → page).
- **`dacite.store.chunk`** — persist pack Layer-1 items (`encode-reachable`
  at budget 1024) in an inner store; hydrate on `s-get`. **Default for
  `s/file` and `s/lmdb`:** constructors write an overlay; root commit
  flushes pack items. Raw `file-store` / `lmdb-store` stay exploded.
  Seed catalog flushes to 48 entries vs ~365 live exploded.
- **`dacite.bench.library-storage`** — file + LMDB size of the seed catalog
  (`snapshot` / `gc-live` / pack-literal flush). Fair live-vs-chunked ratio
  is ~16× on file data and ~15× on LMDB used pages; the ~380× file figure
  is snapshot debris + hex names. `clojure -M:library-storage`.

### Documentation

- Book inverted for app authors: [The Dacite way](docs/book/the-dacite-way.md)
  and [Anatomy of a Dacite app](docs/book/building/anatomy.md) lead;
  tutorials teach patterns; cookbook; chapters 1–4 plus pack/HTTP are
  How it works / reference. Roadmap (2026-08-31): then hold for a real app.

### Value explorer

- **`dacite.examples.explorer`** — web tree of the current rooted-store
  root. Expand/collapse vector, map, and set; strings/blobs are truncated
  leaves. Empty root CAS-seeds a type gallery; an existing root is
  browsed as-is.
- `GET /app/explorer/` (todo stays at `/app/`). Directories under `/app/`
  serve `index.html`.
- Browser explorer uses the same pack-filled `GET /node` as todo
  (realized literals, write-back cache). Values are walked locally;
  HTTP ships neighborhood *data*.
- Browser ClojureScript does not re-export `v/scalar` / `v/root`
  (they smash the `dacite.value.scalar` / `.root-ref` namespaces). nbb
  and JVM keep the vars. Rooted re-exports on `dacite.store` are stubs
  in the browser (nbb still requires at call time).
- Tutorial: [docs/book/tutorial/explorer.md](docs/book/tutorial/explorer.md)
- `/app` and `/app/explorer` without a trailing slash **301** to the
  slashed URL so relative `js/main.js` is not the todo bundle.

### Pack GET

- Removed `GET /node/{h}?raw=1` (bare node) and `?nodes=1` (node-only
  pack). GET always returns a pack-filled chunk. `pack-under` with
  budget 0 is a single item (the asked hash).
- Removed `GET /node/{h}?near=` and `store/*pack-near*`. Fill is always
  under the asked hash. Long-string expand is one neighborhood GET via
  `run`/`repeat`, not a parent query param.

### Pack literals (leaf-chunking 2f)

- Layer 1 uses cached **`size-bytes`** (not wire-item size) to choose
  `:literal` vs `:node`. Dry-run hash still required. Layer 2 still seals
  on sent bytes with include-then-seal (~2× cap on non-first items).
- Sequence literal bodies collapse contiguous same-type leaves to nested
  **`run`** (`0x50`) and all-equal **`repeat`** (`0x51`). Item type stays
  the store type (`ft/node`, `vector`, …). Char runs are UTF-8; a 24-`x`
  finger-tree node is a `repeat`, not 24 tagged chars.

### Pack fill (leaf-chunking 2e)

- `pack-under` / `pack-items` seal on **sent** bytes (wire-v1 by default),
  not EDN length of hash words. A 1893-char string GET now BFS-fills ~1k
  of FT/char neighborhood instead of stopping after two spine nodes.
- Literal gate is **≤ 1024** wire bytes per item. Include-then-seal can
  still push a chunk toward ~2k. Remaining-budget skip is deferred.
- Bottom-level `ft/node` of 2–32 leaves rematerializes via `make-node!`
  (not conj-right), so a 24-char node is a small literal instead of an
  856-byte `:node`. After a fat `:node` crosses 1k, BFS continues
  **children-first** up to ~2k so a 64-char string prefix fits in one GET.
### Todo web: long titles

- Pack `host-string` no longer uses `apply str` (CLJS apply of a long
  character seq can throw or stop around 52 args).
- `encode-item` falls back to `:node` if building a literal throws.
- Todo UI shows Add/Toggle/Remove errors instead of failing silently.

### HTTP inbound throttle

- **`dacite.service.throttle`** — per-client token bucket + inflight cap
  so one caller cannot starve another. Empty bucket is **429**
  (`Retry-After`), oversized body is **413**, global slot exhaustion is
  **503**. Client key is `Authorization: Bearer` or remote IP.
- `POST /nodes/get` `:budget` and start lists are clamped.
- `remote-store` retries 429/503 and accepts `:token`.
- CLI: `--throttle off`, `--rate`, `--burst`, `--inflight`, `--max-body`,
  `--threads`.

### nbb LMDB store (optional)

- **`dacite.store.nbb.lmdb`** — named DBs `dacite` / `meta`, 32-byte hash
  keys, wire-v1 node payloads. Same on-disk layout as `dacite.store.jvm`.
  Requires `lmdb` built for **data format v1**
  (`LMDB_DATA_V1=true npm rebuild lmdb`). File-store remains the default.
- **`dacite.wire.binary`** — CLJS collection counts decode as JS numbers
  (not BigInt) so nbb can re-encode trees.

### Directory / blob sync

- **`dacite.examples.sync`** — directory tree of maps + blobs. `ls` does
  not realize file bodies; `cat` uses `v/as-bytes`. Identical files share
  a blob hash. `push` / `pull` use `store/sync-reachable!`.
- **`v/as-bytes`** — blob → host bytes; optional limit; `:dacite/missing`
  when the node is not in the store. CLJS returns a vector of 0–255 ints
  (SCI cannot seq a JS array).
- **`dacite.store.sync/sync-reachable!`** — copy a reachable subgraph
  (packed flush to remotes, per-node otherwise). Re-exported on
  `dacite.store`.
- **nbb `file-store` snapshot** — keys by hex so `s-snapshot` does not
  blow up on BigInt hash words.
- Tutorial: [docs/book/tutorial/sync.md](docs/book/tutorial/sync.md)

### Two-client live

- **`GET /events`** — SSE root announcements on `dacite.service`
- **`dacite.store.remote/watch-root`** — JVM SSE client
- **`v/swap-info!`** — CAS-retry with `{:value :retries}`
- Event log **`watch`** and **`contend`** — two remotes, no lost appends
- Tutorial: [docs/book/tutorial/two-client.md](docs/book/tutorial/two-client.md)

### Event log app

- **`dacite.examples.event-log`** — append-only credit/debit log + derived
  view. Page via `v/slice`; replay via `nth`. Bench shows one append
  adds a handful of nodes at n=100 and n=2000.
- Tutorial: [docs/book/tutorial/event-log.md](docs/book/tutorial/event-log.md)

### Versioned notes app

- **`dacite.examples.notes`** — notebook `{doc, history}`; restore reuses a
  historical doc hash; `diff` compares field hashes; `bench` shows a
  title-only edit adds fewer store nodes than a body rewrite.
- Tutorial: [docs/book/tutorial/notes.md](docs/book/tutorial/notes.md)

### Remote config app

- **`dacite.examples.config`** — same domain against a file-rooted store
  and `store/remote-rooted-store` (HTTP). Seed with `ref-cas!` from nil;
  CLI: `show` / `get` / `set` / `add-feature` / `watch`.
- **`v/native`**, **`v/native`**, **`v/pr-str`**, **`v/get-in`**,
  **`v/assoc-in`**, **`v/update`**, **`v/update-in`** — field and path ops
  that stay on Dacite values (not `dac->clj`). `as-str` is `native` then
  stringify. `*string-char-limit*` / an optional limit realizes at most
  that many string characters (`native`/`as-str` throw if longer;
  `pr-str` renders `"prefix…" (n chars)`).
- **`ft-seq` flattens to leaves** — a 100-char string now realizes all
  100 characters (overflowed digits can mix leaves and `ft/node` cells;
  seq used to stop at 52).
- **`dacite.rooted/IRoot`** — local `RootedStore` and remote HTTP wrapper
  share `root` / `cas-root!`. Remote `set-root!` / `ref-reset!` throw.
- Tutorial: [docs/book/tutorial/config.md](docs/book/tutorial/config.md)

### Roadmap

- **Application-driven next phase** — [docs/roadmap.md](docs/roadmap.md)
  rewritten around writing apps that prove the thesis and pull library work.
  Sequence: remote config → versioned notes → event log → two-client live →
  directory/blob sync. `dac->clj` is documented as a JVM emergency hatch, not
  a portable API goal; specific “whys” (print, field access, path updates)
  get targeted value utilities instead.

### API cleanup (two public namespaces)

- **Public surface** is now `dacite.value` + `dacite.store` for application code
- **`*-via` constructors** — `(v/vector peer …)` allocates in the peer’s store
  (peer = Dacite value, root-ref, or `IStore`)
- **Value-level root-ref** — `(v/root rooted)` with `ref-deref` / `ref-swap!` /
  `ref-reset!` / watches; JVM also supports `@` / `swap!` / `reset!`
- **`dacite.store`** re-exports rooted ops and common host ctors (`file-store`,
  `lmdb-store` on JVM)
- **Deprecated** as app requires: `dacite.core`, `dacite.value.api` (alias),
  direct use of `dacite.rooted` / `value.scalar` / `value.collections` in apps

## [0.1.0-alpha] — 2026-07-30

First public alpha of the Clojure / SCI (babashka, nbb) reference library.

### Includes

- **Values** — content-addressed scalars, string, blob, vector, map, set
  (prefer `dacite.value`; older `value.api` / `core` remain as compatibility)
- **Stores** — `IStore`, mem, layered, LRU; file (JVM/bb + nbb); LMDB (JVM);
  rooted stores + GC; client cache (write-back); pack (`flush-from!`); rate-limit;
  stats
- **Wire-v1** — chunk-only binary codec (`dacite.wire.binary`, portable `.cljc`),
  fixtures under `fixtures/wire-v1/`, dual EDN/binary HTTP on the service
- **HTTP remote** — JVM and browser clients; pack GET/POST default to wire-v1 binary
- **Examples** — nbb todo CLI, browser todo demo, hash-parity script
- **Docs on dacite.io** — Install, Hello World (nbb), Values/Stores API reference,
  The Dacite Book

### Known limits (alpha)

- API may change before beta/1.0; pin a git tag/sha for experiments
- Browser remote uses **synchronous XHR** (demo only; blocks the main thread)
- Multi-tenant service productization, authz, and other-language ports are out of scope
- Clojars / Maven coordinates are not required for this alpha (git or local root)

### Wire notes

- Pack transport: `application/vnd.dacite.chunk.v1`
- Novelty PUT bodies, `/root`, and CAS remain EDN by design
- Pass `{:binary false}` on remote clients for legacy EDN packs
