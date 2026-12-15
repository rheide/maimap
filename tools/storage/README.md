# Published asset storage experiment

This is a developer benchmark. It uses the SQLite driver in the Forge release and downloads a checksum-pinned H2 MVStore 2.2.224 JAR for the experiment only. Run it with JDK 21 and Bash. Use a disk-backed scratch directory with at least 1 GiB free.

```sh
bash tools/storage/bench.sh /path/to/overworld.sqlite /path/to/scratch
```

The benchmark opens the source through a read-only SQLite connection. It selects published assets whose SHA-256 begins with 00 through 03, excluding catalog manifests. The sample must contain at least 2,024 records and at most 160 MiB of payloads. The script creates a temporary directory for the test stores and removes it on exit.

The stores have two indexes, one mapping the published name to a binary hash and one mapping each distinct hash to the original compressed body. All engines receive the same seeded shuffle. The SQLite schema follows the live published asset tables with WAL and FULL synchronization. MVStore uses explicit commits followed by sync. Each has a nominal 32 MiB read cache, split across the SQLite readers. MVStore readers share one store. These limits do not bound total JVM memory.

Each of four rounds rotates the order of the four configurations. The benchmark measures the following operations.

- Load all but 1,024 assets in transactions of up to 1,024 records, including opening and closing the store.
- Reopen with fresh engine caches for each read test. Fetch every initial asset once and verify the bytes. The four-reader test divides the same requests among four threads. The operating system file cache stays warm.
- Reopen again and commit 128 batches of eight previously unseen assets. Check the first asset in each batch after commit. While the writer remains open, try to count published names from another JVM.
- Close and reopen to verify every asset. Compact offline with SQLite VACUUM or MVStoreTool.compact, then reopen and verify again.

Reported sizes are logical file lengths after clean shutdown. Offline compaction requires temporary space and exclusive access in this test. Timings exclude downloading dependencies and sampling the source. This measures the asset lookup and insert paths, not HTTP, terrain generation, history retention, process crashes or complete map migration.

## Reference run

[Raw measurements](results.txt) from a Linux x86-64 host, JDK 21 with two active processors, a 512 MiB heap and disk-backed Btrfs storage. The 9,496 publication names referenced 9,495 distinct hashes. They contained 97.3 MiB of already compressed payloads. These are medians of four rounds, including the median of each round’s commit percentiles.

| Store | Initial load | One reader/s | Four readers/s total | Commit p50 / p95 | After updates | After offline compaction |
|---|---:|---:|---:|---:|---:|---:|
| SQLite WAL | 627 ms | 70,970 | 224,884 | 2.15 / 10.29 ms | 110.04 MiB | 109.06 MiB |
| MVStore | 348 ms | 197,265 | 357,406 | 2.69 / 3.44 ms | 206.27 MiB | 99.37 MiB |
| MVStore LZF | 1,290 ms | 187,646 | 394,533 | 4.62 / 6.39 ms | 204.61 MiB | 99.07 MiB |
| MVStore 8 keys/page | 317 ms | 188,440 | 396,841 | 2.85 / 3.26 ms | 201.23 MiB | 99.57 MiB |

The second JVM read all 9,496 names from SQLite in every round. MVStore denied the read-only open with a file lock in all twelve attempts. That affects independent mirrors, the geometry worker, screenshots and exports while the server is running. Retain SQLite for the live map unless those processes get an alternative path to read published data. After offline compaction MVStore used about 9% less space than SQLite. Four-reader throughput varied widely. These numbers do not predict whole-world storage or browser load times.
