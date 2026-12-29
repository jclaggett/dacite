# dsync

dsync is an rsync-like, one-way directory mirror. The pipeline is in
`docs/design/roots.md`, "First user: dsync".

This folder is self-contained, so dsync can move to its own project later.
It lives outside `impl/clojure/src`.

## Slice 1: local import, root write, and export

Slice 1 runs locally, with no peer and no network. It covers pipeline
steps 2 and 7, plus the root write.

**Import.** `import-dir` reads a directory `D` into a Dacite value in a
disk memory (file or LMDB). The value is a nested map that mirrors the
tree: each directory is a map from entry name to entry, and each file is
a Dacite blob (a finger tree of byte leaves). An empty directory is an
empty map.

**Publish.** `publish!` imports `D` and writes it as the root of the
memory, as a signed root record (`dacite.roots.record`) with the owner
key and the next seq.

Disk memories keep new nodes in a memory overlay until a root commit
writes them. The reserved slot is not that root commit, so `publish!`
first writes the pack items of the imported tree, without deleting
anything else. Otherwise the published root would be lost on reopen.

**Export.** `export!` writes a directory value into a directory path. It
takes the value exported there before, and skips any subtree whose hash
equals that old subtree's hash. Otherwise it writes only changed files,
each as a temp file in the same directory followed by a rename, and
deletes entries that the new value no longer has. A file that became a
directory, or the reverse, is replaced. `export-published!` does the same
from the root published in a memory.

Files already in the target directory that the old value does not name
are left alone.

## API

- `(import-dir st dir)` returns the Dacite map for `dir`.
- `(publish! st dir kp)` imports and publishes. Returns the `cas-record!`
  result plus `:value`.
- `(published-record st)`, `(published-root st)`, `(next-seq st)`.
- `(export! dir new old)` returns `{:written [...] :deleted [...] :skipped [...]}`.
- `(export-published! st dir old)` exports the published root, and adds `:root`.

`st` is a file or LMDB rooted store from `dacite.store`.

## Tests

From the repo root:

    npm run dsync:test
    cd impl/clojure && clojure -M:dev:test --dir ../../examples/dsync/test

The JVM suite (`clojure -M:dev:test`) also runs the dsync tests, and CI
runs `dsync:test`.

## Not in slice 1

- The watcher (step 3), peers, and remote fetch (steps 4 to 6 and 8).
- The authorizer hook.
- File mtimes, modes, and ownership. They are not stored in v1.
- Symbolic links and other non-regular entries. Import skips them and
  does not follow links.
- Garbage collection of old trees in the memory. Each publish keeps the
  previous trees' items.

## Internals used, and performance

dsync uses public namespaces (`dacite.store`, `dacite.value`,
`dacite.roots.record`) except in the tests, which read `:inner` of the
content store to close LMDB.

Export reads each file blob with `dacite.value/as-bytes`, which copies
each byte run's buffer directly, for blobs of many pages as well as one
page. That includes blobs with repeated pages, such as zero-filled or
padded files, which store those pages as a repeat of refs. If a blob
shape is not handled, `as-bytes` falls back to reading one byte at a
time, which is slow, but it still returns host bytes (a `byte[]` on the
JVM, a `Uint8Array` on nbb).

Importing a 1 MiB file takes about 3 s on nbb and about 2 s on the JVM
(measured on the box: 3.2–3.3 s and 1.8–2.2 s).
The slice 1 tests use 64 KiB files, which spans many 4 KiB pages, to
stay under the per-check time cap.
