# Leaf-chunking (transport packing) design

**Status:** SHIPPED — 2a–2f done (default soft budget **4096 sent bytes**
since M1.1a; it was 1024 when 2a–2f shipped, see 2g).
Realized-value literal law below; intermediate FT/HAMT leaf-payloads (2c′);
wire-sized include-then-seal (2e); size-bytes Layer 1 gate + nested
`run`/`repeat` (2f).

**Related:** `docs/design/service.md` (HTTP store protocol),
`docs/design/stores-phase-2.md`, `docs/design/store-composition-pack.md`
(composing pack as store middleware; throttle deferred), phase 1 removal of
value-layer `:inline`.

## Goal

Cut HTTP **request count** and redundant bytes for remote stores **without**
changing the durable Dacite value model. Collections remain finger trees / HAMTs
in the store. Packing and literal encodings live only on the **wire**.

---

## Law: every value node has a realized literal

**Claim:** Any first-class Dacite **value** node can be represented on the wire as a
**literal**: the node’s type plus the **complete realized content** of that value.
The receiver rebuilds the value through the normal constructor path so that
**`hash(materialized) = claimed hash`**. Intermediate store nodes (finger-tree /
HAMT spine) are **not** part of the literal; they are reconstructed as needed.

This is a property of **Dacite values** (entries that are user-facing values:
scalars, string, blob, vector, map, set — anything with a meaningful
`realize`), not of host language convenience alone and not of internal tree
layout.

### What a literal is

| Aspect | Requirement |
|--------|-------------|
| **Completeness** | The body is the full realized content under the node (recursively for nested values), not a partial range or a spine fragment. |
| **Type** | The value’s type is carried (e.g. `vector` vs `string` vs `i64`) so materialize builds the right kind of value. |
| **No intermediate nodes** | FT/HAMT layout (`ft/*`, `hamt/*`) is omitted. Materialize uses normal builders (`string-with-store`, `vector-with-store`, …); the receiver’s spine may differ in shape. |
| **Hash fidelity** | After materialize, the content hash equals the claimed hash. Content-addressing + deterministic constructors make this hold for all core value types. |

Illustrative wire shapes (tags optional; full type names are fine):

```clojure
;; Scalars
[:i64 42]
[:bool true]
[:char \x]

;; String / blob — full realized payload
[:s "hello"]
[:blob [104 105]]   ; or host bytes where the wire allows

;; Collections — recursive realized elements (not FT/HAMT nodes)
[:v [1 2 3]]
[:v [[:s "hello"] [:s "world"]]]
[:m {[:s "a"] 1, [:s "b"] 2}]
[:set #{1 2 3}]
```

**Recursive:** each nested value is itself a realized literal (or, under a future
budget policy, a hash ref — see truncation). The outer literal still means
“this whole value,” not “this one store cell’s raw `[type data]`.”

### What a literal is not

- Not a dump of the raw store entry with child **hashes** only (that is the
  depth-0 **`:node`** encoding).
- Not a recursive expansion of `ft/deep` / `hamt/bitmap` cells as if they were
  the value (those are implementation spine; reconstruct on materialize).
- Not a leaf-pack / byte-range of a large blob (out of scope; large values use
  `:node` walk or stay over budget as a single item).

### Laws

| # | Law | Meaning |
|---|-----|---------|
| **L1 Universality** | Every first-class value type supports `value → literal` and `literal → value` with hash fidelity. | No core value type is “literal-incapable.” |
| **L2 Realized completeness** | A literal for hash `H` encodes the complete realized content of the value at `H`. | Nested values appear realized (recursively), not as bare child hashes, unless an explicit truncation/ref policy applies. |
| **L3 Type fidelity** | The literal carries enough type information to materialize the same value kind. | e.g. string vs vector of chars are distinct. |
| **L4 Spine freedom** | Materialize need not reproduce the sender’s intermediate FT/HAMT node hashes. | Only the **value** hash `H` must match; spine is reconstructed “as possible.” |
| **L5 Coverage** | Shipping a literal for `H` covers `H` and all store nodes that materialize will create under `H`. | Pack/write-back need not also send those descendants as separate items. |

### Intermediate store nodes (`ft/*`, `hamt/*`)

These entries exist in the durable store and may still move as depth-0 **`:node`**
items when the pack walk descends (e.g. parent not literalized).

**MVP (value literals first):**

- When a parent **value** is sent as a literal, intermediates under it are
  **skipped** (L5) and rebuilt on the receiver.
- When a parent is sent as `:node`, intermediates appear as ordinary node puts
  via `child-hashes` walk.
- L1 for **value** types is the hard requirement for 2b / 2b′.

**Intermediate literals (2c′ — shipped):**

If an intermediate node’s content hash is determined by a **realized measure**
(e.g. FT/HAMT `elements_fuse` over leaves) such that materializing “the
complete realized content under this cell” rebuilds **some** valid spine with
**the same hash**, then that intermediate may also ship as a literal.

| Why | Effect |
|-----|--------|
| Bottom out early | Pack walk can emit one compact literal for an `ft/deep` (or similar) as soon as its realized payload fits, instead of walking every child cell as `:node`. |
| Same laws | Completeness + type + hash fidelity; spine under the intermediate need not match sender layout (L4 applied at that node). |
| Gate | Only where reconstruction is **assured** (dry-run hash). If not assured, keep depth-0 `:node`. |

See §2c′ notes for type → body → rebuild table.

### Materialize (receiver)

```
materialize(literal):
  case type:
    scalar  → put-scalar!(type, data)
    string  → string-with-store(realized-string)
    blob    → blob-with-store(realized-bytes)
    vector  → vector-with-store(map materialize elements)
    map     → hash-map-with-store(…)
    set     → dacite-set-with-store(…)
  assert content_hash == claimed_hash   ; when strict
  return hash
```

Constructors already allocate whatever FT/HAMT nodes they need. That is the
only reconstruction required.

### Relation to Layer 1 encodings (wire items)

| Item encoding | Meaning |
|---------------|---------|
| **`:node`** | Raw store entry `[type data]` with child hashes; `s-put` as today. Used for spine cells and for values not expanded to literals. |
| **`:literal`** | Realized value form + claimed hash; materialize via constructors (L1–L5). |

Packing **policy** chooses which needed hashes become literals vs nodes (budget,
size, already-flushed set). The **law** is that every value *can* be a literal.

---

## Two layers

### Layer 1 — Per needed hash

For each hash the peer needs, send one item that installs it (a literal may also
install covered descendants via materialize):

```
for needed hash H with entry N = s-get(H):
  if value-node?(N) and fits-literal?(realized(N), budget):
    emit { :encoding :literal, :hash H, :type …, :body realized… }
  else
    emit { :encoding :node, :hash H, :body N }
```

Default **budget = 1024** (tunable; also guides Layer 2). Prefer literal when the
realized form fits and coverage saves descendant sends.

**No leaf-packs / fragments.** Large values: walk with `:node` items, or one
oversized literal if policy allows. No separate “range of a blob” wire kind in MVP.
Durable `ft/digit` / `ft/node` pages are now the same sequence literals
(see `docs/design/dense-sequence-leaves.md`); packing no longer inflates
one-element leaves on materialize of a packed page.

### Layer 2 — Chunking (pool → ship)

Layer 1 emits a stream of items. Layer 2 only batches them.

**Soft budget (MVP / 2e):**

- Append until **sent** size ≥ budget (wire-v1 bytes on the default GET/POST;
  EDN length only when `Accept: application/edn`), then seal.
- Include the item that crossed the threshold. A last item that is itself a
  ≤1k literal can push the chunk toward **~2 × budget**.
- Flush the last partial chunk when the transfer unit finishes.
- A single oversized item ships alone.
- A node is a **literal** iff its complete realized item is ≤ budget (not
  2×). Overshoot is a chunk property, not a per-item ticket.

```
needed hashes → Layer 1 (literal | node) → items → Layer 2 pack → HTTP
```

**Envelope sketch (EDN):**

```clojure
{:dacite.wire/chunk-v1 true
 :budget 1024
 :items [/* {:encoding :node|:literal, :hash …, …} */]}
```

**HTTP sketch:**

| Role | Idea |
|------|------|
| Send | `POST /nodes` — one body = one chunk |
| Read | `GET /node/{hex}` → **one** chunk: encode `hex`, then **BFS** under it until soft budget seals |
| Bulk (demoted) | `POST /nodes/get` — full remaining subgraph; admin/sync only |

**Read path (shipped):** pack-filled single-node get. Client remote `s-get`
applies the chunk into a pack-local cache, then returns the node. Further
descendant misses pack-fill their own neighborhoods. Walk order is **BFS**
(partial-value friendly); DFS may be offered later as a parameter.

## Composition with write-back cache

| Concern | Where |
|---------|--------|
| What is missing / what to flush | Client write-back / local cache |
| Encode each hash as `:literal` or `:node` | Layer 1 |
| Batch until ≥ budget; flush remainder | Layer 2 |
| Mark covered hashes flushed when a literal materializes a subgraph | L5 |

## Parameters

| Name | Default | Role |
|------|---------|------|
| soft budget (`pack/default-budget`, HTTP and peers; durable stores use `chunk/durable-budget`, **1024**) | **4096** (was 1024 until M1.1a; at least `lit/page-budget`, tested) | Soft Layer 2 threshold; cue for literal vs node (2d). Budget **0** is a single item (the asked hash). |

Reproduce: `cd impl/clojure && clojure -M:dev -m dacite.bench.todo-bw --budget-sweep`.

## Implementation order

| Step | Scope |
|------|--------|
| **2a** | `:node` only + soft-budget chunks. **Done.** |
| **2b** | Realized literals for scalars / string / blob / map / set / vector (host-roundtrip + hash check); write-back coverage. **Done (core value types).** |
| **2b′** | Systematic `literal-of` / `materialize-literal!`, recursive nested `{:type :body}` forms, tests per value type + nested/empty/todo. **Done.** |
| **2c** | Large trees / blobs: cheap size cue gate; refuse root literal and walk `:node` + child literals; `encode-summary`. **Done.** |
| **2c′** | **Intermediate literals** (`ft/*`, `hamt/*`) as ordered leaf/entry payloads; rebuild + dry-run hash gate. **Done.** |
| **2d** | Budget sweep; measured default **1024** (history: the default is 4096 since M1.1a). **Done.** |
| **2e** | Seal `pack-under` / `pack-items` on **sent** (wire-v1) bytes; literal gate ≤ 1k. **Done.** |
| **2f** | Layer 1 gate = `size-bytes`; nested `run`/`repeat` on sequence literals. **Done.** |

### 2b notes (shipped)

- `encode-item` uses realized host bodies and dry-run hash check.
- Nested values that already round-trip as host EDN work; recursive typed tags
  (`[:v [[:s "a"] …]]`) are the clearer long-term wire form (2b′).
- Spine types stay `:node` only when the walk reaches them; value literals skip them.
- `*verify-literal-hash*` enforces L2 on receive when enabled.

### 2b′ notes (shipped)

- `literal-of` returns `{:type t :body b}` for every value type; collection
  bodies are recursive typed forms (not flat host EDN alone).
- `materialize-literal!` always uses constructors; accepts recursive forms and
  2b flat host bodies for wire compat.
- `encode-item` / `encode-reachable` use `literal-of` + dry-run hash check + budget.
- Spine types (`ft/*`, `hamt/*`) gain leaf-payload forms in 2c′ (dry-run gated).

### 2c notes (shipped)

**Refuse-literal policy** (`encode-item`):

1. Spine / non-value → `:node`
2. **`size-cue` (`:size-bytes`) > budget** → `:node` without building `literal-of` or dry-run
3. Build realized form (sequence bodies as `run` / `repeat`); dry-run hash fail → `:node`
4. Else `:literal`. Layer 1 does **not** measure wire-item size (2f). Layer 2 still seals on sent bytes and will not append a non-first item that would push the chunk to ≥ 2× budget.

**Mixed walk:** large parent as `:node` → descend `child-hashes`; small children still `:literal`.

**Helpers:** `clearly-oversized?`, `encode-summary` / `summarize-items` for benches.

**Measured examples (default or tight budget):**

| Case | Behavior |
|------|----------|
| 3000-char string @ 1024 | root `:node` + FT nodes + char literal(s) |
| 40 short strings @ 200 | root `:node` + 40 string literals + spine nodes |
| same vector @ 500 | size cue fits but recursive wire > 2×budget → mixed walk |
| todo seed @ 1024 | still one root `:literal` |

### 2c′ notes (shipped)

Intermediate spine nodes may ship as literals whose **body is ordered leaf
content** (value literals), not the raw child-hash spine:

| Type | Body | Rebuild |
|------|------|---------|
| `ft/empty` | `[]` | `ft-empty` |
| `ft/digit` | leaf lits | digit of bare leaf hashes |
| `ft/deep` (and try `ft/node`) | leaf lits | `ft-from-value-hashes` (conj-right) |
| `hamt/empty` | `[]` | empty |
| `hamt/entry` | `[k-lit v-lit]` | entry node |
| `hamt/bitmap` | `[[k v]…]` | `hamt-from-entries` (only when routing matches) |

**Gate:** same as values — budget + dry-run `materialize = claimed hash`. Bitmaps
that do not round-trip stay `:node`.

**Win:** large parent as `:node` → walk hits an `ft/digit` / `ft/deep` that fits
→ one intermediate literal instead of many child cells.

### 2d notes (shipped)

**Default soft budget: 4096 bytes** (`pack/default-budget`; it was 1024 when this section was written and until M1.1a raised the leaf page to 4 KiB; the sweep below was run at 1 KiB pages).

Measured with `dacite.bench.todo-bw --budget-sweep` (encode matrix + live
write-back suite). Representative results:

**Encode-side** (items / chunks / approx EDN bytes for full `encode-reachable`):

| Fixture | 256 | 512 | **1024** | 2048 | 4096 |
|---------|-----|-----|----------|------|------|
| todo seed (5 items) | 9 it / 8 ch | **1 / 1** | **1 / 1** | 1 / 1 | 1 / 1 |
| vector 40 strings | 44 / 24 | 29 / 9 | **1 / 1** | 1 / 1 | 1 / 1 |
| string 3000 chars | 13 / 10 | 13 / 9 | 13 / 7 | 13 / 6 | **1 / 1** |
| vector 200 i64 | 214 / 113 | 158 / 47 | 158 / 22 | 8 / 3 | **1 / 1** |

**Live write-back** (todo suite totals: seed + add + reload):

| Budget | requests | bytes-sent | bytes-recv |
|--------|----------|------------|------------|
| 256 | 24 | ~6500 | ~6100 |
| 512 | 9 | ~3300 | ~3000 |
| **1024** | **6** | **~2400** | **~1500** |
| 2048 | 6 | ~2400 | ~1500 |
| 4096 | 6 | ~2400 | ~1500 |

**Why 1024 (not 512 or 4096):**

- **256** — too fragmented: many small POSTs/GETs on interactive paths.
- **512** — collapses todo seed encode, but still multi-chunk for mid-size
  collections (e.g. 40 strings); live suite still pays extra vs 1024.
- **1024** — first budget that minifies the **interactive todo suite** (6
  requests) *and* collapses the 40-string vector to one root literal.
- **2048 / 4096** — help large values (200-vector, 3k string) on pure encode,
  but **no further win** on the live todo suite; larger per-request spikes.

Larger budgets remain available per request (`:budget` on pack APIs). The
default is tuned for small interactive values with progressive fill on large
ones (2c refuse-literal + BFS pack-under).

### 2e notes (shipped)

**Seal on sent bytes.** Default GET/POST uses wire-v1. `pack-under` and
`pack-items` measure `encode-pack-edn` length, not EDN `pr-str` of hashes.
EDN `Accept` still seals on EDN length. Before 2e, a 1893-char string GET
sealed after two spine `:node`s (EDN 1093, **286** binary bytes) and never
reached `ft/digit` / `char` leaves.

**Literal gate = budget.** A node is `:literal` iff the complete realized
item is ≤ 1024 wire bytes (and dry-run hash matches), even if the chunk is
already partly full. Include-then-seal then lets that last item push the
body toward **~2k**.

**Measured (JVM HTTP, seed 5 todos + 1893-char title at index 5):**

| Walk | Before 2e | After 2e |
|---|---|---|
| Collapsed explorer list | 9 req | 2 |
| Warm open item 5 (64-char preview) | +10 | +7 |
| Cold `as-str` of that title | 52 | 42 |
| `pack-under` of the string (wire) | 286 B, 2 `:node`s | ~1.9 kB, mixed nodes+literals |

`ft/node` of 2–32 leaves rebuilds with `make-node!` (hash matches) so those
nodes are literals. After a fat `:node` crosses 1k, the walk keeps
**children-first** until ~2k — a 64-char string prefix fits in one GET.

Remaining-budget skip-if-does-not-fit and GET `have` are deferred.

### 2f notes (shipped)

**Layer 1 gate = `size-bytes`.** `encode-item` emits `:literal` when the cached
leaf-sum is ≤ budget and dry-run hash matches. Framing (~37 byte item
envelope + run headers) can push the sent item slightly past 1024; that is
the existing soft-budget overshoot, not a second gate.

**Type `run` / value `repeat` (nested Lits only).** Sequence bodies
(`vector`, `set`, `ft/*`) collapse contiguous same-type leaves:

| Form | When | Body |
|------|------|------|
| `run` (`0x50`) | ≥2 same type, mixed values | packed inner payloads (char = UTF-8) |
| `repeat` (`0x51`) | ≥2 same type **and** equal values | `n` + one payload |
| unwrapped lit | n = 1 | unchanged |

Item `:type` stays the store type (`ft/node`, `vector`, …). No `string/node`.
Maps / HAMT pairs are not pair-RLE’d. Public `string` / `blob` stay one host
body; char/byte RLE appears on `ft/*` cells when the collection itself is
oversize.

A 24-char `ft/node` of `\x` is a `repeat`; mixed text `"aaabbc"` is one char
`run` (not three repeats). An 800-char span with `size-bytes = 800` is one
`ft/*` literal.

## Non-goals (MVP)

- Reintroducing value-layer collection inlining (durable store stays pure FT/HAMT)
- Leaf-pack / fragment / conj-into-partial-root protocols
- Hard budget (reject items that would exceed budget)
- Binary wire as the first milestone (EDN envelopes OK for MVP)
- Shipping intermediate FT/HAMT cells inside a value’s literal body

## Binary wire (interop)

Normative draft: **[docs/spec/wire-v1.md](../spec/wire-v1.md)**.

- **Chunk-only** transport (no separate single-entry message type).
- Items are **node** or **literal** (same Layer 1 laws as EDN packs).
- Version once per chunk envelope; fixtures under `fixtures/wire-v1/`.
- EDN remains debug / transition; multi-language ports should target wire-v1.
- Legacy `dacite.value.serial` is directional only, not the port contract.

## Open questions (proposed defaults)

1. Strict hash verification on receive: **yes in tests**, optional flag for demos.
2. Wire tags: full type strings (`"vector"`) vs short (`:v`, `:s`) — either, as long as type fidelity (L3) holds.
3. Truncation inside a large collection (some elements as `{:ref hex}`): **defer**; MVP is full realized or fall back to `:node` walk.
4. Claimed hash on the item: **keep** + verify (bugs and hostile peers).
5. Intermediate literals (2c′): FT digit/single/deep and many hamt bitmaps assured via rebuild+dry-run; some bitmaps stay `:node` when routing differs.

## Relation to prior work

- **Phase 1:** removed value-layer `:inline` so collections stay pure FT/HAMT.
- **Write-back / stats:** client policy; packing sits under remote flush/fetch.
- **Archived `inline_under`:** superseded by realized literals + Layer 2 chunks.
- **Earlier “structural recursive terms” sketch** (encode `ft/deep` as nested
  terms): **superseded**. Literals are realized values; spine is reconstructed,
  not mirrored on the wire.

---

## 2g. Leaf page budget: 4 KiB (M1.1a, decided by Jonathan, Nov 2 2026)

`lit/page-budget` (the payload bytes an `ft/digit` or `ft/node` page holds) was 1024. It is now **4096**, and a string or blob counts its length + 5 against the budget (its wire framing). It is a separate knob from the soft pack chunk budget (`pack/default-budget`, 4096 since the PR after #9; it was 1024) and from the largest literal (`pack/default-max-literal`, one frame payload).

**No value hash changes.** A node hashes `(type, elements-fuse)`; a budget changes only how elements are grouped into pages. Eight shapes were hashed on `main` and on the branch and are identical, and a test pins seven of them (`value-hashes-are-the-same-as-before-the-4-kib-leaf-budget`). The hash of an inner page depends on its grouping, so the fixtures that name inner pages (`item-stream-*`, four `wire-v1` `chunk-node-*` message files) were regenerated; no `hash.hex` of `wire-v1` and no root hash of a peer fixture moved.

**Data** (`docs/notes/page-size-measurements.md`, bench `dev/page_size_bench.clj`), 1 KiB to 4 KiB: a 100 KB string 108 to 29 nodes and 9% fewer bytes; a 300 KB blob 312 to 78 and 9% fewer; 4 000 ints 55 to 17; 8 000 i64 103 to 28; a one-element edit adds about twice the bytes. The largest node item is 4.2 KB (a spine or bitmap page, 32 refs, is smaller), under the 8192 minimum frame. 16 KiB was ruled out: its node items are 16.5 KB, over one payload (16 378 bytes).

**Why not 8 KiB.** (2 KiB was not measured.) At 8 KiB a node item is 8.3 KB, so the smallest allowed frame would have to be 16 KiB and could not be negotiated down, and a one-element edit adds 12 to 28 KB.

**Build cost.** Building a page one element at a time was quadratic in the budget (each append re-expanded the page and hashed every element again); at 4 KiB that took seconds for a few thousand elements. `append-item` now rewrites only the last group and the page measure is combined incrementally, so build time at 4 KiB is about that at 1 KiB (8 000 i64: 3.9 s before, 0.18 s now). `ft-nth` reads inside the page body (`page-nth`) and interns one element.

**Chunk budget.** `pack/default-budget` was 1024 until it became 4096 (the PR after #9). A 4 KiB page is not a literal under a 1 KiB gate, so the first GET of a long string carries its header and spine and the pages follow. Decided in the review of PR #9: raise it to the page size (4096, its own constant, with a test that it is at least `lit/page-budget`), because it moves every pack chunk and many size tests. A chunk is at most the budget plus one item. **Measured cost:** the seed catalog in a chunked durable store (`library-storage`) is 9 entries and 27 086 bytes on disk at 4096, against 31 entries and 18 381 bytes at 1024 (wire bytes 10 292 against 7 113): a literal of 4 KiB repeats what its entries share. The HTTP first GET is what the raise is for, so the durable stores got a smaller budget of their own (decided, next paragraph).

**Decided: 4 KiB for HTTP and peers, 1 KiB for durable stores.** The file, LMDB and IndexedDB stores chunk with `chunk/durable-budget` (1024), a constant of their own: on disk a 4 KiB literal repeats what its entries share (the seed catalog is 27 086 bytes at 4096, 18 381 at 1024; 31 entries against 9). HTTP and peers keep `pack/default-budget` (4096).
