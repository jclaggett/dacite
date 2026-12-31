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
- `(export-force! st dir)` exports the published root and makes `dir` match it exactly.
- `(export-mirror! st dir old)` or `(export-mirror! st dir old saved)` exports
  the published root after checking `dir` against `old`, as `dsync copy`
  does (see below). Adds `:conflicts` and `:conflict-paths`.

`st` is a file or LMDB rooted store from `dacite.store`.

## Usage: `dsync copy`

Copies a directory to another directory on the same filesystem, through a
local file store.

    npm run dsync -- copy <src> <dst> [--store <path>] [--force]          # nbb, from the repo root
    cd impl/clojure && clojure -M:dsync copy <src> <dst> [--store <path>] [--force]  # JVM

One run opens (or creates) the file store, imports `<src>`, publishes it
as the signed root, exports the published root to `<dst>`, and prints one
line of counts:

    written 3, skipped 0, deleted 0

A rerun rewrites only the files that changed since the last copy to the
same `<dst>`, and deletes files that were removed from `<src>`:

    written 1, skipped 2, deleted 0

**Store.** `--store <path>`, or `~/.dacite/dsync-store` by default.

**Owner key.** The signed root needs a key pair. On first use the CLI
makes one and saves it as `<store>/dsync-owner-key.edn` (seed and public
key, hex), readable by the owner only (mode 0600 on POSIX). Later runs
reuse it.

**Last export.** To diff a rerun, the CLI records the root it exported to
each destination in `<store>/dsync-exports.edn`, keyed by the absolute
`<dst>` path. The CLI looks for a record under the absolute or canonical
path. A record whose tree is not in the store counts as no record.

**Destination with no record.** A destination that does not exist or is an
empty directory gets a full copy. If the destination is not empty and this
store has no record of copying to it, the CLI exits 1 without changing it.
This includes a first copy into an existing directory, switching to another
store, and copying to a renamed destination. A destination that is itself a
symbolic link and has no record is also refused. Use `--force` to proceed:

    npm run dsync -- copy <src> <dst> --store <path> --force

`--force` makes `<dst>` match `<src>` exactly, overwriting files that differ
and removing everything `<src>` does not have, including any kept conflicts.
The overlap checks still apply. Later runs use the new record.

**Changes made by hand in dst.** Before a rerun, the CLI compares every
file in `<dst>` with what the last run exported. If nothing changed, it
exports normally. If `<dst>` changed, it imports the current `<dst>` and
diffs against that:

- A file or directory that is in `<src>` but was edited or deleted in
  `<dst>` is restored from `<src>`.
- Files, directories and symbolic links that were added by hand to
  `<dst>` and are not in `<src>` are removed.
- If `<src>` removes an entry, or changes it from a file to a directory or
  the reverse, and the entry in `<dst>` differs from what dsync last wrote,
  the whole entry in `<dst>` is kept. The CLI adds `conflicts N` to its
  output and prints a warning naming each kept path to stderr. It still
  exits 0. Later runs keep the entry and warn again until you move or
  remove it, change it to match `<src>`, or run with `--force`. This also
  applies when `<src>` recreates a file or directory at the same path:
  the kept entry is not overwritten.

**Paths.** `<dst>` must not be `<src>` or inside it, and `<src>` must not be
inside `<dst>`. The store must not be `<src>` or `<dst>`, or inside either
of them. These checks follow symbolic links, including for paths that do
not exist yet. Bad arguments print the usage and exit 1; `--help` prints
it and exits 0.

Symbolic links inside `<src>` are not copied. The counts include
directories as well as files. `npm run dsync` resolves relative paths
against the repo root; run nbb directly or use the JVM command to resolve
them against the current directory.

The CLI is `dacite.examples.dsync.cli`. `run` takes the argument vector
and returns `{:exit :out :err}` without exiting, which is what the tests
call.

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
