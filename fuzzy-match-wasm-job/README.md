# fuzzy-match-wasm-job

A Spring Batch plugin whose processing runs in Rust. It compares pairs of texts, such as the same customer as two
sources record it, and flags likely duplicates. The Rust code computes the Levenshtein distance; it is compiled to
WebAssembly and runs on the JVM with [Chicory](https://chicory.dev), a pure-Java Wasm runtime. The plugin ships as one
JAR, like every other plugin, with no native library.

This module is the experiment of
[#127](https://github.com/fronzec/spring-batch-plugin-lab/issues/127).
[#162](https://github.com/fronzec/spring-batch-plugin-lab/issues/162) will benchmark it against a pure-Java equivalent.

## Quick path

1. Install Rust with [rustup](https://rustup.rs) and add the Wasm target, once:
   `rustup target add wasm32-unknown-unknown`.
2. Build and test, from the repository root:
   `./fr-batch-service/mvnw -B verify -f fuzzy-match-wasm-job/pom.xml`.
   This compiles the Rust crate to Wasm, translates it to JVM bytecode, runs the Rust and Java tests, and writes
   `target/fuzzy-match-wasm-job-1.0.0.jar`.
3. With the local stack running (see [RUNNING_LOCALLY.md](../RUNNING_LOCALLY.md)), seed the demo data with
   `task seed` and load the plugin with `task plugins`. Without Rust, `task plugins` skips this plugin with a
   warning and loads the others.
4. Run the job from the UI or the REST API, then check the results:
   `SELECT id, left_text, right_text, distance, similarity, likely_duplicate FROM fuzzy_match_pair;`

## What the job does

| | |
|---|---|
| Input | Every row of `fuzzy_match_pair` (Flyway migration `V9`), in id order: `left_text` and `right_text` |
| Normalization | Unicode NFC, outer whitespace removed, lower case |
| Distance | Levenshtein distance in Unicode code points, computed in Rust |
| Similarity | `1 - distance / length of the longer text`, from 0 to 1 |
| Output | `distance`, `similarity`, `likely_duplicate` and `matched_at`, written back to the same row |
| `THRESHOLD` parameter | Minimum similarity of a likely duplicate, from 0 to 1. Default `0.85`. Any other value is rejected before the job starts. See the note below |
| Skips | A pair with a missing text, or a failure inside the Wasm module, is skipped and keeps empty results. More than 10 skips fail the step |
| Reruns | The writer overwrites earlier results, so a rerun or a restart leaves the same values |

> **Host limitation:** the host's single-job run endpoints (`POST /jobs/start-single/sync` and `/async`) pass only
> `DATE`, `ATTEMPT_NUMBER` and `DESCRIPTION` to the job, so a `THRESHOLD` sent there is ignored and the default
> applies. The job honors the parameter when a launcher passes it, as the integration tests do. Each run logs the
> threshold it uses and where it came from, for example
> `Likely-duplicate threshold: 0.85 (default; no THRESHOLD job parameter was passed)`.
> [#163](https://github.com/fronzec/spring-batch-plugin-lab/issues/163) tracks passing plugin parameters through.

The seed `fr-batch-service/_devenvironment/db/40_seed_fuzzy_match_pair.sql` loads 12 pairs: six likely duplicates,
four different entities, and two pairs with a missing text.

## How Java calls Rust

```text
rust/src/lib.rs ──cargo──▶ fuzzy_match.wasm ──Chicory compiler──▶ FuzzyMatchModule (JVM bytecode) ──▶ plugin JAR
```

1. **Build.** During `generate-sources`, Maven runs `cargo build --target wasm32-unknown-unknown` (through
   `exec-maven-plugin`), then `chicory-compiler-maven-plugin` translates `fuzzy_match.wasm` into JVM classes
   (`com.fronzec.plugins.fuzzymatch.wasm.FuzzyMatchModule*`). The `.wasm` file is a build output and is not
   committed.
2. **Package.** The shade plugin bundles the generated classes and the Chicory runtime into the plugin JAR
   (about 420 KB). The host needs nothing else.
3. **Call.** `WasmLevenshtein` creates a Chicory `Instance` of the module and calls its exports. Wasm functions only
   take and return numbers, so texts cross the boundary as bytes in the module's linear memory:
   - `alloc(len) -> ptr` reserves memory for the input and the output;
   - Java writes the input buffer: `count`, then for each pair `len(a) a len(b) b`, all lengths unsigned 32-bit
     little-endian and all texts UTF-8;
   - `levenshtein_batch(in_ptr, in_len, out_ptr)` writes one distance per pair and returns the count, or `-1` for a
     malformed buffer and `-2` for invalid UTF-8;
   - `dealloc(ptr, len)` releases both blocks.
4. **Concurrency.** An `Instance` owns its memory and is not thread-safe. `WasmLevenshtein` keeps a pool of instances:
   each call borrows one and returns it afterwards. An instance whose call failed inside the module is dropped. The
   pool has no thread-local state, so it is collected with the plugin.

The processor makes one call per item, with a batch of one pair. The buffer format already carries a whole chunk, so a
chunk-level call is possible without changing the Rust code.

Java strings are UTF-16 and Rust strings are UTF-8. Both sides count Unicode code points, so the distance is the same
for accented letters and emoji. A Java string with an unpaired surrogate is encoded as `?`.

## Why WebAssembly with Chicory

The integration approach was decided in
[#127](https://github.com/fronzec/spring-batch-plugin-lab/issues/127#issuecomment-7576753975).

| Concern | JNI / Panama (FFM) | Subprocess | Wasm + Chicory (chosen) |
|---|---|---|---|
| A fault in the Rust code | Crashes the JVM and every running job | Kills only the child process | Raises a Java exception, which the step can skip |
| Spring Batch skip/retry | Not possible after a crash | Possible, but the process must be restarted | Works as for any exception |
| Reloading or replacing the plugin | A native library can be loaded by only one classloader at a time, which conflicts with per-plugin classloaders | No conflict | No conflict: the module is collected with the plugin |
| Packaging per OS/architecture | One native library per platform, extracted and loaded at run time | One binary per platform | One artifact for every platform: the Wasm module is JVM bytecode inside the JAR |
| Host changes | Panama is a preview API on Java 21 and needs `--enable-preview` on the host | None | None |
| Speed | Fastest | Fast with a long-lived process | Slower than native code; the build-time translation to bytecode narrows the gap |

The issue's open questions, answered by this design:

- **Unloading or replacing the plugin.** There is no native library to unload. The module is ordinary classes inside
  the plugin JAR, and it is collected with the plugin's classloader.
- **A crash in the Rust code.** A Wasm trap, such as a panic (the crate builds with `panic = "abort"`), becomes a Java
  exception. The step skips the item, and the host JVM keeps running.

Limits of the approach:

- Chicory implements WASI preview 1 only, not the Component Model. This crate needs neither: it exports plain
  functions and imports nothing.
- Every call copies its texts into the module's memory.

## Workload choice

The processor computes fuzzy text matching because #162 compares it with Java, and the comparison is only fair for a
pure algorithm. Hashing was set aside because HotSpot uses hardware SHA instructions that Wasm cannot use, and
compression because Java's `Deflater` uses native zlib. The comparison of candidates is in
[#127](https://github.com/fronzec/spring-batch-plugin-lab/issues/127#issuecomment-7576818565).

## Layout

| Path | Contents |
|---|---|
| `rust/` | The Rust crate: `levenshtein`, the buffer format, the exports, and its unit tests (`cargo test`) |
| `src/main/java/.../wasm/` | `WasmLevenshtein`, the Java side of the calls |
| `src/main/java/.../batch/` | Reader rows, processor, writer, exceptions |
| `src/main/java/.../FuzzyMatchWasmJobPlugin.java` | The `BatchJobPlugin` entry point and the step wiring |
| `src/test/java/` | `WasmLevenshteinTest` (Java-to-Rust calls), `FuzzyMatchItemProcessorTest`, and `FuzzyMatchWasmJobIntegrationTest` (the whole job on H2) |

## Tests

`./fr-batch-service/mvnw -B verify -f fuzzy-match-wasm-job/pom.xml` runs:

- the Rust unit tests, through `cargo test` on the host;
- `WasmLevenshteinTest`, which calls the compiled module from Java: distances, code points, a batch, error codes, a
  trap inside the module, and concurrent calls;
- `FuzzyMatchItemProcessorTest` and `FuzzyMatchWasmJobIntegrationTest`, which run the processor and the whole job,
  skips and the `THRESHOLD` parameter included.

`-DskipTests` skips both the Java and the Rust tests.
