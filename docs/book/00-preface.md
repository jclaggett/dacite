# Preface

Dacite lets you write programs over **immutable values** while **stores**
persist and transmit them. Values are content-addressed: identity is the
hash, updates return new values, unchanged parts are shared. A rooted store
adds one mutable root hash so a running program has a current snapshot.

Dacite is meant as a substrate for building **networked applications**. The
"base" in database is the problem: a database pins data to a location, and an
application needs layers of queries, APIs, serialization, and error handling
to lift it into its logic. Dacite answers with two things: **native
structured data**, so there is no query or ORM layer between your code and a
value, and a **store transportation layer**, where communication is a
content-addressed store and a peer sends only the nodes the other side lacks.
The aim is to collapse the plumbing and networking code of a networked
application so that mostly the core logic remains.

This book is for people **writing applications**. Implementors of a new host
or store backend will want [How it works](./01-stores/chapter.md) as well.

## Reading

1. [The Dacite way](./the-dacite-way.md) — the stance on data.
2. [Install](./getting-started/install.md) — nbb (fastest) or JVM.
3. [Anatomy of a Dacite app](./building/anatomy.md) — Values / Store split,
   `v/root`, public API.
4. One tutorial that matches what you are building (a document, history, a
   large sequence, two writers, blobs, a browser UI).
5. The [cookbook](./guide/read.md) for field reads, updates, and commit loops.
6. [Values](./reference/values.md) and [Stores](./reference/stores.md) when
   you need a function.

[How it works](./01-stores/chapter.md) is the four-layer model (content
stores, hash fusion, values, rooted stores) plus pack transport. Skip it
until the application recipe is clear — or until you are changing the
library.

## For

Application authors first. Implementors and designers second.

*Jonathan & Gorm, 2026*
