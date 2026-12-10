# Library-scale benchmark

`LibraryScaleBenchmark` (opt-in) simulates a library of 100–2,000 series on six providers with realistic latency,
rate limits, release cadences (weekly / monthly / finished), per-provider lag and gaps, same-title decoys, and one
provider outage. All time is virtual (kotlinx-coroutines-test), so runs are deterministic and fast.

```sh
LOA_SCALE=1 [LOA_SCALE_SIZES=100,500] [LOA_SCALE_OUT=out.json] [LOA_SCALE_DEBUG=1] [LOA_SCALE_HOST=full|nomemo|nochapters|bare] \
  [LOA_SCALE_REGULAR=1] [LOA_SCALE_TRACE=1] ./gradlew :core:test --tests '*LibraryScaleBenchmark*' --rerun
```

`LOA_SCALE_HOST` chooses what the simulated host hands back (manga memo, the entry's chapters with their memos);
`LOA_SCALE_REGULAR=1` restores exactly periodic releases (the world of the first benchmarks); `LOA_SCALE_TRACE=1`
prints aggregator log lines, repeated searches and slow reads. Run one benchmark at a time: image probes go through a
real (in-memory) OkHttp client, and CPU contention from a second JVM shows up as virtual time.

The host is modelled as Mihon does it: a bulk migration (search + open, 4 at a time), then library updates one
series after another at +6 h, +24 h (with 20 concurrent chapter reads), +48 h, +72 h (one provider down) and +96 h.
Half the simulated providers publish an update feed, as MangaPill and MangaDex do.

| File | Build |
|---|---|
| `baseline-1.6.11.json` | 1.6.11 before the overhaul |
| `phase3-refresh.json`, `phase3-migration.json` | intermediate (heap figures of the first are invalid) |
| `overhaul-final.json` | 1.6.12 |
| `prerelease-base*.json`, `prerelease-new*.json` | 1.6.12 as committed vs after the pre-release pass, on the extended benchmark (same benchmark code for both) |

## 1.6.11 → 1.6.12

| Series | Library update (median over 5 refreshes) | Requests per update | Migration p90 per title | Migration total |
|---|---|---|---|---|
| 100 | 74 s → 46 s (1.6×; 2.2–2.5× at +6 h / +24 h) | −62 to −75 % | 12.0 s → 7.4 s | 1.01× |
| 500 | 365 s → 218 s (1.7×; 2.7–2.9×) | −65 to −78 % | 12.9 s → 7.4 s | 1.05× |
| 1,000 | 730 s → 449 s (1.6×; 2.7–3.0×) | −64 to −80 % | 12.0 s → 7.7 s | 1.05× |
| 2,000 | 1,477 s → 912 s (1.6×; 2.4–3.0×) | −64 to −80 % | 12.6 s → 8.0 s | 1.03× |

- No chapter was lost in any update. Chapters already out for over an hour on a provider the series is linked to but
  not listed (`missingOnLinked`): 0, except 1–3 during the simulated outage.
- The remaining `missingOlderThan1h` is (all but 1–2 chapters) on series the simulated user migrated to a same-titled
  decoy (`missingOnWrongLinks`); correct links are unchanged (100 / 496 / 995 / 1,982).
- Updates late in the series' cycle (+48 h and later) gain less (1.6×): most series are due then and are fetched.
- Migration: the slowest titles no longer queue behind busy providers (p90 −35–40 %), but the median rose
  (2.9 → 3.4–3.5 s) and the total is bounded by the providers' rate limits.
- Reading during an update (20 reads): median 0.9 → 1.85 s (100), 0.95 → 0.9 s (500), 0.75 → 1.2 s (1,000),
  0.9 → 0.9 s (2,000); worst case 2.1 → 2.4, 8.6 → 2.4, 1.25 → 2.0, 1.5 → 1.75 s. Too few reads to call; not improved.
- Storage writes −15 to −17 %; heap unchanged (17 → 21 MB at 100, 182 → 185 MB at 2,000).

## Pre-release optimization pass (extended benchmark)

The benchmark was extended before this pass, and both builds were run on the same benchmark code:

- **Irregular releases**: release times vary from a quarter of the cadence early to a third late, and one upcoming
  release in six comes early (15–60 % of the usual gap: bonus chapters, double releases), which a cadence-based schedule
  does not expect. The earlier world was exactly periodic, which hid the adaptive scheduler's misses.
- **More refreshes** (+6, +24, +36, +48, +72 with an outage, +96, +120 h), then an app restart (in-memory caches gone,
  persisted ones kept) with reads, a re-migration of a quarter of the library (warm persisted caches) and a refresh,
  then a library update with **4 parallel workers** (a host that updates several entries at once) and 4 readers.
- **Reading**: a fixed number of reads per phase (the same chapters for both builds): 2 readers during migrations,
  4 during the +24 h, warm and parallel updates, and an idle baseline (4 readers, nothing else running).
- **Profiling**: every aggregator phase, every request's rate-limit queue wait (per provider and kind), store CPU time.
- Sizes up to **4,000** series.

### Where migration time went (500 series, 1.6.12 as committed)

| Step | Total over 500 titles | Note |
|---|---|---|
| `update.sessionJoin` | 788 s (median 0.7 s, p90 4.0 s) | opening waited up to 4 s for the search's background completion (rate-limited providers still answering) |
| `update.linking` | 476 s | |
| `search.providers` | 544 s (median 0.95 s) | an exact match plus the 0.6 s grace period |
| `update.chapters` | 327 s | |
| Queue waits | search 1,048 s, details 303 s, chapters 254 s | delta (2 req/s) and beta (3 per 6 s) |
| Store / cache CPU | 5 ms | negligible |

The median rising in 1.6.12 (2.9 → 3.5 s) despite a lower p90 is mostly arithmetic: with 4 titles at a time and a
total bounded by rate limits, the *mean* per title is fixed by throughput (Little's law), so cutting the tail
raises the median unless throughput rises. Throughput is set by the busiest provider (delta: ~900 requests at
2 req/s ≈ the whole migration).

### Results

| Series | Migration total | Mean / median / p90 per title | Requests | Reads during migration p50 / p90 / max | Correct links |
|---|---|---|---|---|---|
| 100 | 130 s → 96 s (-26 %) | 5.09 / 4.35 / 7.91 s → 3.79 / 3.05 / 5.50 s | 1,189 → 1,083 | 1.00 / 2.00 / 2.00 → 0.76 / 2.42 / 2.42 s | 98 → 98 |
| 500 | 622 s → 466 s (-25 %) | 4.94 / 4.00 / 7.50 s → 3.72 / 3.06 / 5.24 s | 5,877 → 5,417 | 0.95 / 1.79 / 2.45 → 0.76 / 1.00 / 2.42 s | 497 → 497 |
| 1,000 | 1256 s → 936 s (-25 %) | 5.00 / 3.50 / 7.71 s → 3.72 / 3.00 / 5.50 s | 11,692 → 10,689 | 0.90 / 1.67 / 3.14 → 0.74 / 1.05 / 2.42 s | 993 → 994 |
| 2,000 | 2502 s → 1830 s (-27 %) | 4.99 / 3.65 / 7.35 s → 3.66 / 3.00 / 5.36 s | 23,186 → 21,286 | 0.90 / 1.54 / 2.54 → 0.80 / 1.01 / 2.05 s | 1987 → 1986 |
| 4,000 | 5024 s → 3724 s (-26 %) | 5.02 / 3.50 / 7.66 s → 3.72 / 3.00 / 5.36 s | 46,311 → 42,672 | 0.92 / 1.61 / 3.86 → 0.76 / 0.99 / 2.42 s | 3967 → 3960 |

| Series | Refresh (median of 5, +36h..+120h) | Requests per refresh (median) | Missed >1 h on a linked provider (sum) | Worst new-chapter delay | Lost chapters |
|---|---|---|---|---|---|
| 100 | 39 s → 40 s (+4 %) | 82 → 85 (+4 %) | 1 → 1 | 25.8 h → 25.8 h | 0 → 0 |
| 500 | 196 s → 222 s (+13 %) | 410 → 450 (+10 %) | 4 → 2 | 34.0 h → 29.6 h | 0 → 0 |
| 1,000 | 403 s → 428 s (+6 %) | 876 → 840 (-4 %) | 5 → 3 | 34.3 h → 30.0 h | 0 → 0 |
| 2,000 | 832 s → 936 s (+12 %) | 1818 → 1728 (-5 %) | 11 → 5 | 35.6 h → 30.8 h | 0 → 0 |
| 4,000 | 1662 s → 1797 s (+8 %) | 3718 → 3584 (-4 %) | 22 → 13 | 36.6 h → 33.8 h | 0 → 0 |

Refresh medians are over +36 h … +120 h. "Missed" counts chapters out for over an hour on a linked provider but not
listed after an update. **None was missed for over 12 hours** after the pass (the baseline missed some for up to 24 h,
e.g. 4 chapters at +24 h for 4,000 series). The rest is the simulated outage and chapters the freshest provider lacks
(gaps), which only the secondary providers list; those are checked on their interval (at most 9.2 h old here). The
"worst new-chapter delay" column overstates both builds: it counts from a chapter's first appearance on any provider
linked *now*, including links made later by the background lane.

Reading (fixed reads, same chapters; seconds, p50 / p90 / max):

| Series | Phase | Reads p50 / p90 / max | Page-request queue wait (sum) | Refresh time |
|---|---|---|---|---|
| 100 | reads-idle | 0.83 / 1.79 / 2.00 → 0.68 / 1.85 / 2.10 s | 0.0 → 0.0 s | 0 → 0 s |
| 100 | refresh+24h | 0.60 / 0.90 / 0.90 → 0.50 / 0.90 / 0.90 s | 0.0 → 0.0 s | 20 → 36 s |
| 100 | refresh+144h-warm | 0.60 / 0.90 / 0.90 → 0.50 / 0.90 / 0.90 s | 0.0 → 0.0 s | 50 → 46 s |
| 100 | refresh+168h-parallel | 0.60 / 0.90 / 1.24 → 0.50 / 0.90 / 1.24 s | 0.0 → 0.8 s | 18 → 36 s |
| 100 | migration-warm | 0.25 / 0.25 / 0.25 → 0.25 / 0.25 / 0.25 s | 0.0 → 0.0 s | 21 → 19 s |
| 500 | reads-idle | 0.90 / 1.95 / 2.16 → 0.84 / 2.00 / 2.10 s | 0.0 → 0.0 s | 0 → 0 s |
| 500 | refresh+24h | 0.45 / 0.90 / 2.09 → 0.50 / 0.90 / 0.90 s | 1.9 → 0.0 s | 94 → 225 s |
| 500 | refresh+144h-warm | 0.64 / 1.25 / 2.40 → 0.65 / 1.14 / 1.42 s | 2.0 → 0.0 s | 231 → 208 s |
| 500 | refresh+168h-parallel | 0.50 / 0.90 / 2.52 → 0.50 / 0.90 / 2.17 s | 0.0 → 1.3 s | 87 → 88 s |
| 500 | migration-warm | 0.60 / 0.93 / 0.93 → 0.50 / 0.94 / 0.94 s | 0.6 → 0.0 s | 136 → 112 s |
| 1,000 | reads-idle | 0.90 / 2.00 / 2.10 → 0.90 / 1.76 / 2.00 s | 0.0 → 0.0 s | 0 → 0 s |
| 1,000 | refresh+24h | 0.50 / 0.60 / 0.90 → 0.50 / 0.60 / 0.90 s | 0.0 → 0.0 s | 182 → 335 s |
| 1,000 | refresh+144h-warm | 0.90 / 1.22 / 1.36 → 0.90 / 1.20 / 1.71 s | 0.1 → 0.0 s | 436 → 479 s |
| 1,000 | refresh+168h-parallel | 0.50 / 0.90 / 4.62 → 0.60 / 0.90 / 0.90 s | 4.2 → 0.0 s | 182 → 196 s |
| 1,000 | migration-warm | 0.53 / 1.02 / 4.70 → 0.50 / 0.82 / 0.90 s | 5.1 → 0.8 s | 336 → 248 s |
| 2,000 | reads-idle | 0.82 / 1.75 / 2.10 → 0.62 / 2.00 / 2.10 s | 0.0 → 0.0 s | 0 → 0 s |
| 2,000 | refresh+24h | 0.35 / 0.90 / 0.90 → 0.50 / 0.90 / 0.90 s | 0.0 → 0.0 s | 384 → 659 s |
| 2,000 | refresh+144h-warm | 0.90 / 1.41 / 2.06 → 0.81 / 1.12 / 1.49 s | 1.3 → 0.3 s | 865 → 951 s |
| 2,000 | refresh+168h-parallel | 0.35 / 0.90 / 1.47 → 0.35 / 0.60 / 2.36 s | 1.0 → 3.4 s | 336 → 351 s |
| 2,000 | migration-warm | 0.87 / 2.20 / 7.41 → 0.55 / 1.78 / 2.15 s | 20.4 → 6.4 s | 644 → 486 s |
| 4,000 | reads-idle | 0.90 / 1.85 / 8.35 → 0.90 / 1.94 / 2.10 s | 0.0 → 0.0 s | 0 → 0 s |
| 4,000 | refresh+24h | 0.50 / 0.90 / 0.90 → 0.50 / 0.90 / 1.12 s | 0.0 → 0.7 s | 744 → 1402 s |
| 4,000 | refresh+144h-warm | 0.86 / 1.27 / 1.98 → 0.90 / 1.22 / 1.69 s | 1.4 → 0.0 s | 1783 → 1939 s |
| 4,000 | refresh+168h-parallel | 0.50 / 0.90 / 8.02 → 0.50 / 0.90 / 2.02 s | 23.4 → 3.5 s | 620 → 632 s |
| 4,000 | migration-warm | 0.92 / 2.00 / 5.87 → 0.69 / 1.08 / 2.36 s | 27.7 → 14.8 s | 1256 → 928 s |

Storage (whole run, 500–4,000 series): writes −1 to −6 %, rewritten bytes (SharedPreferences model) −8 to −14 %,
stored characters −0.5 to −15 %, heap −4 to −6 %. At 100 series: writes +3 %, rewritten bytes +1 %, stored characters
+11 %, heap equal.

### Other hosts (1,000 series)

| Host | Build | Requests per refresh (after the first) | Refresh time |
|---|---|---|---|
| No manga memo | 1.6.12 | 2,596–2,868 (every list) | 703–728 s |
| No manga memo | pass | 737–1,187 | 390–542 s |
| Exactly periodic releases | 1.6.12 | 556–1,218 | 240–601 s |
| Exactly periodic releases | pass | 721–939 | 382–487 s |

Without a memo, 1.6.12 lost every list mark for libraries above the 400 cached states and refetched everything; the
pass keeps a compact marks record (`mk:`) once a host is seen updating without memos. With exactly periodic releases
the adaptive interval predicted every release, so asking the freshest provider on every update costs requests there
(+20–80 % refresh time on most updates) without finding anything the old schedule missed. Real schedules are not
periodic.

### Remaining limitations

- Migration throughput is bounded by the slowest provider's rate limit; the pass removed waiting, not that bound.
  The 0.6 s search grace period (kept, part of how results are gathered) is most of the median search time.
- Asking the freshest provider on every explicit update costs +4 to +13 % refresh time over the regular refreshes
  (up to ~1.9× on the first update after a quiet day, +24 h above, which also carries the discovery the migration
  deferred). Chapters only secondary providers list wait for their interval (≥ 6 h).
- Reading latency is dominated by the reader's own work (quality comparison: first usable release plus a grace
  period), not by library updates: with a sequential host the update barely queues page requests in either build.
  Priority matters under contention (migration, parallel updates): read tail latency fell, the median barely moved.
- Every figure is simulated; nothing here was measured on Tachimanga.
