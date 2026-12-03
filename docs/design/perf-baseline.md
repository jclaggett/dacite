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
| `stored-bytes` | the wire-v1 size of those entries: what the transfer added to the client's store (the disk the value costs the client) |
| `msgs` | messages on the connection, both directions |
| `raw-bytes` | the raw payload: `cold`, the whole fixture; `cold-changed`, the whole changed fixture; `resync`, only the data that changed (see below) |
| `bytes` | their bytes, both directions (what crosses the wire) |
| `ovh%` | `(bytes - raw) / raw` |
| `flag` | `!` when `ovh%` is over 100%; `ok` when under 10% |
| `resp-bytes` | the responder's share of `bytes` |
| `ms` | real time of the whole transfer, in-process: this is protocol and hashing cost, not network time |
| `saved vs cold-changed` | on the `resync` row: `100 − 100 × resync bytes / cold-changed bytes`, what dedup saves |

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
