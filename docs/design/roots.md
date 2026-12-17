# Dacite Roots (Design Note, Draft)

Status: draft. Owner: Jonathan Claggett (design lead).
**Revised Dec 16, 2026** (Jonathan, with Grok Bot). The three root calls take an optional `path`. Authorized compare-and-set works for local and remote callers, as a signed path compare-and-set. Every roots request and response is one Dacite value.
**Revised Dec 15, 2026** (Jonathan, with Grok Bot), in the dsync design session. Roots sit in a layer above the content-addressed memory. One Root memory has one root. The root lives in a reserved slot, and moves only by an authorized, signed compare-and-set. The first user is dsync. *Dec 15 also said remote peers are read-only. Dec 16 supersedes that.*
**Pointer (Nov 9).** The peering plan no longer treats the origin as a peer directory. A root is a mutable reference a named peer publishes.
**History (Nov 5).** The Nov 5 sketch (publish, query, suggest) is kept below, marked where later revisions supersede it.
**Spec only: no code, no frozen wire format.** Message shapes below are sketches to think with, not a protocol.

## Revision, Dec 16, 2026

Decisions from Jonathan:

1. **Paths.** `get-root`, `watch-root` and compare-and-set take an optional `path`, a Dacite vector into the root value. An empty or absent path means the whole root.
2. **Missing path on read.** `get-root` on a missing path returns nil, not an error.
3. **Compare-and-set on paths.** A missing key in an existing map counts as nil and may be created. *Updated later on Dec 16:* a path compare-and-set with old nil creates missing intermediate maps, following the lens pattern. A path that runs into a leaf fails with its own reason, `:path-blocked`.
4. **Path watches.** A path watcher hears only when the sub-value at its path changes.
5. **Remote compare-and-set.** Authorized compare-and-set works for local and remote callers alike. This supersedes Dec 15 item 7 (remote is read-only, compare-and-set stays local) and brings back the suggest flow as a signed path compare-and-set.
6. **Authorizer and paths.** The authorizer receives the path, so per-subtree permissions can come later without an API change.
7. **Requests are Dacite values.** Every roots request and response is one Dacite value, sent as a literal when small and as a hash when large.
8. **Size cap.** Requests in hash form from untrusted peers have a size cap. Trusted peers are not capped.
9. **Trusted peer (PROPOSED, pending Jonathan's confirmation).** Trust is per key, not per connection.

## Revision, Dec 15, 2026

Decisions from the design session:

1. **Model.** A Dacite Store is content-addressable memory, like RAM. References of any kind live in a layer above it.
2. **Two APIs.** A pure memory has put and get. A Root memory is a pure memory plus one root slot, with read-root, compare-and-set (authorized) and watch.
3. **Naming is open.** Working terms in this note: "pure memory" and "Root memory".
4. **One root.** One root pointer per Root memory. It can point to a map of named values, which gives any number of named refs.
5. **One atomic op below.** The low layer gains exactly one atomic op: compare-and-set on a reserved slot. The proposed slot is the zero key.
6. **Authorization from the start.** Compare-and-set requires authorization. The slot holds a small signed root record.
7. ~~**Remote is read-only.** Over `dacite-roots`, a remote peer may query and watch a root. Compare-and-set stays local. The suggest flow is deferred.~~ *Superseded Dec 16: authorized compare-and-set works for remote callers too.*
8. **First user: dsync**, an rsync-like one-way directory mirror.
9. **Goal.** The smallest roots implementation that unblocks dsync, without painting into a corner.

## Model: memory below, references above

Entries are immutable and content-addressed. A store of entries works like RAM: you put content at its address and get it back by address. Nothing in it points to "the current value".

A **root** is the one mutable thing: a reference that names the current value. References are not content, so they belong in a layer above the memory. The existing Rooted Store (`docs/book/04-rooted-stores/chapter.md`) is that layer today.

Peering (`docs/spec/peer-v1.md`) moves entries safely between peers that do not trust each other, and serves only reads. Peering does not say how a peer learns the current root. That is the roots layer.

*Nov 5 framing, superseded in part:* the Nov 5 note said the origin keeps the root (`GET /root`, `POST /root/cas`, `GET /events`). The HTTP origin was removed in November. A named peer holds the root now.

## Two APIs

| API | Operations | Notes |
|---|---|---|
| **Pure memory** | put, get | Content-addressed. Puts are idempotent, so they need no atomic update. |
| **Root memory** | pure memory, plus get-root, compare-and-set (authorized), watch-root | Adds one root slot. Each call takes an optional `path` (Dec 16). |

- **Only a Root memory can safely garbage-collect.** GC starts from the root and keeps what is reachable. A pure memory does not know what is live. So LRU and remote memories are naturally pure. (Book chapter 4, section 4.6, already puts GC with roots.)
- **Watch** is part of the Root API. In one process it is free (local callbacks). Two processes sharing one LMDB or file memory need polling or a file watcher. See open question 3.
- **Compare-and-set is authorized**, for local and remote callers. See "Authorization" below.

## One root, many names

Logically, a Root memory has one root pointer. That root can point to a map of named values. So one root holds any number of named refs.

The cost, as noted Dec 15: unrelated refs share one compare-and-set. Two writers that change different names still conflict. Paths fix this (Dec 16): a path compare-and-set compares only the sub-value at its path.

This answers old open question 1 for now: a single root, not named slots.

## Paths (Dec 16)

`get-root`, `watch-root` and compare-and-set take an optional `path`. The path is a Dacite vector pointing down into the root value. An empty or absent path means the whole root.

**Precedent.** Book chapter 4, section 4.8, describes lenses: `(s/lens rs path)` gives the same rooted-store API aimed at a nested path, still over one cell. A lens reads with `get-in` and writes with `assoc-in`. Path calls are that idea moved into the API itself, instead of a lens object. Path calls follow the lens pattern for missing intermediate maps (created). They differ on a path that runs into a leaf: lenses throw, path calls return `:path-blocked`.

**Benefit.** A path compare-and-set compares only the sub-value at the path. Writers on paths that do not overlap do not conflict. This removes the shared-CAS cost of one root.

**Reads.** `get-root` on a missing path returns nil, not an error.

**Compare-and-set rules.**

| Case | Result |
|---|---|
| Missing key inside an existing map | Treated as nil. A compare-and-set with old nil may create it, like `assoc`. A read-then-CAS loop stays consistent with `get-root` returning nil. |
| Missing intermediate maps | Created, when old is nil. This follows the lens pattern (`v/assoc-in` creates intermediate maps). Decided later on Dec 16. We can change our minds later. |
| Path runs into a leaf, e.g. root `{:a 32}`, path `[:a :b :c]`, old nil, new 42 | Fails with its own reason, `:path-blocked`, separate from an ordinary mismatch. Today's lens code throws an error here, so it will need to change. |

**Watches.** A path watcher is notified only when the sub-value at its path changes, not on every root change. That is a cheap walk down the path on each root change. Lenses already fan root watches out this way.

**Paths over the network.** A path is a Dacite value, so it travels like any other: see "Requests are Dacite values".

## The reserved slot

A Root memory should work on top of any memory. But compare-and-set needs atomicity, and put and get do not give it. So the low layer gains exactly **one** atomic operation: compare-and-set on a **reserved slot**. A mem atom, LMDB and a file can each do this cheaply.

**Proposed slot: the zero key.** Every real hash is the digest of a state in SL(2, F_p), a 2x2 matrix with determinant 1 (`docs/book/02-hash-fusion/chapter.md`). The zero matrix has determinant 0, so it is not a state. Do not use the identity matrix: empty sequences hash to the identity.

Caveat, checked against the code: store keys are 32-byte **digests** of the 128-byte state, not the state itself. The digest is xor-linear and not injective. So the zero digest is not provably outside the set of real hashes, even though the zero matrix is outside SL(2, F_p). A real collision is very unlikely, and a reserved key is safe by rule anyway. See open question 5.

The zero key breaks the rule "key = hash of value". So:

- LRU eviction must never evict it.
- GC must never sweep it.
- A peer must never serve it over `dacite-peer`.
- Receivers must never hash-verify it.

Today's code keeps the root apart from content instead: a `ROOT` file, or the LMDB `meta` database. See open question 5.

## Authorization

Compare-and-set requires authorization from the start, so authorization is baked in.

**Signed root record.** The slot holds a small signed record:

    {"root" <hash-ref | nil>, "seq" <u64>, "key" <signer public key>, "sig" <signature>}

- `seq` only goes up. This keeps the Nov 5 `seq` rule: watchers keep the highest `seq` they have seen and drop anything less than or equal to it.
- The record signature covers the root hash and `seq`, so watchers can check who wrote the root.
- **Ed25519** is the proposed signature scheme. It is standard and small, and Node `crypto` and Java 15+ support it natively. The design does not depend on this choice.

**Authorizer hook.** A Root memory is built with an authorizer. It decides which keys may read and which may write. Same hook, separate rules for read and write.

**The authorizer receives the path** (Dec 16), along with the key, the action and the root. So per-subtree permissions, such as "this key may write `/docs`", can come later without an API change. In v1, the owner key may write any path.

**Reads are weak protection by themselves.** A root hash is useless without `get`. Real read protection lives at `get`, or in encryption. Watch counts as a read.

**dsync v1 policy.** Reads are open to anyone who can reach the peer. Writes are allowed only for the owner's key.

**Signed roots answer old open question 2.** Any peer can relay a root. The receiver checks the signature itself, so it does not have to trust the relay.

*Nov 5 note, updated:* "Roots are claims, not proofs" still holds for currency. A signature proves who wrote a root, not that it is the latest. The `seq` rule covers order.

## Remote roots (revised Dec 16)

Roots share the peer connection and use their own channel, `"dacite-roots"`, beside `"dacite-peer"`. The channel rules are unchanged from Nov 5 (see below).

Over `dacite-roots`, a remote peer may query and watch a root, with or without a path. It may also send an authorized compare-and-set. One rule covers local and remote callers: the signature authorizes the write.

*Dec 15, superseded:* remote peers could only query and watch, and compare-and-set stayed local.

**Signed path compare-and-set (the suggest flow, returned).**

1. The remote caller sends a signed request with the path, the expected old sub-value and the new sub-value's hash.
2. The server checks the signature and asks the authorizer, with the path.
3. The server pulls any nodes of the new value it does not have, over `dacite-peer`, and verifies them as usual.
4. The server does its own compare-and-set against the sub-value at the path, under the path rules above.
5. The server answers with the result, and tells watchers of the new root and its `seq`.

The server still moves its own root. The signature is what authorizes the change.

## Requests are Dacite values (Dec 16)

Every roots request and response is one Dacite value. The path, old, new, `seq` and the rest are fields inside it. Most requests are small, so most travel as literals.

- **Same network logic as any Dacite value.** A request or response travels as a literal when small enough, and as a hash when large. The same holds for parts of it, such as a large path.
- **Fetching a large request.** If a request arrives as a hash, the serving peer fetches the request, or the large parts it needs, from the requester over `dacite-peer`.
- **Thin frame.** A small frame stays outside the value, with a stream id and a message type, so a peer can route a message before decoding it.
- **One signature.** The signature covers the request value's hash. So one signature authorizes everything in it: path, old, new and `seq`.
- **Size cap.** A request in hash form from an untrusted peer has a size cap on what the server will fetch. Trusted peers are not capped.

**Trusted peer (PROPOSED, pending Jonathan's confirmation).** Trust is per key, not per connection. A request is trusted when it is signed by a key the authorizer accepts for that root. An IP address, a WebRTC connection and a signaling room token never count. Because the signature is over the request hash, the server can verify it and look up the key while holding only the hash, before fetching anything large.

## First user: dsync

dsync is an rsync-like, one-way directory mirror. Pipeline:

1. Local dsync runs on directory D.
2. Local dsync imports D into a local disk Dacite memory.
3. Local dsync watches D for changes and reimports changed files.
4. Local dsync runs a peer.
5. Remote dsync is pointed at that peer by an explicit address, and given a directory path. Discovery is deferred.
6. Remote dsync fetches the Dacite value into its local disk memory.
7. Remote dsync exports the value into the directory path. It compares the old root with the new one and touches only changed files, deletes included. It writes a temp file, then renames it.
8. Remote dsync watches the peer's root for changes.

Known limitation: each file is a blob, a finger tree of byte leaves cut by position (fixed-size runs). An insert near the start of a big file shifts every later leaf on reimport, so most of the file looks new. Appends and same-size edits are fine. This is fine for v1.

## One connection, its own channel

*(Nov 5 text, kept.)*

Roots does not open its own connection. It shares the peer connection (one `RTCPeerConnection`, one handshake) and uses its own **named channel, `"dacite-roots"`**, beside `"dacite-peer"`. The channel model, the transport interface and the close rules are in the WebRTC plan: `docs/plan/peering.md` (M3.1 and M3.2) and `docs/spec/peer-v1.md` section 5 (`dacite.peer.transport`: `ITransport`, `IChannel`).

- **Peering never sees a roots message, and roots never sees a peer frame.** A garbage message on `dacite-roots` cannot end a peer session.
- **Each channel's close ends only that layer.** A connection close ends both.
- **Flow control and message size are per channel.** Roots messages are usually small, so neither should matter in practice. A large request travels as a hash, and its content moves over `dacite-peer`.
- **A remote compare-and-set makes the server a `get` client of the caller.** The pull goes over `dacite-peer` of the same connection. That needs a node that is both a client and a responder on one connection, which M3.1 slice 1 does not build. *Dec 16: this matters again, once remote compare-and-set is built.*

The transport already knows the channel. `dacite.peer.transport/roots-channel` is `"dacite-roots"`, and the browser and nbb transports open it. No roots messages exist yet.

## Message shapes (sketch)

Illustrative only. Names, keys, codec and framing are open.

Revised Dec 16: each message is a thin frame around one Dacite value. The frame carries the stream id and a type for routing. The value carries the operation and its fields. A large value, or a large path inside it, is sent as a hash reference.

```clojure
;; Frame. Routes before the value is decoded.
{:stream 1 :kind :request  :body <request value | hash-ref>}
{:stream 1 :kind :response :body <response value | hash-ref>}

;; Request values.
{"op" "root-get"   "path" <vector | absent>}
{"op" "root-watch" "path" <vector | absent>}
{"op" "root-unwatch"}
{"op" "root-cas"   "path" <vector | absent>
                   "old"  <hash-ref | nil>      ;; expected sub-value at path
                   "new"  <hash-ref | nil>
                   "seq"  <u64>
                   "key"  <signer public key>
                   "sig"  <signature over this request value's hash>}

;; Response values.
{"op" "root" "path" <vector | absent>
             "value" <hash-ref | nil>            ;; sub-value at path; nil if missing
             "record" {"root" <hash-ref | nil> "seq" <u64>
                       "key" <signer public key> "sig" <signature>}}
                                                 ;; and again on each change at the path
{"op" "root-cas-result" "status" "applied" "seq" <u64>}
{"op" "root-cas-result" "status" "failed" "reason" "mismatch"}
{"op" "root-cas-result" "status" "failed" "reason" "path-blocked"}
{"op" "root-cas-result" "status" "failed" "reason" "unauthorized"}

{"op" "error" "code" "..." "message" "..."}
```

Notes:

- **`seq` is required and only goes up.** Watchers drop any `root` whose `seq` is less than or equal to the highest seen. A late or reordered delivery cannot roll a watcher backwards.
- **The receiver verifies the record `sig`** against `key`, and checks `key` against the keys it trusts for this root.
- **A compare-and-set is authorized by its own `sig`**, over the request value's hash. Whether that request `seq` is the caller's or must match the slot's is part of open question 4.
- *Nov 5:* `root-suggest` with `base` is replaced by `root-cas` with `path` and `old` (Dec 16).

## The suggest flow (history)

*Nov 5 sketch. Deferred Dec 15. Returned Dec 16 as the signed path compare-and-set under "Remote roots".*

In the Nov 5 sketch, a trusted peer sends `root-suggest {R, base}`. The publisher checks trust and a size/quota budget, pulls R with `get` over `dacite-peer`, verifies every entry, checks the closure, and then does its own compare-and-set. If the current root is no longer `base`, it declines with `stale-base`.

What carries over: the publisher still pulls and verifies the new value, and still does its own compare-and-set. What changes: `base` becomes `old` at a `path`, and trust comes from the signature and the authorizer. Old open questions 3 to 7 are about this flow. See open question 8.

The Nov 5 trust model said the same thing later revisions keep: a root changes only by the publisher's own compare-and-set, under its own authorization rules.

## Smallest slice for dsync

Build:

1. **Reserved-slot compare-and-set** on mem, file and LMDB memories. One atomic op.
2. **Signed root record** `{root, seq, key, sig}`, with Ed25519 and a strictly increasing `seq`.
3. **Authorizer hook**, with the dsync v1 policy: reads open, writes owner key only. It takes the path, even if v1 ignores it.
4. **Local get-root, compare-and-set and watch-root**, with the optional path and the path rules.
5. **`root-get` and `root-watch`**, with paths, over `dacite-roots`, returning the signed record. Requests and responses are Dacite values in a thin frame.

Designed, but not required for the dsync slice:

- **Remote compare-and-set.** dsync is one-way. It needs local compare-and-set on the serving side, and remote get and watch on the reading side.
- The size cap and the trusted-peer rule matter once remote compare-and-set, or large requests, are accepted.

Out of scope for this slice:

- Named slots. One root, holding a map and reached by paths, is enough.
- Peer discovery. dsync v1 uses an explicit address.
- Tighter read rules, per-subtree permissions, other key types, and key distribution.
- Cross-process watch, unless dsync turns out to need it.
- Renaming.

Not painting into a corner: the authorizer hook (with the path), signed records and requests, monotonic `seq`, and paths are in place from day one. Tighter read rules, other key types and remote compare-and-set can be added later.

## Out of scope for now

- The full protocol: message set, keys, codec, framing, error codes, versioning, fixtures, conformance rules.
- Root discovery. A peer list is a value at a root, above peering. mDNS and a configured list of peer URLs are later ways to learn a URL.
- How signed roots meet `docs/authorization.allium`. That model is referenced, not redesigned.

## Open questions

1. **Naming.** Rename Stores and Rooted Stores? Ideas: "Dacite Cache" vs "Dacite Refs/Roots". Grok Bot suggested "Memory" over "Cache", since cache implies discardable, and "Root" over "Ref", since there is one. Not decided.
2. **Key management and distribution.** How does a writer get its key, and how do watchers learn which keys to trust?
3. **Cross-process watch.** Polling or a file watcher, when two processes share one LMDB or file memory?
4. **Where `seq` lives.** In the signed record, chosen by the writer, or assigned by the slot? And what does `seq` in a compare-and-set request mean?
5. **The reserved slot.** Is the zero key stored inside the content memory, or beside it (today: `ROOT` file, LMDB `meta`)? And does the zero digest need a rule, given that digests are not injective?
6. **Trusted peer.** Confirm the proposed rule: trusted means signed by a key the authorizer accepts for that root.
7. **Deleting at a path.** Does a compare-and-set with new nil remove the key, like `dissoc`? Today's lenses do that.
8. **Old suggest questions.** May the server pull the new value from a peer other than the caller? Must the caller stay connected during the pull? What survives a roots-channel close? These return with remote compare-and-set.

Answered or deferred:

- Old 1 (named slot or single root): single root, Dec 15. Paths reach names inside it, Dec 16.
- Old 2 (signed answers, so a root can be relayed): yes, signed root records, Dec 15.
- Old 3 to 7 (suggest flow): deferred Dec 15, returned Dec 16 as signed path compare-and-set.
- 5 (the reserved slot): inside the content memory, under the zero key. Jonathan, Dec 16. Built by the reserved-slot PR: a put that names the zero key is rejected, and the slot is kept from GC, `retain-inner!`, LRU eviction and peer serving.
- 7 (deleting at a path): yes. A compare-and-set with new nil removes the key, like `dissoc` in lenses. Jonathan, Dec 16.
- Blocked lens writes: `reset!` and `swap!` on a lens whose path runs into a leaf return `:path-blocked`, as PR #103 does. Jonathan, Dec 16.
- Missing intermediate maps: a path compare-and-set with old nil creates them, following the lens pattern. Decided later on Dec 16. Jonathan noted we can change our minds later.

## Where this connects

- `docs/plan/peering.md`: M3.1 and M3.2 (named channels). Peering phase 2 comes after the roots layer.
- `docs/spec/peer-v1.md`: section 5 (named channels, close rules), section 6 (`get`), section 12 (verification, read-only rule).
- `docs/design/peering-design-note.md`: peers serve only reads. Root updates are the roots layer.
- `docs/book/04-rooted-stores/chapter.md`: the rooted store contract (CAS, watches, GC), and section 4.8 (lenses).
- `impl/clojure/src/dacite/store/lens.cljc`: the lens implementation.
- `docs/book/02-hash-fusion/chapter.md`: SL(2, F_p) states, the identity, and the digest.
- `impl/clojure/src/dacite/rooted.cljc`: `RootedStore`, `IRootCell` (mem, file, LMDB).
- `docs/authorization.allium`: the authorization model a root update must still satisfy.
