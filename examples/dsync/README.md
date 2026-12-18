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
`dacite.roots.record`) except for these internals:

- `dacite.store.chunk/put-reachable!` and `chunked-store?`, to persist the
  imported tree before the slot names it. There is no public flush.
- `dacite.value.types/entry-data` and `dacite.store/require-node`, to walk
  a blob's finger tree.
- The tests read `:inner` of the content store to close LMDB.

`dacite.value/as-bytes` reads a blob quickly only when the blob is one
page. For a larger blob it falls back to reading one boxed byte at a
time, which on nbb takes about 14 s for 64 KiB. dsync therefore reads
blobs with `dacite.examples.dsync.blob/blob-bytes`, which copies each
byte run's buffer directly.

Importing a 1 MiB file takes about 7 s on nbb and about 2 s on the JVM.
The slice 1 tests use a 64 KiB file, which spans many 4 KiB pages, to
stay under the per-check time cap.
