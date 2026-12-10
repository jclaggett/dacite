# Leaf page size measurements (M1.1a item 5)

**Decision (Jonathan, Nov 2 2026): 4 KiB** (`lit/page-budget` 4096, a string or blob counted as its length + 5). Reasons and consequences: `docs/design/leaf-chunking.md` 2g.

Bench: `impl/clojure/dev/page_size_bench.clj` (one JVM per budget: `BUDGETS=4096 clojure -M:dev -i dev/page_size_bench.clj`) and `impl/clojure/dev/page_size_degenerate.clj` (the shapes where payload and wire size differ most). Numbers below are from the final code (the +5 accounting, the incremental page append), measured Nov 2 2026 on the box.

**The value hash is the same at every budget** (7 of 7 shapes, at all four budgets, in each run), **and the same as on `main`** before this work (8 shapes compared; a test pins seven).

Per shape and `lit/page-budget`: nodes and bytes of a full reveal (`reveal/page-order`), the largest node item, the peer item stream (`items/encode-value`: items, bytes, largest item), nodes and bytes a one-element edit adds to a store that holds the old value, build time and encode time (ms).

| shape | budget | nodes | node bytes | max node item | stream items | stream bytes | max stream item | edit adds (nodes / bytes) | build ms | encode ms |
|---|---|---|---|---|---|---|---|---|---|---|
| string 100 KB | 1024 | 108 | 113 915 | 1 122 | 108 | 109 361 | 1 076 | 7 / 3 453 | 105 | 2 498 |
|  | 4096 | 29 | 103 681 | 4 184 | 29 | 102 531 | 4 138 | 5 / 6 771 | 101 | 72 |
|  | 8192 | 17 | 102 121 | 8 290 | 17 | 101 523 | 8 244 | 5 / 11 868 | 98 | 1 927 |
|  | 16384 | 11 | 101 341 | 16 482 | 11 | 101 249 | 16 482 | 5 / 22 599 | 88 | 1 231 |
| blob 100 KB (final code) | 4096 | 29 | 103 577 | 4 184 | 29 | 102 427 | 4 138 | 5 / 6 771 | 66 | 39 |
| blob 300 KB | 1024 | 312 | 339 229 | 1 118 | 287 | 323 653 | 14 384 | 7 / 3 033 | 228 | 25 264 |
|  | 4096 | 78 | 309 751 | 4 184 | 78 | 306 347 | 4 138 | 5 / 8 339 | 42 | 54 |
|  | 8192 | 41 | 305 089 | 8 286 | 41 | 303 387 | 8 240 | 5 / 12 628 | 307 | 119 |
|  | 16384 | 23 | 302 821 | 16 478 | 23 | 302 729 | 16 478 | 5 / 22 975 | 258 | 257 947 |
| vector 4k ints | 1024 | 55 | 38 836 | 830 | 8 | 32 690 | 15 872 | 5 / 2 067 | 86 | 172 |
|  | 4096 | 17 | 34 054 | 3 124 | 17 | 33 456 | 3 124 | 5 / 6 409 | 94 | 179 |
|  | 8192 | 11 | 33 298 | 5 660 | 11 | 32 976 | 5 660 | 5 / 11 673 | 112 | 258 |
|  | 16384 | 8 | 32 914 | 11 022 | 8 | 32 684 | 10 976 | 4 / 11 477 | 82 | 114 |
| vector 8k i64 | 1024 | 103 | 76 884 | 894 | 59 | 68 902 | 15 184 | 7 / 3 071 | 165 | 433 |
|  | 4096 | 28 | 67 440 | 3 894 | 28 | 66 336 | 3 848 | 5 / 6 761 | 179 | 358 |
|  | 8192 | 17 | 66 054 | 5 852 | 17 | 65 456 | 5 852 | 5 / 11 865 | 232 | 331 |
|  | 16384 | 11 | 65 298 | 11 124 | 11 | 64 976 | 11 124 | 5 / 22 601 | 161 | 302 |
| vector 300 x 1KB str | 1024 | 318 | 339 679 | 1 118 | 318 | 325 879 | 1 118 | 7 / 2 976 | 638 | 770 |
|  | 4096 | 228 | 327 213 | 3 177 | 80 | 307 696 | 5 068 | 7 / 7 215 | 685 | 529 |
|  | 8192 | 192 | 322 601 | 8 228 | 46 | 304 948 | 11 092 | 5 / 13 925 | 683 | 560 |
|  | 16384 | 194 | 322 355 | 16 292 | 109 | 309 694 | 16 292 | 5 / 23 849 | 712 | 581 |
| vector 2k x 12B str | 1024 | 58 | 39 208 | 894 | 8 | 32 690 | 16 048 | 30 / 20 413 | 161 | 256 |
|  | 4096 | 17 | 34 054 | 3 742 | 17 | 33 456 | 3 696 | 5 / 6 085 | 182 | 275 |
|  | 8192 | 11 | 33 298 | 6 398 | 11 | 32 976 | 6 352 | 8 / 27 871 | 412 | 209 |
|  | 16384 | 8 | 32 914 | 11 534 | 8 | 32 684 | 11 488 | 5 / 22 351 | 550 | 161 |
| map 1k int->int | 1024 | 3 185 | 344 739 | 1 116 | 1 328 | 128 603 | 1 116 | 6 / 2 226 | 76 | 306 |
|  | 4096 | 3 185 | 344 739 | 1 116 | 1 328 | 128 603 | 1 116 | 6 / 2 226 | 226 | 649 |
|  | 8192 | 3 185 | 344 739 | 1 116 | 1 328 | 128 603 | 1 116 | 6 / 2 226 | 307 | 598 |
|  | 16384 | 3 185 | 344 739 | 1 116 | 1 328 | 128 603 | 1 116 | 6 / 2 226 | 136 | 405 |

Reading it:

- **1 KiB to 4 KiB:** a 100 KB string goes from 108 to 29 nodes (3.7 times fewer) and 9% fewer bytes; a 300 KB blob 312 to 78 and 9% fewer; 4 000 ints 55 to 17; 8 000 i64 103 to 28. A one-element edit adds about twice the bytes (3 453 to 6 791 for the string). Build time is about the same.
- **Largest node item at 4 KiB:** 4 184 bytes (string), under the 8192 minimum frame and one payload. At 16 KiB it is 16 482, over one payload (16 378): not allowed. At 8 KiB (8 290) the minimum frame would have to be 16 KiB.
- **Max stream item** at 1 KiB is 14 to 16 KB for blobs, 4k ints and 2k short strings: the literal rule packs many 1 KiB pages into one literal. At 4 KiB it is at most 5 068.
- **Encode time.** Review of PR #9 (Nov 2 2026) found the sender's cost was in the literal attempts, not the paging. (1) `lit/pack-u8-values` indexed a lazy seq (quadratic): a blob over 16 KB took 8 s at 32 KB, 39 s at 64 KB and 107 s at 100 KB to encode. It indexes a vector now: 0.6 s, 1.0 s, 2.0 s (with the old gate). The 300 KB blob only looked fast (82 ms) because it is past the gate (16 x 16 378 = 262 KB), where no literal is tried. (2) A 100 KB string took 1.6 to 2.8 s because the sender builds the literal of the root and of each big descendant to learn they are over the cap. `pack/literal-gate` was 4 then (it was 16): 55 ms for the 100 KB string, the same stream. Skipping a literal is **safe** (it only lengthens the stream; the receiver takes the node items) and costs only the compression of degenerate values. **M1.1b** removed the gate: a node bound (`dacite.store.bound`, below) says without building anything whether the literal can fit. Not built: a `literal-of` with a byte limit that stops when the output passes the cap. The old per-element rebuild made the 300 KB blob take 25 s at 1 KiB and 258 s at 16 KiB, against 0.05 s at 4 KiB.

Degenerate shapes (`page_size_degenerate.clj`; nodes and largest node item in bytes; 2 000 or 4 000 elements):

| shape | 1024 | 2048 | 4096 | 8192 |
|---|---|---|---|---|
| 1-char strings x2000 | 21 / 664 | 14 / 1 432 | 9 / 3 264 | 5 / 5 539 |
| 4-char strings x2000 | 31 / 886 | 18 / 1 636 | 12 / 2 660 | 8 / 6 374 |
| 200-byte blobs x400 | 388 / 1 076 | 299 / 1 522 | 173 / 3 628 | 102 / 8 248 |
| bools x4000 | 9 / 814 | 8 / 1 459 | 5 / 4 093 | 5 / 4 093 |
| empty strings x2000 | 9 / 184 | 9 / 184 | 9 / 184 | 5 / 184 |
| nulls x4000 | 9 / 184 | 7 / 184 | 5 / 184 | 5 / 184 |

At 4 096 the largest node item over all of these is 4 093 bytes. With the old accounting (a string or blob in a run counted 0) a page of these could be unbounded; with it (+5 per string and blob, 1 per null) every page stays within its budget on the wire, even 1-character strings (6 payload bytes, 6 wire bytes each).

## M1.1b: the node bound (Nov 2 2026)

`dacite.store.bound` computes, for a node, an upper bound of its literal item in wire bytes: the sum of the encoded size of each element with no run or repeat compression (tag and value bytes, plus 5 for a collection and 37 for the item header). A literal is built only if the bound is at or under the cap, and then it always fits (tests assert it). It is a monoid over the node's leaves, held in memory per `encode-value` call, never stored, sent or hashed, so value hashes are unchanged.

A plain sum of single-element sizes is *not* an upper bound: a run of two `u8` is 8 bytes against 4 for two singles, a run of chars has a 10-byte header, and a repeat of `null` is 6 bytes against 1. So the summary also carries the first and last element type and counts the header of each maximal same-type group once (`combine` removes one header when the last type of the left equals the first type of the right). The bound is still O(items) from the store entries and exact (1.00) for incompressible data.

What it costs: compressible data over the cap. A value whose bound is over the cap is sent as node items, and its pages (not the whole) are compressed on their own: 30 KB of one letter is 8 items and 14.5 KB (it was 2 items and 137 B under gate 4). 250 KB of one letter and 100 000 equal `i64` are as under gate 4.

**The gate is one frame payload, not the cap (Dec 10 2026 fix).** The bound is loose (a lone value is charged a 6-byte run header and costs 1; repeats are counted every time), so `bound <= cap` refused literals that fit: 300 x `[str4]` has a 3,948-byte literal item and a bound of 5,448, and went out as 309 items and 26,566 bytes (N = 225 to 311 broke the property that a value whose literal fits one page is sent as one literal; the gate stopped at 224). `pack/build-literal` now builds the literal of a vector, map or set when the bound (and the stored size) is at most one frame payload (16,378) and lets the real size check enforce the cap, which is unchanged (4,096 for the whole item, header included). A string and a blob keep the cap as the gate (their bound is exact), and so do the finger-tree and HAMT nodes inside a value: the literal of the value covers them when it fits, and building and dropping each page of a long value made a 64 KB blob sync 5 times slower on nbb. The cost is that a vector, map or set whose bound is between the cap and a frame is built and dropped when its real size is over the cap (a vector of 1,000 distinct short strings: about 0.2 s against 0.03 s on the JVM). A value whose bound is over a frame payload is still never built (3000 equal `i64`: a 56-byte literal, a bound of 24,048, sent as nodes). `*on-bound-miss*` now reports every built-and-dropped literal with its bound and cap; only `bound <= cap` is a bug.

**Later, exact variant (roadmap only, not built).** Carry each node's first and last run (type, length and value) in the summary and merge them on combine, so a run or repeat that spans pages is bounded by its real size and the equal-value cases above fit again. It stays in memory and derived. Accepted by Jonathan: the loss on repetitive data above, and the bound pass being O(items) per node per call where the size cue was O(1).
