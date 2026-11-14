# Repair 04: M4, LabelIsolationSuite could be bypassed

## Finding
The suite scanned Scala source text for a fixed list of symbols (`scholarchain.er.eval`,
`LabelLoader`, `LabeledRow`, `Label.`, `Rethreshold`, `Confusion`) and for `Tsv.parse(`. It
missed:
- an aliased or wildcard import of the evaluation package;
- `Files.readAllLines` plus `split`;
- reflection through a name built at run time;
- a `"label"` column read.

## Change (no build change)
- New test-tree helper `src/test/scala/scholarchain/er/ClassFileScan.scala`: a minimal reader of
  the JVM class-file constant pool. It reads class names, string literals, member references, and
  all UTF-8 entries without loading the class.
- `LabelIsolationSuite`: all five existing tests are kept unchanged. New bytecode tests walk the
  compiled main classes (`target/scala-3.3.9/classes/scholarchain/er/**`, excluding
  `scholarchain/er/eval/`) and apply these rules:
  1. No class refers to the eval package (`scholarchain/er/eval` or `scholarchain.er.eval`
     anywhere in the pool). This covers aliased and wildcard imports, because bytecode resolves to
     full names.
  2. No class loads code by name: `Class.forName`, `ClassLoader.loadClass`,
     `MethodHandles.Lookup.find*`, `Method.invoke`, and `Constructor.newInstance` are forbidden.
  3. Only the queue writers (`scholarchain/er/review/*` and `pipeline/QueueStaging*`) may hold the
     literals `"label"` and `"label_notes"`, a queue-file literal (anything containing
     `labeling.tsv` or `review-queue-v1-`, except the labeling-guide resource), or call the
     queue-name accessors (`QueueStaging.Labeling/QueueFiles/QueueChecksums`,
     `ReviewQueue.LabelingColumns`).
  4. The queue writers call no file-read API: `Files.readAllBytes`, `readAllLines`, `readString`,
     `lines`, `newInputStream`, `newBufferedReader`, and `newByteChannel`; `FileInputStream`,
     `FileReader`, `RandomAccessFile`, `BufferedReader`, `InputStreamReader`, `Scanner`,
     `scala.io.Source`, and `FileChannel`; and `JsonLines.reader/foreachLine` and `Tsv.parse`.
     Rules 3 and 4 together forbid file-read APIs on review-queue paths outside eval: a class that
     can read may not name a queue file, and a class that names one may not read.
- To make rule 3 hold for the real code, the queue file names moved from `DecisionPipeline` into
  `QueueStaging`, which only writes files and hashes them through `io/Digest` (see repair-01). The
  manifest bytes are unchanged.
- Test-tree probe `src/test/scala/scholarchain/er/probe/LabelLeakProbe.scala` (never called). It
  contains each bypass: `import scholarchain.er.{eval as ev}; ev.WeightedEstimate`,
  `Files.readAllLines(dir.resolve("review-queue-v1-labeling.tsv"))` plus `split`,
  `Class.forName(pkg + ".LabelLoader")`, and `row("label")`/`row("label_notes")`.

## Tests
- `M4: no compiled class outside eval refers to the eval package, labels, or queue paths`:
  scans 40+ main classes, finds no offender.
- `M4: the queue writers name the labeling file and label columns but call no read API`.
- `M4: the bytecode scan catches the bypasses that the source-text scan misses`: every rule fires
  on the probe, and the probe's aliased-import line contains none of the old source-scan symbols.

Fails without the change: I injected a label-column read into a main class
(`m.getOrElse("label", "")` in `Inspect.main`). The old source-text tests still passed, while the
new bytecode test failed with `scholarchain/er/pipeline/Inspect$: label literal "label"` (exit 1).
The injection was removed, and the suite passes (exit 0).

## Limits and recommendation
- Not caught:
  - a literal assembled at run time from pieces;
  - a queue path handed from a writer to another class's reader;
  - a read through an API not listed above.
- **Recommendation (not done; build-engineer's territory):** move `scholarchain.er.eval` into its
  own sbt project that depends on entity-resolution, so any decision-path reference to it becomes
  a compile error.

## Decisions and queue unchanged
This is a test-only and refactor change on the decision path. See "Rerun comparison" in
repair-01.md: the decision sets are equal at record level, and the queue (including the manifest)
is byte-identical.
