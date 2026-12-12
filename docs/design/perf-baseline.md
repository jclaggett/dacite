# Storage and wire performance baselines

Two on-demand benchmarks give a baseline to compare against while making
storage and sync more efficient. They are not tests: `npm test`, CI and the
JVM suite never run them (a smoke check runs them at trivial sizes so they do not
rot, and asserts no timing).

## Run

From the repository root (nbb; memory, file and LMDB stores):

```bash
npm run bench:storage     # about 5 min
npm run bench:wire        # about 7 min
```

On the JVM (the same fixtures and code; LMDB through `lmdbjava`):

```bash
cd impl/clojure
clojure -M:bench -- all                         # about 70 s
clojure -M:bench -- storage
clojure -M:bench -- wire --only vector,blob     # fixtures whose name contains one of these
```

The realistic fixtures' streams (64 syncs each, below) take most of the time;
`--only` narrows a run. Options: `storage`, `wire` or `all` (the default); `--scale full|smoke` (default
`full`); `--only A,B`; `--out DIR`; `--no-save`. A full run first runs the smoke
scale once, to warm the host. If LMDB cannot open (nbb without its addon), its
rows say `skipped` and the reason is printed under the table.

Each run prints an aligned table and saves one EDN file,
`bench-results/<kind>-<host>-<time>-<sha>.edn`, with the time, git SHA (and
whether the tree was dirty), host (`:jvm` or `:nbb`, runtime, OS, CPUs), the
sizes, and every row. `bench-results/` is git-ignored: nothing generated is
committed. To compare two runs, read both files (`clojure.edn/read-string`) and
compare `:rows`; compare like with like (same host, same machine, same `:scale`).

## Fixtures

Seeded and deterministic (the sizes are in `dacite.bench.perf/sizes`; the same
values on every host and every run):

| fixture | shape (full scale) | what the change does (wire re-sync) |
|---|---|---|
| `small-map` | 12 keys, strings and integers | `assoc` one key |
| `deep-nested-map` | 60 levels, each a map of a number, a name and the next level | the innermost value differs |
| `large-vector` | 2,000 integers | `assoc` the middle element |
| `large-blob` | 64 KiB of seeded bytes | one byte in the middle differs |
| `zero-blob` (edge) | 64 KiB of zero bytes (identical pages) | one byte in the middle differs |
| `string-vector` | 500 distinct 3-character strings | `assoc` the middle element with `"changed"` |
| `blob-vector` | 500 distinct 3-byte blobs | `assoc` the middle element with another 3-byte blob |
| `repeated-subvalues` (edge) | a vector of 600 items drawn from 5 distinct maps | `conj` one more item |
| `records` | 100 log records, each a map of 8 fields (id, timestamp, level, service, message, a latency float, status, an ok bool) | one scattered leaf replaced by a fresh one |
| `text-document` | 300 lines of 30 to 80 characters (every eighth empty), a vector of strings drawn from a 40-word vocabulary (so words repeat more than in real prose; fine for raw, which does not dedup) | the same |
| `time-series` | a metric: names, a start, a step and 2,000 floats (a seeded random walk) in one vector | the same |
| `nested-config` | an application config: server and logging sections, 8 feature flags, 24 services (nested maps, vectors of ports and tags; smoke: 1 service, so the smoke rows cover the services subtree) | the same |

**Realistic fixtures** (`perf/realistic-fixtures`) are the targets (spec
revision e). Their text is lowercase ASCII and their floats have a fraction, so
they are the same values on the JVM and nbb (a check pins their raw sizes and
hashes). Their change is one scattered edit from the novelty generator (below),
and each also has a stream of 64 single scattered edits (smoke: 2).

**Edge fixtures.** `zero-blob` and `repeated-subvalues` repeat their data on
purpose, and Dacite stores and sends repeats once (shared hashes), which raw
does not model. They are sanity checks: excluded from targets, flagged `edge` in
the tables (`edge: dedup won` where the overhead is negative, meaning Dacite sent
less than the leaves). A check pins that the zero blob goes negative, and that
every other fixture sends at least its raw. Spec revision (e).

## Raw payload and overhead

Overhead says how much more a form costs than the data it carries. Raw is
**Dacite's own encoding of just the leaves**, with no inner nodes, hashes,
references, and no item or frame headers of the tree or the protocol, and **no
dedup**. The 6-byte run header of each leaf chunk (and, in a run of strings or
blobs, the 4-byte length of each element) is part of the leaves' encoding and
is included. So `bytes - raw` is exactly
the representation tax: tree, hashes and protocol. (Benchmark spec, revision e,
which supersedes (a) and (d); `dacite.bench.raw`.)

* A leaf is a scalar, a string or a blob. Map keys are leaves. Collections cost 0.
* **A scalar** is its `dacite.wire.binary/encode-lit-bytes` size, tag included:

| leaf | raw bytes |
|---|---|
| integer (`i64`; every plain integer) | 9 |
| float with a fraction (`f64`) | 9 |
| `bool` | 2 |
| `null` | 1 |
| string | 5 + its UTF-8 bytes (tag, u32 length) |
| blob | 5 + its bytes |

* **A string or blob over one page** is cut by Dacite's own chunker, the one
  `ft-from-run` uses for its leaf pages (`lit/chunk-run` at `lit/page-budget`,
  4,096): the sum of the encoded sizes of the chunk items, each a run with a
  6-byte header (4,090 bytes of a blob, at most 4,086 bytes of whole characters
  of a string). A 64 KiB blob is 16 items of 4,096 and one of 102: 65,638.
* **A vector is cut into maximal runs of one leaf type** (integers, floats,
  bools, nulls, strings or blobs; a map or vector element ends a run), the way
  Dacite's `rle-lits` groups a vector's elements. A run of two or more is the
  sum of the encoded sizes of its `lit/chunk-run` items: a 6-byte run header
  per chunk, then 8 bytes an integer or float, 1 byte a bool, nothing for a
  null, and 4 bytes of length plus the bytes of each string or blob. A run of
  one is that leaf's literal. 2,000 integers are 16,024 (four pages); 500
  distinct 3-character strings are 6 + 500 x (4 + 3) = 3,506; those strings
  and one integer are 3,515; 250 strings then 250 blobs are two runs, 3,512;
  1,000 bools are 1,006. Equal values in a run each count (the `repeat` form is
  dedup, which raw leaves out), so 300 nulls are 6.
* **Bools are not bit-packed.** A run of bools is one byte each in Dacite's
  encoding (`encode-lit-bytes` of a `run` of `bool`; the decoder reads a byte
  per value). Counted as standalone literals (2 each), 1,000 bools were 2,000
  raw against 1,287 sent (-35.7%); as a run they are 1,006 (+27.9%).
* **Maps** are the sum of their keys and values, each as above
  (`{"a" 1}` is 6 + 9).
* A whole-number float (`1.0`) is refused on the JVM. Dacite builds it as an
  `f64` there and as the integer `1` on nbb (JavaScript has one number type), so
  the value itself, not only its raw, differs between hosts. This is a rule of
  the benchmark data only (`raw/leaf-type`); nothing in Dacite calls it, and
  Dacite's behavior is unchanged. Benchmark data uses integers, or floats with a
  fraction.

The chunks are a fresh cut. A tree built by edits can split a page differently
(a 64 KiB blob's stored pages are 2,730 + 1,360 in place of one 4,090 chunk),
and that difference counts as structure cost, which is fair.

**Novel data (the raw for `resync`).** `raw/novel-size(v1, v2)`: the same
encoding of what v2 has that a receiver of v1 does not. No dedup: every novel
occurrence counts.

* A scalar is novel when its value occurs nowhere in v1 (by value: a moved or
  repeated value is not novel). It costs its literal: an integer 9.
* A blob or string is **positional**: at a path where v1 has a blob or string
  too, one literal of the bytes that differ plus any added (tag, length, bytes:
  one flipped byte of a 64 KiB blob is 6). A new string or blob costs its leaf
  size whole, unless v1 has that value.
* Removed data counts nothing.

So the fixtures' changes are: small map, a new 7-byte string (12); deep map, 9
added bytes of a string (14); vector, one new integer (9); blob, 1 byte (6);
repeated subvalues, one new 3-byte string (8; its key `"kind"` is already held).

**Novelty generator** (`dacite.bench.novelty`, design section 2). From plain
data V it derives V' whose novel data is exactly known:

* **Slots**: the eligible leaves, in a fixed order (depth first, map keys
  sorted): integers, floats, and strings of 6 or more UTF-8 bytes. Map keys,
  short strings, bools, nulls and blobs are never replaced, so the shape stays.
* **Fresh leaves** have the same type and encoded size as the leaf they
  replace and come from ranges no fixture uses: integers from 2^40, floats from
  2^40 + 0.5, strings of `~` and capital letters (fixture text is lowercase), so
  a fresh string differs from the old one in every byte. A replaced integer is
  9 novel bytes, a replaced string of n bytes 5 + n.
* `derive-novel` replaces `k = max(1, round(L x p))` of the L slots (p in parts
  per million, or `:k`), `:scattered` (a seeded partial Fisher-Yates shuffle)
  or `:clustered` (k adjacent slots from a seeded start). `check-novelty`
  checks the multisets (`ms(V') - ms(V)` is the fresh leaves, `ms(V) - ms(V')`
  is k leaves), that no fresh leaf is in V, that raw is unchanged, and that
  the computed novel raw equals `raw/novel-size`.
* `op-stream` is Experiment B's `replace-scattered` with a sync after every
  operation (N = 1): each operation replaces one more scattered slot (each slot
  at most once), one version per operation. A version is made with
  `v/assoc-in` on the previous Dacite value, as an application would make it;
  Dacite values are canonical, so it has the same hash as the version built
  from scratch. K = 64 operations at full scale (smoke: 2). The spec's K = 256
  is for the full N grid (PR 4); with N = 1 every operation is its own sync, so
  64 already gives the per-operation cost, and 256 made the nbb run take about
  an hour.

**Measures** (integers only, so the JVM and nbb give identical rows):

* `excess = bytes - raw`, the absolute overhead.
* `ovh-bp`: `excess / raw` in basis points (100 = 1%), rounded half away from
  zero; printed as `ovh%`. nil when raw is 0.
* `h`, the **handshake floor**: the bytes of the smallest cold read, `[0]` into
  an empty client, connection hellos excluded (`perf/h-bytes`). One number per
  run, on every wire row. It is not subtracted from anything.
* `p0-bytes`: asking the same client again for the root it now holds (p = 0).
  The client answers from its store and sends nothing: 0.

**Flags** (rough, until the model-based targets of the spec's section 9 are
calibrated): `ok` under 10%, `!` over 100% (`dacite.bench.perf`).

## Storage

For each fixture and backend the value is built once in memory, then its
reachable entries are written to the backend and read back one by one.

| column | meaning |
|---|---|
| `entries` | entries reachable from the root (what is stored; repeated subvalues are one entry) |
| `raw` | the raw payload: the leaf-only encoding (above) |
| `bytes` | their wire-v1 size, summed. The same on every backend |
| `excess` | `bytes - raw` |
| `ovh%` | `excess / raw` (from `ovh-bp`): the overhead of the wire-v1 form |
| `disk-bytes` | size on disk: the `.edn` files (file store), `data.mdb` (LMDB). `-` for memory |
| `disk-ovh%` | `(disk-bytes - raw) / raw` (`disk-ovh-bp`) |
| `flag` | `!` when `ovh%` or `disk-ovh%` is over 100%; `ok` when every figure is under 10%; `edge` (or `edge: dedup won`, when negative) for an edge fixture |
| `build-ms` | building the value in a memory store: construction and hashing |
| `write-ms` | `s-put` of every reachable entry into the backend |
| `read-ms` | `s-get` of every reachable entry from the backend |

The `phase` column: `cold` is the row above. In memory (the stored bytes are
the same on every backend) two more rows say what a change adds to a store that
holds the value: `edit`, the changed value stored after it (new entries and
their bytes, against what is novel in it), and for a realistic fixture
`stream x64`, every version of its stream stored in turn (sums).

`entries` and `bytes` are exact and do not change between runs or hosts unless
the format or the paging changes. The times are for one run on one machine:
expect noise of tens of percent on the small rows.

## Wire

A client with an empty store reads each fixture from a responder over the
in-memory transport (`dacite.peer.transport.mem` and `dacite.peer.link`, as in
the peer tests; no WebRTC), on a simulated clock. Three transfers per fixture:

* `cold`: the fixture into an empty client.
* `resync`: the fixture is changed a little (table above) and the same client,
  on the same connection and holding the old value, asks for the new root.
* `cold-changed`: the changed value into a second, empty client. The reference
  for `resync`.
* `stream x64` (realistic fixtures): a third client reads the value cold (not
  counted), then asks for every version of the stream in turn: the sums of
  every counter, against the sum of what each operation made novel.

| column | meaning |
|---|---|
| `entries` | entries the client stored in this transfer |
| `stored-bytes` | the wire-v1 size of those entries: what the transfer added to the client's store (the disk the value costs the client) |
| `msgs` | messages on the connection, both directions |
| `raw` | `raw-bytes`: `cold`, the whole fixture; `cold-changed`, the whole changed fixture; `resync`, only what is novel to the client (above) |
| `bytes` | their bytes, both directions (what crosses the wire), connection hellos excluded |
| `excess` | `bytes - raw` |
| `ovh%` | `excess / raw` (from `ovh-bp`) |
| `flag` | `!` when `ovh%` is over 100%; `ok` when under 10% |
| `resp-bytes` | the responder's share of `bytes` |
| `ms` | real time of the whole transfer, in-process: this is protocol and hashing cost, not network time |
| `saved vs cold-changed` | on the `resync` row: `100 − 100 × resync bytes / cold-changed bytes` (`saved-bp`), what dedup saves |

Under the table: `H` and the p = 0 bytes (above).

## Headline: cold ovh% and bytes per edit, per fixture (one JVM run each)

Jonathan's decision on the review's P2-1: "worst = highest ovh%" always picked
the tiniest edit, so the headline of each fixture now shows two numbers:

* **cold ovh%**: the overhead of its cold send (storage: the memory row; wire:
  the cold read), the bulk case.
* **bytes per edit**, as **mean / max**: the mean is the total bytes over the
  total edits, and the max is the largest bytes of one edit, across its `edit`
  (storage) or `resync` (wire) and its stream (a stream's per-operation
  maximum is `:max-op-bytes`).

The wire headline also shows **real packets per sync**, counted per message
(Jonathan's decision on the review's P2-2): each wire message of an edit sync is
rounded up to whole packets, `ceil(message bytes / payload)`, and the packets
are summed per sync. Two columns each, for Dacite and for raw (mean / max
across the fixture's re-sync and its stream, as for bytes per edit):

* **packets/sync** (informational only): every message of the sync, both
  directions. An edit sync (re-sync or stream op) is three messages: the
  client's request (173 B), the responder's data message, and the client's
  ack (60 B). At 1,200 B each client message is one packet, so Dacite's
  packets/sync is its data-message packets plus 2. (A cold read larger than
  the 16 KB frame splits its data across several responder messages; the
  headline counts only edit syncs.)
* **data-msg packets**: only the data messages, the ones the responder sends,
  which carry the items (one per edit sync for the realistic fixtures). The
  one-packet target, which belongs to the future remote-operations layer, is
  measured on this column.

Packet means are printed with one decimal (stored as tenths of a packet),
so a mean between two whole numbers is not rounded away; maxima are whole
packets.

Raw is one data message of the edit's novel bytes, with no request or ack of
its own, so raw's packets/sync and raw's data-msg packets are the same count,
`ceil(novel raw bytes / payload)`. The payload is configurable with
`--payload BYTES` and defaults to 1,200 B (WebRTC data channels); 0, a
negative number, a non-numeric value or a missing value is rejected with
`--payload needs a positive integer number of bytes`.
**The one-packet target for a single-value edit belongs to the future
remote-operations layer, not to the core and wire layers (Jonathan's
decision, Dec 11 2026): the single-edit overhead at the core/wire layer is
well understood. See [roadmap.md](../roadmap.md).**
The data-message packets column is still the one to read for a single edit,
and packets per sync (request + data + ack) is informational only. Today no
realistic fixture's edit fits in one packet on the wire: their data messages
take 2.3 to 5.3 packets on average (up to 7) at 1,200 B (4 to 9 packets per
sync), where raw's novel bytes fit in one.

Edge fixtures are left out. Every run prints these two tables under the full
per-row tables (`perf/headline-rows`) and saves them in the EDN file
(`:headline`). Storage counts the memory row and its `edit` and `stream`
(stored bytes; disk sizes vary by host and are not in the headline). JVM and
nbb rows, and the headline, are identical but for the times and the file
store's disk bytes (compared from the saved EDN files; at smoke scale the
checks enforce the rows against `dacite.bench.perf-golden`).

Storage, headline:

```
== storage headline ==
fixture          cold ovh%  bytes/edit mean / max
---------------  ---------  ---------------------
small-map           2,773%              978 / 978
deep-nested-map     2,434%        32,914 / 32,914
large-vector         11.4%          6,416 / 6,416
large-blob            5.5%          6,714 / 6,714
string-vector        21.0%          3,943 / 3,943
blob-vector          21.0%          3,939 / 3,939
records             887.4%          4,388 / 4,569
text-document        14.4%          4,474 / 6,330
time-series          35.2%          5,485 / 7,236
nested-config       1,164%          2,873 / 3,389
Per fixture: the overhead of its cold send, and the bytes per edit (mean and max across its edit and its stream). Edge fixtures excluded.
```

Wire, headline:

```
== wire headline ==
fixture          cold ovh%  bytes/edit mean / max  Dacite packets/sync mean / max (1,200 B)  Dacite data-msg packets mean / max  raw packets/sync mean / max  raw data-msg packets mean / max
---------------  ---------  ---------------------  ----------------------------------------  ----------------------------------  ---------------------------  -------------------------------
small-map           106.4%              548 / 548                                   3.0 / 3                             1.0 / 1                      1.0 / 1                          1.0 / 1
deep-nested-map      19.3%          3,600 / 3,600                                   5.0 / 5                             3.0 / 3                      1.0 / 1                          1.0 / 1
large-vector          9.3%          6,698 / 6,698                                   8.0 / 8                             6.0 / 6                      1.0 / 1                          1.0 / 1
large-blob            6.7%          7,138 / 7,138                                   8.0 / 8                             6.0 / 6                      1.0 / 1                          1.0 / 1
string-vector         8.0%          3,791 / 3,791                                   5.0 / 5                             3.0 / 3                      1.0 / 1                          1.0 / 1
blob-vector           8.0%          3,787 / 3,787                                   5.0 / 5                             3.0 / 3                      1.0 / 1                          1.0 / 1
records              45.4%          4,190 / 4,214                                   6.0 / 6                             4.0 / 4                      1.0 / 1                          1.0 / 1
text-document        10.4%          4,763 / 6,612                                   6.4 / 8                             4.4 / 6                      1.0 / 1                          1.0 / 1
time-series          16.6%          5,915 / 7,666                                   7.3 / 9                             5.3 / 7                      1.0 / 1                          1.0 / 1
nested-config        32.6%          2,511 / 3,536                                   4.3 / 5                             2.3 / 3                      1.0 / 1                          1.0 / 1
Per fixture: the overhead of its cold send, and the bytes per edit (mean and max across its re-sync and its stream). Packets are counted per message: each wire message of an edit sync (re-sync or stream op) is rounded up to whole packets of 1,200 B, and the packets are summed per sync (packets/sync, request + data + ack: informational only); data-msg packets counts only the data messages (those the responder sends). Raw is one data message of the edit's novel bytes, so its two counts are equal. Target: a single-value edit fits in one packet, measured on data-msg packets. Edge fixtures excluded.
```

The realistic fixtures are the targets; the others are kept for history.

Storage, JVM (`clojure -M:bench -- storage`; the build, write and read times are
left out):

```
fixture             backend  phase       entries  raw-bytes    bytes   excess      ovh%  disk-bytes  disk-ovh%             flag
------------------  -------  ----------  -------  ---------  -------  -------  --------  ----------  ---------  ---------------
small-map           mem      cold             57        264    7,586    7,322    2,773%           -          -                !
small-map           mem      edit              5         12      978      966    8,050%           -          -                !
deep-nested-map     mem      cold            492      3,010   76,281   73,271    2,434%           -          -                !
deep-nested-map     mem      edit            184         14   32,914   32,900  235,000%           -          -                !
large-vector        mem      cold             11     16,024   17,851    1,827     11.4%           -          -
large-vector        mem      edit              5          9    6,416    6,407   71,189%           -          -                !
large-blob          mem      cold             21     65,638   69,248    3,610      5.5%           -          -               ok
large-blob          mem      edit              5          6    6,714    6,708  111,800%           -          -                !
zero-blob           mem      cold              8     65,638   13,705  -51,933    -79.1%           -          -  edge: dedup won
zero-blob           mem      edit              5          6    5,355    5,349   89,150%           -          -             edge
string-vector       mem      cold              5      3,506    4,241      735     21.0%           -          -
string-vector       mem      edit              3         11    3,943    3,932   35,745%           -          -                !
blob-vector         mem      cold              5      3,506    4,241      735     21.0%           -          -
blob-vector         mem      edit              3          8    3,939    3,931   49,138%           -          -                !
repeated-subvalues  mem      cold             58     40,800   27,744  -13,056    -32.0%           -          -  edge: dedup won
repeated-subvalues  mem      edit              7          8    3,828    3,820   47,750%           -          -             edge
records             mem      cold          1,169     18,561  183,267  164,706    887.4%           -          -                !
records             mem      edit              7          9    4,325    4,316   47,956%           -          -                !
records             mem      stream x64      467        871  280,895  280,024   32,150%           -          -                !
text-document       mem      cold             15     15,997   18,307    2,310     14.4%           -          -
text-document       mem      edit              5         60    6,330    6,270   10,450%           -          -                !
text-document       mem      stream x64      269      3,926  284,488  280,562    7,146%           -          -                !
time-series         mem      cold             40     16,153   21,832    5,679     35.2%           -          -
time-series         mem      edit              8          9    4,347    4,338   48,200%           -          -                !
time-series         mem      stream x64      530        576  352,204  351,628   61,047%           -          -                !
nested-config       mem      cold            781     10,131  128,040  117,909    1,164%           -          -                !
nested-config       mem      edit             14          9    3,237    3,228   35,867%           -          -                !
nested-config       mem      stream x64      811      1,003  183,513  182,510   18,196%           -          -                !
small-map           file     cold             57        264    7,586    7,322    2,773%      20,320     7,597%                !
deep-nested-map     file     cold            492      3,010   76,281   73,271    2,434%     205,817     6,738%                !
large-vector        file     cold             11     16,024   17,851    1,827     11.4%      25,834      61.2%
large-blob          file     cold             21     65,638   69,248    3,610      5.5%     244,760     272.9%                !
zero-blob           file     cold              8     65,638   13,705  -51,933    -79.1%      28,569     -56.5%  edge: dedup won
string-vector       file     cold              5      3,506    4,241      735     21.0%       4,714      34.5%
blob-vector         file     cold              5      3,506    4,241      735     21.0%       8,064     130.0%                !
repeated-subvalues  file     cold             58     40,800   27,744  -13,056    -32.0%      72,722      78.2%  edge: dedup won
records             file     cold          1,169     18,561  183,267  164,706    887.4%     484,513     2,510%                !
text-document       file     cold             15     15,997   18,307    2,310     14.4%      21,949      37.2%
time-series         file     cold             40     16,153   21,832    5,679     35.2%      41,580     157.4%                !
nested-config       file     cold            781     10,131  128,040  117,909    1,164%     341,663     3,272%                !
small-map           lmdb     cold             57        264    7,586    7,322    2,773%      69,632    26,276%                !
deep-nested-map     lmdb     cold            492      3,010   76,281   73,271    2,434%     200,704     6,568%                !
large-vector        lmdb     cold             11     16,024   17,851    1,827     11.4%      73,728     360.1%                !
large-blob          lmdb     cold             21     65,638   69,248    3,610      5.5%     176,128     168.3%                !
zero-blob           lmdb     cold              8     65,638   13,705  -51,933    -79.1%      69,632       6.1%  edge: dedup won
string-vector       lmdb     cold              5      3,506    4,241      735     21.0%      53,248     1,419%                !
blob-vector         lmdb     cold              5      3,506    4,241      735     21.0%      53,248     1,419%                !
repeated-subvalues  lmdb     cold             58     40,800   27,744  -13,056    -32.0%     102,400     151.0%  edge: dedup won
records             lmdb     cold          1,169     18,561  183,267  164,706    887.4%     421,888     2,173%                !
text-document       lmdb     cold             15     15,997   18,307    2,310     14.4%      73,728     360.9%                !
time-series         lmdb     cold             40     16,153   21,832    5,679     35.2%      90,112     457.9%                !
nested-config       lmdb     cold            781     10,131  128,040  117,909    1,164%     319,488     3,054%                !
```

(nbb file store disk bytes: 27,471, 284,426, 55,262, 247,586, 29,630, 5,300,
8,650, 114,328, 683,030, 23,825, 46,727 and 469,646.)

Wire, JVM (`clojure -M:bench -- wire`); nbb is identical but for `ms` (left out):

```
fixture             phase         entries  stored-bytes  msgs  raw-bytes    bytes   excess      ovh%             flag  resp-bytes  saved vs cold-changed
------------------  ------------  -------  ------------  ----  ---------  -------  -------  --------  ---------------  ----------  ---------------------
small-map           cold               57         7,586     3        264      545      281    106.4%                !         312
small-map           resync              5           978     3         12      548      536    4,467%                !         315                   0.0%
small-map           cold-changed       58         7,789     3        267      548      281    105.2%                !         315
deep-nested-map     cold              492        76,281     3      3,010    3,591      581     19.3%                        3,358
deep-nested-map     resync            184        32,914     3         14    3,600    3,586   25,614%                !       3,367                   0.0%
deep-nested-map     cold-changed      492        76,290     3      3,019    3,600      581     19.2%                        3,367
large-vector        cold               11        17,851     4     16,024   17,509    1,485      9.3%               ok      17,276
large-vector        resync              5         6,416     3          9    6,698    6,689   74,322%                !       6,465                  61.8%
large-vector        cold-changed       11        17,851     4     16,024   17,509    1,485      9.3%               ok      17,276
large-blob          cold               21        69,248     8     65,638   70,010    4,372      6.7%               ok      69,777
large-blob          resync              5         6,714     3          6    7,138    7,132  118,867%                !       6,905                  89.8%
large-blob          cold-changed       21        69,248     8     65,638   70,010    4,372      6.7%               ok      69,777
zero-blob           cold                8        13,705     3     65,638   13,956  -51,682    -78.7%  edge: dedup won      13,723
zero-blob           resync              5         5,355     3          6    5,779    5,773   96,217%             edge       5,546                  66.5%
zero-blob           cold-changed        9        16,973     4     65,638   17,267  -48,371    -73.7%  edge: dedup won      17,034
string-vector       cold                5         4,241     3      3,506    3,787      281      8.0%               ok       3,554
string-vector       resync              3         3,943     3         11    3,791    3,780   34,364%                !       3,558                   0.0%
string-vector       cold-changed        5         4,245     3      3,510    3,791      281      8.0%               ok       3,558
blob-vector         cold                5         4,241     3      3,506    3,787      281      8.0%               ok       3,554
blob-vector         resync              3         3,939     3          8    3,787    3,779   47,238%                !       3,554                   0.0%
blob-vector         cold-changed        5         4,241     3      3,506    3,787      281      8.0%               ok       3,554
repeated-subvalues  cold               58        27,744     4     40,800   22,352  -18,448    -45.2%  edge: dedup won      22,119
repeated-subvalues  resync              7         3,828     3          8    3,735    3,727   46,588%             edge       3,502                  83.4%
repeated-subvalues  cold-changed       62        28,278     4     40,817   22,443  -18,374    -45.0%  edge: dedup won      22,210
records             cold            1,169       183,267     4     18,561   26,990    8,429     45.4%                       26,757
records             resync              7         4,325     3          9    4,208    4,199   46,656%                !       3,975                  84.4%
records             cold-changed    1,171       183,520     4     18,561   26,990    8,429     45.4%                       26,757
records             stream x64        467       280,895   192        871  268,114  267,243   30,682%                !     253,202
text-document       cold               15        18,335     4     15,997   17,663    1,666     10.4%                       17,430
text-document       resync              5         6,330     3         60    6,612    6,552   10,920%                !       6,379                  62.6%
text-document       cold-changed       15        18,335     4     15,997   17,663    1,666     10.4%                       17,430
text-document       stream x64        269       284,824   192      3,926  302,973  299,047    7,617%                !     288,061
time-series         cold               40        21,832     4     16,153   18,833    2,680     16.6%                       18,600
time-series         resync              8         4,347     3          9    4,882    4,873   54,144%                !       4,649                  74.1%
time-series         cold-changed       40        21,832     4     16,153   18,833    2,680     16.6%                       18,600
time-series         stream x64        530       352,204   192        576  379,584  379,008   65,800%                !     364,672
nested-config       cold              781       128,040     3     10,131   13,438    3,307     32.6%                       13,205
nested-config       resync             14         3,237     3          9    3,134    3,125   34,722%                !       2,901                  76.7%
nested-config       cold-changed      781       128,040     3     10,131   13,438    3,307     32.6%                       13,205
nested-config       stream x64        811       183,513   192      1,003  160,085  159,082   15,861%                !     145,173
H = 290 B (the smallest cold read, [0]; hellos excluded). Asking again for a held root (p = 0): 0 B.
```

Reading it:

* **Every worst row is a small edit.** For the realistic fixtures one
  scattered edit costs 3.1 to 6.6 KB on the wire for 9 to 60 bytes of novel
  leaves (10,920% to 46,656%), and 3.2 to 6.3 KB stored. The time series is
  worst in its stream: 64 edits, a sync after each, cost 379,584 bytes on the
  wire (5,931 a sync) for 576 bytes of novel floats (65,800%), because the
  scattered edits touch different leaf pages and their parents each time.
* **Per sync, a stream costs about one edit**: records 4,189 bytes a sync on
  the wire (one edit: 4,208), text 4,734 (6,612), time series 5,931 (4,882),
  config 2,501 (3,134). The time series is the exception: its stream costs
  more per sync (5,931 B) than its single resync (4,882 B), plausibly because
  the stream's edits land on different pages and change floats with different
  digits, and the stream is the time series's worst row. 64 syncs cost 10 to 20 times a cold read (records
  268 KB against 27 KB; time series 380 KB against 19 KB). Stored, a stream adds
  2.9 to 5.5 KB a version.
* **Cold sends of realistic data**: text 10.4% on the wire (14.4% stored), time
  series 16.6% (35.2%), nested config 32.6% (1,164%), records 45.4% (887%).
  Maps are the storage lever: 100 records are 1,169 entries, the config 781.
* **The older fixtures are unchanged** from #94 in every row (the segmented
  runs do not change them); their worst rows are their resyncs and edits.
* **Mixed and bool vectors are above raw now** (not fixtures; checked in
  `mixed-and-bool-vectors-stay-above-raw` and pinned in
  `raw-is-the-leaf-only-encoding`): 500 strings and an integer 3,515 raw
  against 3,796 sent cold (+8.0%), 250 strings then 250 blobs 3,512 against
  3,793 (+8.0%), 1,000 bools 1,006 against 1,287 (+27.9%). They were -4.8%,
  -5.0% and -35.7%.

## Raw as the leaf-only encoding (base c792616, one run each; history)

The baseline of #94: raw is Dacite's encoding of just the leaves (above), so
`ovh%` is the tree-and-protocol tax. The bytes are those of the held-set fix (the
last section of this file), unchanged, plus the new `zero-blob` fixture. JVM and
nbb rows are identical in every column but the times and the file store's disk
bytes (compared from the saved EDN files; at smoke scale the storage and wire
checks enforce it against `dacite.bench.perf-golden`). The sections after this
one are history and use earlier raws.

Storage, JVM (`clojure -M:bench -- storage`; the build, write and read times are
left out):

```
fixture             backend  entries  raw   bytes   excess    ovh%  disk-bytes  disk-ovh%             flag
------------------  -------  -------  ---------  ------  -------  ------  ----------  ---------  ---------------
small-map           mem           57        264   7,586    7,322  2,773%           -          -                !
deep-nested-map     mem          492      3,010  76,281   73,271  2,434%           -          -                !
large-vector        mem           11     16,024  17,851    1,827   11.4%           -          -
large-blob          mem           21     65,638  69,248    3,610    5.5%           -          -               ok
zero-blob           mem            8     65,638  13,705  -51,933  -79.1%           -          -  edge: dedup won
string-vector       mem            5      3,506   4,241      735   21.0%           -          -
blob-vector         mem            5      3,506   4,241      735   21.0%           -          -
repeated-subvalues  mem           58     40,800  27,744  -13,056  -32.0%           -          -  edge: dedup won
small-map           file          57        264   7,586    7,322  2,773%      20,320     7,597%                !
deep-nested-map     file         492      3,010  76,281   73,271  2,434%     205,817     6,738%                !
large-vector        file          11     16,024  17,851    1,827   11.4%      25,834      61.2%
large-blob          file          21     65,638  69,248    3,610    5.5%     244,760     272.9%                !
zero-blob           file           8     65,638  13,705  -51,933  -79.1%      28,569     -56.5%  edge: dedup won
string-vector       file           5      3,506   4,241      735   21.0%       4,714      34.5%
blob-vector         file           5      3,506   4,241      735   21.0%       8,064     130.0%                !
repeated-subvalues  file          58     40,800  27,744  -13,056  -32.0%      72,722      78.2%  edge: dedup won
small-map           lmdb          57        264   7,586    7,322  2,773%      69,632    26,276%                !
deep-nested-map     lmdb         492      3,010  76,281   73,271  2,434%     200,704     6,568%                !
large-vector        lmdb          11     16,024  17,851    1,827   11.4%      73,728     360.1%                !
large-blob          lmdb          21     65,638  69,248    3,610    5.5%     176,128     168.3%                !
zero-blob           lmdb           8     65,638  13,705  -51,933  -79.1%      69,632       6.1%  edge: dedup won
string-vector       lmdb           5      3,506   4,241      735   21.0%      53,248     1,419%                !
blob-vector         lmdb           5      3,506   4,241      735   21.0%      53,248     1,419%                !
repeated-subvalues  lmdb          58     40,800  27,744  -13,056  -32.0%     102,400     151.0%  edge: dedup won
```

(nbb file store disk bytes: 27,471, 284,426, 55,262, 247,586, 29,630, 5,300, 8,650 and 114,328.)

Wire, JVM (`clojure -M:bench -- wire`); nbb is identical but for `ms` (left out):

```
fixture             phase         entries  stored-bytes  msgs  raw-bytes   bytes   excess      ovh%             flag  resp-bytes  saved vs cold-changed
------------------  ------------  -------  ------------  ----  ---------  ------  -------  --------  ---------------  ----------  ---------------------
small-map           cold               57         7,586     3        264     545      281    106.4%                !         312
small-map           resync              5           978     3         12     548      536    4,467%                !         315                   0.0%
small-map           cold-changed       58         7,789     3        267     548      281    105.2%                !         315
deep-nested-map     cold              492        76,281     3      3,010   3,591      581     19.3%                        3,358
deep-nested-map     resync            184        32,914     3         14   3,600    3,586   25,614%                !       3,367                   0.0%
deep-nested-map     cold-changed      492        76,290     3      3,019   3,600      581     19.2%                        3,367
large-vector        cold               11        17,851     4     16,024  17,509    1,485      9.3%               ok      17,276
large-vector        resync              5         6,416     3          9   6,698    6,689   74,322%                !       6,465                  61.8%
large-vector        cold-changed       11        17,851     4     16,024  17,509    1,485      9.3%               ok      17,276
large-blob          cold               21        69,248     8     65,638  70,010    4,372      6.7%               ok      69,777
large-blob          resync              5         6,714     3          6   7,138    7,132  118,867%                !       6,905                  89.8%
large-blob          cold-changed       21        69,248     8     65,638  70,010    4,372      6.7%               ok      69,777
zero-blob           cold                8        13,705     3     65,638  13,956  -51,682    -78.7%  edge: dedup won      13,723
zero-blob           resync              5         5,355     3          6   5,779    5,773   96,217%             edge       5,546                  66.5%
zero-blob           cold-changed        9        16,973     4     65,638  17,267  -48,371    -73.7%  edge: dedup won      17,034
string-vector       cold                5         4,241     3      3,506   3,787      281      8.0%               ok       3,554
string-vector       resync              3         3,943     3         11   3,791    3,780   34,364%                !       3,558                   0.0%
string-vector       cold-changed        5         4,245     3      3,510   3,791      281      8.0%               ok       3,558
blob-vector         cold                5         4,241     3      3,506   3,787      281      8.0%               ok       3,554
blob-vector         resync              3         3,939     3          8   3,787    3,779   47,238%                !       3,554                   0.0%
blob-vector         cold-changed        5         4,241     3      3,506   3,787      281      8.0%               ok       3,554
repeated-subvalues  cold               58        27,744     4     40,800  22,352  -18,448    -45.2%  edge: dedup won      22,119
repeated-subvalues  resync              7         3,828     3          8   3,735    3,727   46,588%             edge       3,502                  83.4%
repeated-subvalues  cold-changed       62        28,278     4     40,817  22,443  -18,374    -45.0%  edge: dedup won      22,210
H = 290 B (the smallest cold read, [0]; hellos excluded). Asking again for a held root (p = 0): 0 B.
```

Reading it:

* **Realistic data first.** The nested map is 19% over raw on the wire (3,591
  against 3,010 of leaves) and 2,434% stored: a nested map sent whole is cheap,
  but 492 entries on disk each carry a hash and a measure state. The small map
  is 106% on the wire and 2,773% stored. Bulk values are close to raw: vector
  9.3% (11.4% stored), blob 6.7% (5.5% stored).
* **Small edits are the other lever.** Resyncs cost 3.6 to 7.1 KB for 6 to 14
  bytes of novel leaves (25,614% and up): the same two pages re-sent per edit
  (the section below). `H` is 290 bytes. `excess` is the number to watch.
* **Edge fixtures are not targets.** The zero blob (16 identical pages) and the
  repeated subvalues (600 references to 5 maps) are sent once by shared hashes,
  so Dacite is below the leaf-only raw: -78.7% and -45.2% cold, -79.1% and
  -32.0% stored (`edge: dedup won`). Their resync rows are flagged `edge`. A
  check pins that the zero blob goes negative, and that every other fixture
  sends at least its raw (`raw-is-below-bytes-except-on-edge-fixtures`).
* **Vectors of short strings or blobs** (`string-vector`, `blob-vector`: 500
  distinct 3-character strings, 500 distinct 3-byte blobs) are stored by Dacite
  as runs, so raw counts them as runs: 3,506. They are 8.0% over raw cold and
  21.0% stored. Counted as standalone literals (8 bytes each, 4,000) they would
  have read -5.3% cold, which is not dedup.

### Why a one-element edit re-sends two pages

The vector resync stores 5 new entries, 6,416 bytes: the root `vector` (50), two
`ft/deep` spine nodes (243 each), the leaf page with the edited element
(`ft/node`, 342 integers, 2,889) and a second page of 2,991 bytes. The second
page is not a second leaf: it is the leaf's **parent**, an `ft/digit`, and it is
new only because one of its child refs changed. It is big for two reasons,
seen by listing the entries reachable from the new root and not the old
(`gc/mark-reachable`, `dacite.store.bytes/wire-bytes`):

* 2,000 integers (the fixture): the parent digit holds 4 children, 3 as refs
  and one **inlined**: a run of 342 integers (elements 343 to 684, a whole
  sibling leaf) sits in the digit's body. Changing one ref re-sends that
  sibling's 2.7 KB of data, which the client already has.
* 50,000 integers: the parent digit is a pointer page of **85 refs** plus one
  inline item (2,882 bytes). Refs are packed up to the 4 KiB page budget (up to
  127 in one run), not to 32 children; this is deliberate (M1.1a item 5), and
  the comments that said 32 are corrected. One of the 85 refs changed; the other 84 are re-sent.

At 50,000 the edit makes 6 new entries (three spine levels), 6,550 stored bytes,
6,636 on the wire. Either way a sparse edit costs about one leaf page plus one parent page
of about 2.9 KB, plus 243 bytes per spine level and the 50-byte root. Not fixed
here. Two candidates for later: do not inline a full leaf into a pointer page,
and cap pointer pages at a small fan-out (32 refs is about 1 KB), or send node
deltas (the spec's stretch target).

## A baseline (base cbacc51, one run each)

(The wire figures in this section are from before the responder sent literals.
Storage is unchanged since; for the wire see "The responder sends literals"
below.)

Entries, bytes and overhead are identical on the JVM and nbb, except disk bytes
(the file store's EDN files are larger on nbb, LMDB pages are the same) and the
times, which come from a sandbox VM and only show the order of magnitude.

Storage, JVM (`clojure -M:bench -- storage`):

```
fixture             backend  entries  raw-bytes   bytes    ovh%  disk-bytes  disk-ovh%  flag  build-ms  write-ms  read-ms
small-map           mem           57        211   7,586  3,495%           -          -     !      2.36      0.72     0.87
deep-nested-map     mem          492      2,277  76,281  3,250%           -          -     !     25.24      7.71     7.06
large-vector        mem           11     20,982  17,851  -14.9%           -          -    ok    282.06      0.17     0.14
large-blob          mem           21     65,536  69,248    5.7%           -          -    ok     99.84      0.28     0.26
repeated-subvalues  mem           58     29,278  27,744   -5.2%           -          -    ok     12.57      0.79     0.74
small-map           file          57        211   7,586  3,495%      20,320     9,530%     !       1.3      9.57     5.62
deep-nested-map     file         492      2,277  76,281  3,250%     205,817     8,939%     !     14.77      88.1    33.08
large-vector        file          11     20,982  17,851  -14.9%      25,834      23.1%          265.73       2.5     2.36
large-blob          file          21     65,536  69,248    5.7%     244,760     273.5%     !      99.0     11.39    27.07
repeated-subvalues  file          58     29,278  27,744   -5.2%      72,722     148.4%     !     15.49      8.65     5.44
small-map           lmdb          57        211   7,586  3,495%      69,632    32,901%     !      1.13      9.83     3.29
deep-nested-map     lmdb         492      2,277  76,281  3,250%     200,704     8,714%     !     11.44      84.5    40.78
large-vector        lmdb          11     20,982  17,851  -14.9%      73,728     251.4%     !     99.75     10.06     2.38
large-blob          lmdb          21     65,536  69,248    5.7%     176,128     168.8%     !    121.85     11.06     2.16
repeated-subvalues  lmdb          58     29,278  27,744   -5.2%     102,400     249.8%     !     10.64     10.67     3.58
```

Storage, nbb (`npm run bench:storage`); the rows that differ from the JVM:

```
fixture             backend  entries  raw-bytes   bytes    ovh%  disk-bytes  disk-ovh%  flag  build-ms  write-ms  read-ms
small-map           file          57        211   7,586  3,495%      27,471    12,919%     !     12.21     12.07    12.32
deep-nested-map     file         492      2,277  76,281  3,250%     284,426    12,391%     !    134.81     96.73    87.45
large-vector        file          11     20,982  17,851  -14.9%      55,262     163.4%     !   1047.26      5.05    11.65
large-blob          file          21     65,536  69,248    5.7%     247,586     277.8%     !    206.37     19.66    62.69
repeated-subvalues  file          58     29,278  27,744   -5.2%     114,328     290.5%     !    288.72     14.95    19.83
```

(The nbb `mem` and `lmdb` rows match the JVM's in every column but the times.)

Wire (nbb, `npm run bench:wire`; on the JVM only `ms` differs):

```
fixture             phase         entries  msgs  raw-bytes    bytes      ovh%  flag  resp-bytes       ms  saved vs cold-changed
small-map           cold               57     3        211   11,731    5,460%     !       9,701   323.08
small-map           resync              5     3          9    1,535   16,956%     !       1,169    72.41                  87.2%
small-map           cold-changed       58     3        215   12,003    5,483%     !       9,941   318.32
deep-nested-map     cold              492     9      2,277  110,504    4,753%     !      94,521  3118.65
deep-nested-map     resync            184     5         17   45,834  269,512%     !      39,740     1256                  58.5%
deep-nested-map     cold-changed      492     9      2,286  110,513    4,734%     !      94,530  2836.09
large-vector        cold               11     4     20,982   18,828    -10.3%    ok      18,270   186.04
large-vector        resync              5     3          2    6,973  348,550%     !       6,607    89.03                    63%
large-vector        cold-changed       11     4     20,974   18,828    -10.2%    ok      18,270   182.95
large-blob          cold               21     8     65,536   70,939      8.2%    ok      70,061    291.8
large-blob          resync              5     3          1    7,271  727,000%     !       6,905    74.37                  89.8%
large-blob          cold-changed       21     8     65,536   70,939      8.2%    ok      70,061   279.77
repeated-subvalues  cold               58     4     29,278   31,964      9.2%    ok      29,902   413.01
repeated-subvalues  resync              7     3         14    4,523   32,207%     !       4,093   148.95                  86.2%
repeated-subvalues  cold-changed       62     4     29,293   32,774     11.9%            30,584   431.48
```

Reading it:

* **Under 10% (ideal):** the wire form of the large vector (-14.9% stored, about
  -10% sent), the large blob (5.7% stored, 8.2% sent) and the repeated
  subvalues (-5.2% stored, 9.2% sent on a cold read) on the memory store and in
  a cold fetch. Large, regular payloads (binary integers, a blob, subvalues that
  dedup) cost little over their text.
* **Over 100% (flagged):**
  * the small and deep maps, everywhere: 3,250% to 5,483% on the wire and in
    memory, and 8,700% to 32,900% on disk. Every string and every map node is its
    own entry with hashes, so 211 raw bytes become 57 entries and 7,586 bytes.
    The raw payload is tiny, so fixed per-entry cost dominates;
  * every **disk** figure except the file store's large vector on the JVM
    (23.1%): the file store writes one EDN file per entry (3 to 4 times the
    wire-v1 bytes), and LMDB rounds up to whole pages;
  * every **resync**: the changed data is 1 to 17 bytes, and the smallest change
    that can be sent is a few changed entries (5 to 184), 1.5 to 46 KB. A flipped
    blob byte resends a 7 KB chunk (727,000%); one changed integer resends a
    7 KB vector leaf (348,550%). The percentage is dominated by how small the
    change is, so read it with `saved vs cold-changed` (dedup does save 58% to
    90% of a cold read) and with the absolute `bytes`.
* The `repeated-subvalues` `cold-changed` row (11.9%) is just over the target; its
  `flag` is blank.
* The overhead above is for these small fixtures. It is a baseline to move, not a
  verdict: a larger payload amortizes the per-entry cost (compare the 65,536-byte
  blob at 5.7% with the 211-byte map at 3,495%).

## The responder sends literals (base 359743f)

Before, the responder sent node items only: one item per entry, each with its
hash and framing, so a cold read of the 12-key map was 57 items and 11,731 bytes
for 211 bytes of data. Now `dacite.peer.items/encode-value` chooses per value
(spec 3.2, rule "compute < storage < network": if the receiver can rebuild and
re-fuse a structure locally, send the literal), for small values only.

**Heuristic.** Walking the reveal order from the root, for each value that the
receiver is not believed to hold:

1. a **literal** if it is at most the **cap** and shorter on the wire than the
   node items it would replace *that the receiver still needs*; it covers
   everything below it;
2. otherwise a **node item**, and its children are decided the same way. Above
   the cap a value is always a node item, whatever the comparison: the size
   comparison only applies at or under it.

**The cap.** `:max-literal-bytes`, the largest literal item in wire bytes (the
item header included), on `items/encode-value` and on the responder
(`responder/responder {:max-literal-bytes n}`). Default
`items/default-max-literal-bytes`, **4096**. `nil` means only the frame payload
limit (`max-frame - 6`: 16,378 bytes at the default frame, 8,186 at the
smallest); a larger number is cut to that, so a literal never spans frames.

Why 4096:

* It is the leaf page budget (`value.lit/page-budget`). A literal is then never
  bigger than the biggest node item (about 4.2 KB), so a literal is as cheap to
  stream, pace, cancel and resume as one node item, and carries about one page.
* It keeps a large value as node items, so it streams, resumes and dedups page
  by page (a `get` after a change resends the changed path, not the value).
  A big value still uses literals for its small missing subtrees, below the cap.
* It bounds the CPU of a literal. The responder builds and hashes it and the
  receiver rebuilds and hashes it again; that is linear in the bytes, and
  nbb interprets the hash (about 150 ms per KB). Left to the frame limit (16 KB)
  the 2,000-integer vector cost 4.96 s on nbb for a cold read (see "uncapped"
  below); at 4 KB no literal costs more than about 0.6 s there.
* Under the cap is where the saving is: the small and deep maps (545 and 3,591
  bytes against 11,731 and 110,504) are single literals. A map of about 85
  entries or more stops being one.

**What the receiver holds.** There is no have-list in `get`. The responder uses
its per-session record of hashes it has sent (C19-C23): a hash is recorded when
the frame that finishes its item is written, and a literal records the nodes the
receiver's own rebuild of it stores (see "What a literal credits" below). `ack` only refreshes that record and is a hint (C23). A receiver that
got parts from another peer is not known to hold them: the responder re-sends
them (a literal or node items), and the receiver stores the duplicates as no-ops.
A have-list or filter in `get` is a protocol change and is not part of this.

**Receiver.** Unchanged: it rebuilds the literal in a scratch store, re-fuses it,
checks the root hash against the one it asked for, and stores the entries
reachable from that root. A mismatch is a fatal `error bad-entry` (check
`a-literal-with-the-wrong-hash-is-rejected`). The client now stores only
the reachable entries of a literal (the rebuild's intermediate writes are
dropped), so `stored-bytes` equals the sender's.

**Acks.** The client acks only the roots it requested, once each, not every
page (check `acks-name-only-the-requested-roots`).

**Protocol:** no wire or version change. Literals are in peer-v1; the old client
and a new responder interoperate (a literal is a legal item), and an old
responder with a new client sends node items as before.

Before and after (full scale, one run each, same machine; `ovh%` against the raw
EDN size, flags `!` over 100%, `ok` under 10%). "before" is main (node items
only); "after" has the 4096 cap; "uncapped" is the first version of this change,
literals up to the frame payload (`:max-literal-bytes nil`), kept to show what the
cap does. `stored B` is what the transfer added to the client's store and is the
same before and after (the entries are the same, only the transfer changed), as
are the storage benchmark's entries, bytes and disk bytes; only its times move
with noise.

JVM:

| fixture | phase | bytes before | bytes after (cap 4096) | bytes uncapped | ovh% before | ovh% after | flag before | flag after | msgs b/a | ms before | ms after (cap) | ms uncapped |
|---|---|---:|---:|---:|---:|---:|:-:|:-:|:-:|---:|---:|---:|
| small-map | cold | 11,731 | 545 | 545 | 5,460% | 158.3% | ! | ! | 3/3 | 31.0 | 15.95 | 14.37 |
| small-map | resync | 1,535 | 548 | 548 | 16,956% | 5,989% | ! | ! | 3/3 | 11.22 | 14.61 | 15.44 |
| small-map | cold-changed | 12,003 | 548 | 548 | 5,483% | 154.9% | ! | ! | 3/3 | 24.23 | 19.51 | 15.48 |
| deep-nested-map | cold | 110,504 | 3,591 | 3,591 | 4,753% | 57.7% | ! | - | 9/3 | 308.56 | 74.69 | 71.7 |
| deep-nested-map | resync | 45,834 | 3,600 | 3,600 | 269,512% | 21,076% | ! | ! | 5/3 | 94.5 | 75.25 | 71.5 |
| deep-nested-map | cold-changed | 110,513 | 3,600 | 3,600 | 4,734% | 57.5% | ! | - | 9/3 | 215.29 | 78.48 | 71.06 |
| large-vector | cold | 18,828 | 17,509 | 16,287 | -10.3% | -16.6% | ok | ok | 4/4 | 77.31 | 106.72 | 445.56 |
| large-vector | resync | 6,973 | 6,698 | 6,698 | 348,550% | 334,800% | ! | ! | 3/3 | 27.38 | 30.68 | 539.06 |
| large-vector | cold-changed | 18,828 | 17,509 | 16,287 | -10.2% | -16.5% | ok | ok | 4/4 | 37.18 | 108.46 | 373.04 |
| large-blob | cold | 70,939 | 70,010 | 67,880 | 8.2% | 6.8% | ok | ok | 8/8 | 134.73 | 116.0 | 278.41 |
| large-blob | resync | 7,271 | 7,138 | 6,996 | 727,000% | 713,700% | ! | ! | 3/3 | 13.55 | 13.18 | 23.37 |
| large-blob | cold-changed | 70,939 | 70,010 | 67,880 | 8.2% | 6.8% | ok | ok | 8/8 | 116.07 | 112.91 | 277.45 |
| repeated-subvalues | cold | 31,964 | 22,352 | 22,352 | 9.2% | -23.7% | ok | ok | 4/4 | 34.65 | 28.98 | 44.14 |
| repeated-subvalues | resync | 4,523 | 3,735 | 3,735 | 32,207% | 26,579% | ! | ! | 3/3 | 22.48 | 9.66 | 12.3 |
| repeated-subvalues | cold-changed | 32,774 | 22,443 | 22,443 | 11.9% | -23.4% | - | ok | 4/4 | 65.93 | 26.21 | 45.87 |

NBB:

| fixture | phase | bytes before | bytes after (cap 4096) | bytes uncapped | ovh% before | ovh% after | flag before | flag after | msgs b/a | ms before | ms after (cap) | ms uncapped |
|---|---|---:|---:|---:|---:|---:|:-:|:-:|:-:|---:|---:|---:|
| small-map | cold | 11,731 | 545 | 545 | 5,460% | 158.3% | ! | ! | 3/3 | 295.2 | 159.72 | 141.87 |
| small-map | resync | 1,535 | 548 | 548 | 16,956% | 5,989% | ! | ! | 3/3 | 65.43 | 150.25 | 160.67 |
| small-map | cold-changed | 12,003 | 548 | 548 | 5,483% | 154.9% | ! | ! | 3/3 | 349.55 | 152.39 | 184.78 |
| deep-nested-map | cold | 110,504 | 3,591 | 3,591 | 4,753% | 57.7% | ! | - | 9/3 | 2882.28 | 957.99 | 1053.83 |
| deep-nested-map | resync | 45,834 | 3,600 | 3,600 | 269,512% | 21,076% | ! | ! | 5/3 | 1202.31 | 962.65 | 962.9 |
| deep-nested-map | cold-changed | 110,513 | 3,600 | 3,600 | 4,734% | 57.5% | ! | - | 9/3 | 2803.37 | 942.22 | 980.19 |
| large-vector | cold | 18,828 | 17,509 | 16,287 | -10.3% | -16.6% | ok | ok | 4/4 | 226.61 | 363.13 | 4960.84 |
| large-vector | resync | 6,973 | 6,698 | 6,698 | 348,550% | 334,800% | ! | ! | 3/3 | 89.11 | 122.44 | 5298.43 |
| large-vector | cold-changed | 18,828 | 17,509 | 16,287 | -10.2% | -16.5% | ok | ok | 4/4 | 179.7 | 350.4 | 4592.57 |
| large-blob | cold | 70,939 | 70,010 | 67,880 | 8.2% | 6.8% | ok | ok | 8/8 | 282.68 | 249.75 | 623.53 |
| large-blob | resync | 7,271 | 7,138 | 6,996 | 727,000% | 713,700% | ! | ! | 3/3 | 71.85 | 65.49 | 94.58 |
| large-blob | cold-changed | 70,939 | 70,010 | 67,880 | 8.2% | 6.8% | ok | ok | 8/8 | 285.37 | 246.08 | 628.53 |
| repeated-subvalues | cold | 31,964 | 22,352 | 22,352 | 9.2% | -23.7% | ok | ok | 4/4 | 430.74 | 364.51 | 531.67 |
| repeated-subvalues | resync | 4,523 | 3,735 | 3,735 | 32,207% | 26,579% | ! | ! | 3/3 | 148.03 | 168.63 | 201.74 |
| repeated-subvalues | cold-changed | 32,774 | 22,443 | 22,443 | 11.9% | -23.4% | - | ok | 4/4 | 423.36 | 346.86 | 498.9 |

Reading it:

* **Small values:** the small and deep maps are the same capped and uncapped:
  a cold read is 545 and 3,591 bytes (11,731 and 110,504 before) and the deep
  map's cold read is under the 100% flag (57.7%). Their messages fall from 9 to
  3 on the deep map, and the time is down (JVM 309 to 75 ms, nbb 2,882 to 958 ms
  for the deep map).
* **Large values are node items again.** The large vector's cold read is 17,509
  bytes (18,828 before, 16,287 uncapped) and 107 ms on the JVM and 363 ms on nbb
  (77 and 227 ms before; 446 and 4,961 ms uncapped). The blob is 70,010 bytes
  (70,939 before, 67,880 uncapped) at 116 ms JVM and 250 ms nbb (135 and 283 ms
  before). The saving that is left comes from the small literals inside
  them: 7% on the vector and 1.3% on the blob.
* **Repeated subvalues** do not depend on the cap (each part is small): 22,352
  bytes cold (31,964 before).
* **Resyncs** of the large values are node items on the changed path (the
  vector 6,698 bytes, the blob 7,138; 6,973 and 7,271 before) and dedup still
  saves 62% and 90% against a cold read. The small and deep map resyncs are
  literals (548 and 3,600 bytes against 1,535 and 45,834) so their
  "saved vs cold-changed" is 0%: the rule working, not dedup failing. The
  overhead of a 9 or 17 byte change stays over 100% (the smallest value that
  carries it is the map).
* The CPU cost left is the literal for values under the cap. A responder could
  keep a built literal per root and not build it again for the next peer; not
  done.

### What a literal credits (held-set fix)

The first version recorded, for a literal, everything the *sender's* store reaches
under it. The receiver rebuilds a literal from its body, and a hash does not depend
on the shape of a tree: a string the sender stores as an entry of its own can be
inline in the receiver's rebuild, and a store keeps the entry of the last build
that wrote a hash, so a value built before a later edit can have another shape
than the rebuild gives it. The responder then credited the receiver with nodes it
never stored, and a later `get` in the session skipped them: `done?` was true with
dangling entries (6 of 90 seeded sessions of 40 to 2,000-line vectors with the cap
off; the 4096 cap hid it by default, because the literals that differ in shape are
the big ones).

Now the literal's item carries `:realized`, the hash keys the receiver's rebuild
stores (`pack/literal-realization`, the same materialization that checks the
round trip, so no extra work), and that is all `encode-value` reports in `:covers`.
The receiver rebuilds each literal once for both the check and the entries it
stores. `done?` is also no longer the root alone: a stream is done when the root is
stored and its children and theirs are (for a collection header, its tree root and
that root's pages); a peer that sends the root and not the tree is not asked
again for it.

Wire benchmark, full scale, before this fix (main, 4185a8d) and after. Bytes,
stored bytes, overhead and flags are identical, and so are the storage benchmark's
entries, bytes and disk bytes; `ms` is one run each and moves with noise (nbb
large-vector cold read 508 to 313 ms, JVM 98 to 86):

JVM:
| fixture | phase | bytes | stored B | ovh% | flag | ms before | ms after |
|---|---|---:|---:|---:|:-:|---:|---:|
| small-map | cold | 545 | 7,586 | 158.3% | ! | 12.94 | 19.59 |
| small-map | resync | 548 | 978 | 5,989% | ! | 11.37 | 16.79 |
| small-map | cold-changed | 548 | 7,789 | 154.9% | ! | 12.64 | 17.57 |
| deep-nested-map | cold | 3,591 | 76,281 | 57.7% | - | 89.67 | 83.59 |
| deep-nested-map | resync | 3,600 | 32,914 | 21,076% | ! | 68.57 | 69.93 |
| deep-nested-map | cold-changed | 3,600 | 76,290 | 57.5% | - | 70.07 | 75.23 |
| large-vector | cold | 17,509 | 17,851 | -16.6% | ok | 98.0 | 86.29 |
| large-vector | resync | 6,698 | 6,416 | 334,800% | ! | 24.54 | 24.2 |
| large-vector | cold-changed | 17,509 | 17,851 | -16.5% | ok | 143.21 | 82.83 |
| large-blob | cold | 70,010 | 69,248 | 6.8% | ok | 112.09 | 121.42 |
| large-blob | resync | 7,138 | 6,714 | 713,700% | ! | 14.29 | 13.87 |
| large-blob | cold-changed | 70,010 | 69,248 | 6.8% | ok | 113.54 | 147.35 |
| repeated-subvalues | cold | 22,352 | 27,744 | -23.7% | ok | 28.21 | 31.4 |
| repeated-subvalues | resync | 3,735 | 3,828 | 26,579% | ! | 9.47 | 11.52 |
| repeated-subvalues | cold-changed | 22,443 | 28,278 | -23.4% | ok | 27.6 | 29.58 |

NBB:
| fixture | phase | bytes | stored B | ovh% | flag | ms before | ms after |
|---|---|---:|---:|---:|:-:|---:|---:|
| small-map | cold | 545 | 7,586 | 158.3% | ! | 139.25 | 135.7 |
| small-map | resync | 548 | 978 | 5,989% | ! | 142.02 | 146.25 |
| small-map | cold-changed | 548 | 7,789 | 154.9% | ! | 144.43 | 142.93 |
| deep-nested-map | cold | 3,591 | 76,281 | 57.7% | - | 973.21 | 885.34 |
| deep-nested-map | resync | 3,600 | 32,914 | 21,076% | ! | 941.9 | 887.46 |
| deep-nested-map | cold-changed | 3,600 | 76,290 | 57.5% | - | 952.9 | 875.42 |
| large-vector | cold | 17,509 | 17,851 | -16.6% | ok | 508.34 | 312.83 |
| large-vector | resync | 6,698 | 6,416 | 334,800% | ! | 152.78 | 110.73 |
| large-vector | cold-changed | 17,509 | 17,851 | -16.5% | ok | 387.49 | 317.49 |
| large-blob | cold | 70,010 | 69,248 | 6.8% | ok | 282.44 | 270.34 |
| large-blob | resync | 7,138 | 6,714 | 713,700% | ! | 89.37 | 70.73 |
| large-blob | cold-changed | 70,010 | 69,248 | 6.8% | ok | 300.32 | 268.73 |
| repeated-subvalues | cold | 22,352 | 27,744 | -23.7% | ok | 376.69 | 421.28 |
| repeated-subvalues | resync | 3,735 | 3,828 | 26,579% | ! | 178.8 | 177.13 |
| repeated-subvalues | cold-changed | 22,443 | 28,278 | -23.4% | ok | 386.72 | 362.85 |
