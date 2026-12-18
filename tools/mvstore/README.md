# Direct MVStore storage

MaiMap 1.2.0 uses the pure Java MVStore library directly for live maps, timelines and rebuildable caches. A single host writes the map. Separate read-only processes can follow its publications on the same local filesystem.

## Upgrade a SQLite map

Use Linux with JDK 21, Bash, curl and a checkout containing the 1.1.5 and 1.2.0 Forge release JARs. These tools are only required for conversion. The script extracts the old SQLite driver from 1.1.5 and checks the downloaded MVStore library against a pinned SHA-256 digest.

1. Stop all writers and take an offline copy of the complete map directory including WAL files, sidecars, dimensions and timelines. Keep the original for rollback.
2. Choose a new destination outside the source. Allow space beside it for a scratch copy plus the converted data. From the repository root run the following command.

```sh
bash tools/mvstore/import.sh /path/to/offline-copy /path/to/new-map
```

3. After verification, use the new directory as `dataDir` for the 1.2.0 host and mirrors. Keep the same game save and bridge. Check the latest map, a historical date and a new edit. To roll back, stop all hosts and restore the previous JAR and original directory. Later map updates will not transfer back.

## File layout and consistency

Each dimension has a live `.mv` file and a separate `snapshots/timeline.mv`. Browser cache payloads use `-cache.mv` when present. Each logical table maps to its own MVMap. Keys use explicit string encoding. Values are bytes, with nullable length-prefixed fields for tuples. The importer orders rows before appending, commits after approximately 16 MiB and reopens each file to verify every key, value and count. Asset bytes stay compressed. Scene and LOD iterators join in order. Version keys begin with the history region to support bounded region reads.

The bulk file stays immutable. Readers open it with shared read locks. Application writes use MvFiles.Batch, with a short exclusive file lock per store. A commit checks the expected logical generation, writes and syncs a new immutable update file, then atomically replaces a small head file. Empty delta values are deletion markers. A reader opens all referenced files before starting work. Open views hold references until close. An opener racing with removal retries against the current head. Multiple readers in one JVM share file handles. No listener, remote database credentials or cross-process object serialization are needed.

A low-priority worker combines four runs of the same rank in the background. Compaction does not change the logical generation. It takes the publication lock only to install the merged file and retire obsolete files. A separate maintenance lock serializes compactors. Writers apply backpressure at 48 outstanding runs and refuse unbounded accumulation. Backup an entire store with all its runs and head file while quiescent. A single copied base file omits subsequent changes.

Operating assumptions include atomic same-directory replacement and compatible local file locking. Directory sync was exercised on Linux. Windows deletion of pinned files, sudden power loss, network filesystems and disk exhaustion need independent tests. A commit is atomic for one store. Live assets must be durable before publishing history references. Deletion must consider retained history and active readers. Long-running installations will also need periodic base rebuilding to reclaim hidden objects and reset write amplification.

## Full-map measurements

A private offline copy was normalized with 1.1.5. The import included 11 live stores, 11 timelines, one browser cache and 2,546,698 records. Loading took 24.64 seconds, immediate verification 14.53 seconds. These times exclude source capture, legacy preparation and the additional semantic checks. All 186,834 live descriptors and 2,779,157 visible record selections across 45 frames matched. Two PNGs and a 256×256 portable export compared byte-for-byte. The live index gzip digest matched on six builds.

| MiB | SQLite files | SQLite excluding free pages | MVStore |
|---|---:|---:|---:|
| Live | 8452.87 | 7392.37 | 6828.73 |
| History | 280.88 | 280.88 | 254.59 |
| Disposable cache | 269.18 | 219.64 | 210.41 |
| Total | 9002.93 | 7892.89 | 7293.73 |

The file comparison includes SQLite free space. Excluding it gives a more conservative estimate. Physical allocation, ongoing growth and post-vacuum sizes can differ.

### Read tests

Java 21 on Linux, two active processors. LookupBench used 32,768 lookups per round with the real Published.find and a SHA-256 verification for each response. Reported throughput includes verification. Medians across three rounds after warmup, with the same deterministic requests per engine. The repeated set cycles through 4,096 distinct assets. The dispersed test shuffles the full 551,023-name Overworld catalog and uses disjoint request sets per round. File cache state was uncontrolled and services were running. A separate sequential pre-read failed to keep an entire database resident. The results are local observations and should not be treated as universal multipliers.

| Measurement | SQLite | MVStore |
|---|---:|---:|
| Dispersed requests/s, one reader | 3,248 | 10,482 |
| Dispersed requests/s, four readers | 10,255 | 37,623 |
| Repeated requests/s, one reader | 30,999 | 93,927 |
| Repeated requests/s, four readers | 114,438 | 270,976 |
| Repeated lookup p95, one reader | 47.6 µs | 8.6 µs |
| Initial Overworld index build, median | 3,164 ms | 3,160 ms |

On a local HTTP/1.1 test, six persistent connections fetched 384 level-2 terrain references in 48 batches (2,040,725 bytes) in 26.85 ms on the first pass. Three subsequent passes took 6.50, 4.56 and 4.65 ms. The initial compressed index request took 3.40 seconds. This measures loopback delivery with the file cache warm. It excludes browser rendering and LAN latency.

The initial index still traverses all tiles, builds JSON and compresses the result. The next useful experiment would cache the per-region payloads and invalidate only edited regions. Browser decoding, GPU time and game tick costs were outside this experiment.

### Writes and independent processes

WriteBench alternates commits against disposable full-sized clones. It adds 1,024 unique test assets derived from actual compressed blobs in 128 groups of eight, totaling 9,274,074 bytes. This measures content publication, excluding re-rendering and live scene reconciliation. The initial synchronous merger produced a 344 ms worst commit. The two background-merge trials measured 46 and 9 ms worst commits. Device and cache conditions varied. See results.txt for the individual trials. Readers continued using the previous generation during compaction.

Concurrency ran two readers and a writer in separate JVMs under Java 8 and 21. It checked atomic paired values and tombstones through 65 logical generations, held the first view throughout, rejected a stale writer, forcibly terminated a writer during a large write, verified recovery and committed again. MirrorTest used actual Java 8 and 21 HTTP processes to read placemarks and assets through 32 updates and writer shutdown. Tests operated on private disposable clones.

## Remaining work

Test long-lived workloads with repeated deletions and new models, monitor disk growth and test recovery on Windows. The immutable base retains superseded records until rebuilt. The payload budgets limit logical cache content, so allow additional disk space for compaction and retired entries.
