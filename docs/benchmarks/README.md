# Library-scale benchmark

`LibraryScaleBenchmark` (opt-in) simulates a library of 100–2,000 series on six providers with realistic latency,
rate limits, release cadences (weekly / monthly / finished), per-provider lag and gaps, same-title decoys, and one
provider outage. All time is virtual (kotlinx-coroutines-test), so runs are deterministic and fast.

```sh
LOA_SCALE=1 [LOA_SCALE_SIZES=100,500] [LOA_SCALE_OUT=out.json] [LOA_SCALE_DEBUG=1] ./gradlew :core:test --tests '*LibraryScaleBenchmark*' --rerun
```

The host is modelled as Mihon does it: a bulk migration (search + open, 4 at a time), then library updates one
series after another at +6 h, +24 h (with 20 concurrent chapter reads), +48 h, +72 h (one provider down) and +96 h.
Half the simulated providers publish an update feed, as MangaPill and MangaDex do.

| File | Build |
|---|---|
| `baseline-1.6.11.json` | 1.6.11 before the overhaul |
| `phase3-refresh.json`, `phase3-migration.json` | intermediate (heap figures of the first are invalid) |
| `overhaul-final.json` | 1.6.12 |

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
