# Dacite Roots (Design Note, Draft)

Status: draft. Owner: Jonathan Claggett (design lead).
**Revised Dec 15, 2026** (Jonathan, with Grok Bot), in the dsync design session. Roots sit in a layer above the content-addressed memory. One Root memory has one root. The root lives in a reserved slot, moves only by an authorized, signed compare-and-set, and is read-only to remote peers. The first user is dsync.
**Pointer (Nov 9).** The peering plan no longer treats the origin as a peer directory. A root is a mutable reference a named peer publishes.
**History (Nov 5).** The Nov 5 sketch (publish, query, suggest) is kept below, marked where Dec 15 supersedes it.
**Spec only: no code, no frozen wire format.** Message shapes below are sketches to think with, not a protocol.

## Revision, Dec 15, 2026

Decisions from the design session:

1. **Model.** A Dacite Store is content-addressable memory, like RAM. References of any kind live in a layer above it.
2. **Two APIs.** A pure memory has put and get. A Root memory is a pure memory plus one root slot, with read-root, compare-and-set (authorized) and watch.
3. **Naming is open.** Working terms in this note: "pure memory" and "Root memory".
4. **One root.** One root pointer per Root memory. It can point to a map of named values, which gives any number of named refs.
5. **One atomic op below.** The low layer gains exactly one atomic op: compare-and-set on a reserved slot. The proposed slot is the zero key.
6. **Authorization from the start.** Compare-and-set requires authorization. The slot holds a small signed root record.
7. **Remote is read-only.** Over `dacite-roots`, a remote peer may query and watch a root. Compare-and-set stays local. The suggest flow is deferred.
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
| **Root memory** | pure memory, plus read-root, compare-and-set (authorized), watch | Adds one root slot. |

- **Only a Root memory can safely garbage-collect.** GC starts from the root and keeps what is reachable. A pure memory does not know what is live. So LRU and remote memories are naturally pure. (Book chapter 4, section 4.6, already puts GC with roots.)
- **Watch** is part of the Root API. In one process it is free (local callbacks). Two processes sharing one LMDB or file memory need polling or a file watcher. See open question 3.
- **Compare-and-set is authorized.** See "Authorization" below.

## One root, many names

Logically, a Root memory has one root pointer. That root can point to a map of named values. So one root holds any number of named refs.

The cost: unrelated refs share one compare-and-set. Two writers that change different names still conflict. Since the root is a map, retry or merge is easy.

This answers old open question 1 for now: a single root, not named slots.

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
- The signature covers the root hash and `seq`.
- **Ed25519** is the proposed signature scheme. It is standard and small, and Node `crypto` and Java 15+ support it natively. The design does not depend on this choice.

**Authorizer hook.** A Root memory is built with an authorizer. It decides which keys may read and which may write. Same hook, separate rules for read and write.

**Reads are weak protection by themselves.** A root hash is useless without `get`. Real read protection lives at `get`, or in encryption. Watch counts as a read.

**dsync v1 policy.** Reads are open to anyone who can reach the peer. Writes are allowed only for the owner's key.

**Signed roots answer old open question 2.** Any peer can relay a root. The receiver checks the signature itself, so it does not have to trust the relay.

*Nov 5 note, updated:* "Roots are claims, not proofs" still holds for currency. A signature proves who wrote a root, not that it is the latest. The `seq` rule covers order.

## Remote roots

Roots share the peer connection and use their own channel, `"dacite-roots"`, beside `"dacite-peer"`. The channel rules are unchanged from Nov 5 (see below).

Over `dacite-roots`, a remote peer may only **query** and **watch** a root. Compare-and-set stays local. The suggest flow is deferred. One-way sync does not need it.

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
- **Flow control and message size are per channel.** Roots messages are small, so neither should matter in practice.
- *Superseded for now (Dec 15):* "A suggestion makes the server a `get` client of the suggester." That dependency belongs to the deferred suggest flow.

The transport already knows the channel. `dacite.peer.transport/roots-channel` is `"dacite-roots"`, and the browser and nbb transports open it. No roots messages exist yet.

## Message shapes (sketch)

Illustrative only. Names, keys, codec and framing are open. The likely direction is the same as peer-v1 section 2: a small Dacite map in the wire-v1 profile.

Revised Dec 15: the `root` message carries the signed root record.

```clojure
;; Query. Request/response by id.
{:type :root-query   :id 1}
{:type :root         :id 1 :value {"record" {"root" <hash-ref | nil>
                                            "seq"  <u64>
                                            "key"  <signer public key>
                                            "sig"  <signature>}}}

;; Watch: the peer asks to hear changes.
{:type :root-watch   :id 2}
{:type :root         :id 2 :value {"record" {...}}}     ;; and again on each change
{:type :root-unwatch :id 2}

{:type :error :id 2 :value {"code" "..." "message" "..."}}

;; Deferred (Dec 15): root-suggest and root-suggest-result, with "base".
;; See "The suggest flow" below.
```

Notes:

- **`seq` is required and only goes up.** Watchers drop any `root` whose `seq` is less than or equal to the highest seen. A late or reordered delivery cannot roll a watcher backwards.
- **The receiver verifies `sig`** against `key`, and checks `key` against the keys it trusts for this root.
- *Nov 5, deferred:* `base` was the CAS expectation for a suggestion, checked at apply time. `nil` meant "no root yet".

## The suggest flow (deferred, Dec 15)

*Kept as history. Not part of the smallest slice.*

In the Nov 5 sketch, a trusted peer sends `root-suggest {R, base}`. The publisher checks trust and a size/quota budget, pulls R with `get` over `dacite-peer`, verifies every entry, checks the closure, and then does its own compare-and-set. If the current root is no longer `base`, it declines with `stale-base`. Old open questions 3 to 7 are about this flow and are deferred with it.

The Nov 5 trust model said the same thing Dec 15 keeps: a root changes only by the publisher's own compare-and-set, under its own authorization rules. An unknown peer may query and watch. A suggestion is advice and cannot move the root.

## Smallest slice for dsync

Build:

1. **Reserved-slot compare-and-set** on mem, file and LMDB memories. One atomic op.
2. **Signed root record** `{root, seq, key, sig}`, with Ed25519 and a strictly increasing `seq`.
3. **Authorizer hook**, with the dsync v1 policy: reads open, writes owner key only.
4. **Local read-root and watch** on a Root memory.
5. **`root-query` and `root-watch`** over `dacite-roots`, returning the signed record.

Out of scope for this slice:

- The suggest flow, and remote compare-and-set.
- Named slots. One root, holding a map, is enough.
- Peer discovery. dsync v1 uses an explicit address.
- Tighter read rules, other key types, and key distribution.
- Cross-process watch, unless dsync turns out to need it.
- Renaming.

Not painting into a corner: the authorizer hook, signed records and monotonic `seq` are in place from day one. Tighter read rules, other key types and the suggest flow can be added later.

## Out of scope for now

- The full protocol: message set, keys, codec, framing, error codes, versioning, fixtures, conformance rules.
- Root discovery. A peer list is a value at a root, above peering. mDNS and a configured list of peer URLs are later ways to learn a URL.
- How signed roots meet `docs/authorization.allium`. That model is referenced, not redesigned.

## Open questions

1. **Naming.** Rename Stores and Rooted Stores? Ideas: "Dacite Cache" vs "Dacite Refs/Roots". Grok Bot suggested "Memory" over "Cache", since cache implies discardable, and "Root" over "Ref", since there is one. Not decided.
2. **Key management and distribution.** How does a writer get its key, and how do watchers learn which keys to trust?
3. **Cross-process watch.** Polling or a file watcher, when two processes share one LMDB or file memory?
4. **Where `seq` lives.** In the signed record, chosen by the writer, or assigned by the slot?
5. **The reserved slot.** Is the zero key stored inside the content memory, or beside it (today: `ROOT` file, LMDB `meta`)? And does the zero digest need a rule, given that digests are not injective?

Answered or deferred:

- Old 1 (named slot or single root): single root, Dec 15.
- Old 2 (signed answers, so a root can be relayed): yes, signed root records, Dec 15.
- Old 3 to 7 (suggest flow): deferred with the suggest flow.

## Where this connects

- `docs/plan/peering.md`: M3.1 and M3.2 (named channels). Peering phase 2 comes after the roots layer.
- `docs/spec/peer-v1.md`: section 5 (named channels, close rules), section 6 (`get`), section 12 (verification, read-only rule).
- `docs/design/peering-design-note.md`: peers serve only reads. Root updates are the roots layer.
- `docs/book/04-rooted-stores/chapter.md`: the rooted store contract (CAS, watches, GC).
- `docs/book/02-hash-fusion/chapter.md`: SL(2, F_p) states, the identity, and the digest.
- `impl/clojure/src/dacite/rooted.cljc`: `RootedStore`, `IRootCell` (mem, file, LMDB).
- `docs/authorization.allium`: the authorization model a root update must still satisfy.
