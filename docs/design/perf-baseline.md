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

## Storage

For each fixture and backend the value is built once in memory, then its
reachable entries are written to the backend and read back one by one.

| column | meaning |
|---|---|
| `entries` | entries reachable from the root (what is stored; repeated subvalues are one entry) |
| `bytes` | their wire-v1 size, summed. The same on every backend |
| `disk-bytes` | size on disk: the `.edn` files (file store), `data.mdb` (LMDB). `-` for memory |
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
| `bytes` | their bytes, both directions (what crosses the wire) |
| `resp-bytes` | the responder's share of `bytes` |
| `ms` | real time of the whole transfer, in-process: this is protocol and hashing cost, not network time |
| `saved vs cold-changed` | on the `resync` row: `100 − 100 × resync bytes / cold-changed bytes`, what dedup saves |

## A baseline (base ae44864, one run each)

Entries and bytes are identical on the JVM and nbb. Times below are from a
sandbox VM and only show the order of magnitude.

Storage (nbb; `mem`, `file`, `lmdb`; bytes are wire-v1 sizes):

```
fixture             backend  entries   bytes  disk-bytes  build-ms  write-ms  read-ms
small-map           mem           57   7,586           -      14.2      4.84      5.1
deep-nested-map     mem          492  76,281           -    148.36     39.89    39.47
large-vector        mem           11  17,851           -   1220.53      0.96     0.92
large-blob          mem           21  69,248           -    216.26      1.65     1.81
repeated-subvalues  mem           58  27,744           -    313.07      5.19     4.71
small-map           file          57   7,586      27,471     12.04     11.58    10.66
deep-nested-map     file         492  76,281     284,426    132.42     101.5   102.31
large-vector        file          11  17,851      55,262   1236.08      5.13     9.01
large-blob          file          21  69,248     247,586    213.66     20.32    65.54
repeated-subvalues  file          58  27,744     114,328    310.39     16.92    20.63
small-map           lmdb          57   7,586      69,632     11.63     19.44    14.93
deep-nested-map     lmdb         492  76,281     200,704    128.95    174.89   107.66
large-vector        lmdb          11  17,851      73,728   1079.19     38.57     22.2
large-blob          lmdb          21  69,248     176,128    214.82     10.49     8.19
repeated-subvalues  lmdb          58  27,744     102,400    315.69     51.05    29.75
```

Wire (nbb):

```
fixture             phase         entries  msgs    bytes  resp-bytes       ms  saved vs cold-changed
small-map           cold               57     3   11,731       9,701   338.76
small-map           resync              5     3    1,535       1,169    80.52                  87.2%
small-map           cold-changed       58     3   12,003       9,941   322.42
deep-nested-map     cold              492     9  110,504      94,521  3163.18
deep-nested-map     resync            184     5   45,834      39,740  1274.52                  58.5%
deep-nested-map     cold-changed      492     9  110,513      94,530  2975.02
large-vector        cold               11     4   18,828      18,270   188.22
large-vector        resync              5     3    6,973       6,607    90.36                    63%
large-vector        cold-changed       11     4   18,828      18,270   193.12
large-blob          cold               21     8   70,939      70,061   298.44
large-blob          resync              5     3    7,271       6,905    80.15                  89.8%
large-blob          cold-changed       21     8   70,939      70,061   286.93
repeated-subvalues  cold               58     4   31,964      29,902   488.47
repeated-subvalues  resync              7     3    4,523       4,093   164.17                  86.2%
repeated-subvalues  cold-changed       62     4   32,774      30,584   518.06
```

Reading it:

* Dedup works on the wire: a re-sync after a one-key change moves 5 entries
  instead of 58 (small map), and 7 entries for `repeated-subvalues`. The
  deep map saves least, 58.5%: changing the innermost value changes every
  ancestor, 184 of 492 entries.
* `bytes` on the wire are 1.02 to 1.55 times the stored wire bytes (framing,
  `hello`, `get`s, acks): the overhead is fixed per transfer, so it shows on the
  small fixtures.
* On disk the file store is 3.1 to 4.1 times the wire bytes (EDN text, one
  file per entry with its filesystem block); LMDB is 2.5 to 9.2 times at these
  small sizes (whole pages).
* `large-vector` and `repeated-subvalues` are dominated by `build-ms` (hashing,
  more on nbb); the stores themselves take a few milliseconds.
