# Storage and wire performance baselines

Two on-demand benchmarks give a baseline to compare against while making
storage and sync more efficient. They are not tests: `npm test`, CI and the
JVM suite never run them (a smoke check runs them at trivial sizes so they do not
rot, and asserts no timing).

## Run

From the repository root (nbb; memory, file and LMDB stores):

```bash
npm run bench:storage     # about 7 s
npm run bench:wire        # about 17 s
```

On the JVM (the same fixtures and code; LMDB through `lmdbjava`):

```bash
cd impl/clojure
clojure -M:bench -- all                         # about 4 s
clojure -M:bench -- storage
clojure -M:bench -- wire --only vector,blob     # fixtures whose name contains one of these
```

Options: `storage`, `wire` or `all` (the default); `--scale full|smoke` (default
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
| `repeated-subvalues` | a vector of 600 items drawn from 5 distinct maps | `conj` one more item |

## Raw payload and overhead

Overhead says how much more a form costs than the data it carries, so it needs a
baseline with no Dacite structure: no hashes, no entry per string, no framing.

**Raw encoding.** The plain Clojure value of the fixture (maps with string keys,
vectors, strings, integers, and bytes for the blob), written as compact EDN and
measured in UTF-8 bytes:

* a map is `{` entries `}`, an entry is its key, one space, its value; a vector
  is `[` elements `]`; elements and entries are separated by one space (no
  commas); a string is `pr-str` of it (quoted, escaped); an integer is its
  decimal text. Example: `{"a" "xy" "b" [1 22]}`.
* a **blob counts as its own bytes**. EDN has no byte type, and writing the bytes
  as hex would double the raw size and hide the overhead of the blob. This is the
  one place the raw encoding is not text.
* map entries are written in key order, so the text is the same on every host
  (`dacite.bench.perf/compact-edn`; it does not handle blobs). The size does not
  depend on the order, and `dacite.bench.perf/raw-size` computes it structurally,
  so the JVM and nbb agree (a check compares it with the length of the text).

Why compact EDN: it is the plainest self-describing text of the value that every
host prints the same way once ordered, it needs no schema or library, and it is
what the rest of the project already prints. A binary encoding (transit,
MessagePack) would be smaller for numbers (a 2,000-integer vector is 20,982 bytes
as text and 17,851 bytes in wire-v1, so wire-v1 shows as *negative* overhead
against text), but would add a dependency and a second format to explain. The
negative figures are real: Dacite's binary integers beat decimal text. Read
overhead on the vector and the blob rows with that in mind.

**Changed data (the raw size for `resync`).** `changed-size(v1, v2)`, on the
plain data, counts the bytes of only what is different in v2:

* equal values: 0;
* two maps: the sum over the keys of v2 of `changed-size` for a key v1 also has,
  or key + space + value for a new key;
* two vectors: the sum over the indexes of v2 of `changed-size` for an index v1
  also has, or the element's raw size for an added one;
* two blobs: the number of bytes that differ, plus any added;
* anything else: the raw size of the v2 value.

Removed keys and elements count nothing, and so do the brackets and separators of
a collection that is not itself new. So: one new map key is `key value`; one
changed vector element is that element (`-1` is 2 bytes); one flipped blob byte
is 1 byte; one new vector element is that element. The `resync` overhead is then
what it cost to send that change.

**Targets.** Under 10% overhead is the ideal; over 100% is flagged with `!` in the
table (`ok` marks under 10%). Both thresholds are in `dacite.bench.perf`.

## Storage

For each fixture and backend the value is built once in memory, then its
reachable entries are written to the backend and read back one by one.

| column | meaning |
|---|---|
| `entries` | entries reachable from the root (what is stored; repeated subvalues are one entry) |
| `raw-bytes` | the raw payload of the fixture (see below) |
| `bytes` | their wire-v1 size, summed. The same on every backend |
| `ovh%` | `(bytes - raw) / raw`: the overhead of the wire-v1 form |
| `disk-bytes` | size on disk: the `.edn` files (file store), `data.mdb` (LMDB). `-` for memory |
| `disk-ovh%` | `(disk-bytes - raw) / raw` |
| `flag` | `!` when `ovh%` or `disk-ovh%` is over 100%; `ok` when every figure is under 10% |
| `build-ms` | building the value in a memory store: construction and hashing |
| `write-ms` | `s-put` of every reachable entry into the backend |
| `read-ms` | `s-get` of every reachable entry from the backend |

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

| column | meaning |
|---|---|
| `entries` | entries the client stored in this transfer |
| `msgs` | messages on the connection, both directions |
| `raw-bytes` | the raw payload: `cold`, the whole fixture; `cold-changed`, the whole changed fixture; `resync`, only the data that changed (see below) |
| `bytes` | their bytes, both directions (what crosses the wire) |
| `ovh%` | `(bytes - raw) / raw` |
| `flag` | `!` when `ovh%` is over 100%; `ok` when under 10% |
| `resp-bytes` | the responder's share of `bytes` |
| `ms` | real time of the whole transfer, in-process: this is protocol and hashing cost, not network time |
| `saved vs cold-changed` | on the `resync` row: `100 − 100 × resync bytes / cold-changed bytes`, what dedup saves |

## A baseline (base cbacc51, one run each)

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
