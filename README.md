<p align="center"><img src="docs/icon-512.png" width="96" alt=""></p>

# Library of Alexandria

**One manga. One unified chapter list. Multiple underlying sources.**

Library of Alexandria is a single Mihon / Tachiyomi-compatible extension that searches several manga
providers at once, recognises the same series across them, merges their chapter lists into one
de-duplicated list, fills gaps from whichever provider has the missing chapters, picks the best release
per chapter, and chooses the best authentic cover art. It runs entirely on your device; the only
infrastructure is a static GitHub repository.

Since **1.6.7** it works from the providers' own information alone: by default it makes **no requests to
MangaBaka, AniList or any other metadata service** (MangaBaka/AniList remain an optional enhancement).

> Status: early release — current version **1.6.11** ([release notes](https://github.com/KarsTheUltimateCreation/library-of-alexandria/releases)).
> 1.6.12 (performance and reliability overhaul, described below) is built from `main` and awaiting device validation;
> it is not published yet.
> See [Compatibility](docs/COMPATIBILITY.md) for exactly what has and has not been verified on each app.

## Install

1. In Mihon: **More → Settings → Browse → Extension repos → Add**, and paste
   ```
   https://raw.githubusercontent.com/KarsTheUltimateCreation/library-of-alexandria/repo/index.pb
   ```
   In Tachimanga: add the same URL as an extension repository (see Tachimanga's
   [Extension Repositories guide](https://tachimanga.app/help/guides/repositories.html)).
2. **Browse → Extensions**, install **Library of Alexandria**.
3. Open its settings (gear icon next to the source) to adjust behaviour — every enhancement is optional.

Requires an app supporting extension lib **1.6** (Mihon 0.21+, Tachimanga 4.16+).

## What it does

| Feature | How |
|---|---|
| Multi-source search | The five most relevant healthy providers first (all of them when they find nothing confident, or when you scroll past the end of the results); once an exact match is in, the others get 1.5 s more and the rest arrive on the next page; the results page never waits more than 6 s for a provider — unless nothing was found, when every remaining provider is asked with up to 15 s before reporting no results (a bulk migration searches while the library updates). One series is one result even when sites name it differently (one site's title is another's alternative title), a site lists it twice, or credits its authors under other spellings; each result is named after the title closest to the search. A work saved under two identities (e.g. "Attack on Titan" and "ATTACK ON TITAN" from different sites, with the same id or the same title and authors) is shown as one of them, and a work keeps the result it was first shown as on later pages; both old entries keep working. A gallery that only *references* a series (a parody) is a separate, lower-ranked result. With external metadata enabled, MangaBaka (or AniList) is searched too |
| Sources per series | At most 5 linked sources are read from and refreshed per series; further confirmed matches are kept as *spares* and promoted without a new search when a linked source fails or chapters are missing. Older series with more links are trimmed only of sources that add no chapter of their own — the cap never costs a chapter |
| Request control | Each service's request rate adapts: a 429 halves it, it recovers gradually once the 429s stop. Identical provider searches and detail lookups are shared between search, linking and updates for 20 min |
| Library updates | Incremental: one request to a provider's update feed (MangaPill, MangaDex) tells which series changed; other lists are refreshed on an adaptive interval from each series' release cadence (every update when a chapter is due, up to 36 h right after a release, 72 h for finished series), the two providers furthest ahead before the others. A provider out of rate-limit tokens is not waited for when another linked one reaches as far. A series whose sources are all unchanged is left as it is (no rewrite). Searching for more sources happens in the background when providers are idle, never during the update (except for a series with fewer than two sources) |
| Migrations | Opening a search result does not wait behind a provider that a bulk migration is already queueing on; that link is verified in the background once the provider is idle |
| Speed | Per-request network timeouts adapt to each provider's measured latency and start only when a request is actually sent; a failing provider cools down (2 → 30 min; up to 6 h, with a retry after each cool-down, when it blocks requests or its pages no longer parse); a service's `Retry-After` (seconds or HTTP date) pauses every caller of that service instead of being retried early; recent chapter lists are reused instead of refetched; identical concurrent requests are merged |
| Source discovery | Opening a series searches the most promising healthy providers first (past hit rate, health, content-type specialty); the rest are searched only when chapters are missing, a linked source fails, or *Search every source* is on |
| Series identification | Ids the providers publish (AniList / MAL / MangaUpdates / MangaDex links) first, then all title variants with edition guards: *"Solo Leveling Novel"*, *"(Volume Version)"*, sequels and doujinshi are never merged with the main work. **Equal titles are never enough**: a link needs an author, year, id or second title in common; different authors keep same-title works apart; uncertain copies stay separate and can be linked by hand. Confirmed links are remembered, so search keeps showing a library entry as that entry whatever the provider order |
| Details | Description, authors, genres, status and cover are combined from the linked providers field by field (first substantial value in a fixed precedence; a blank or *unknown* value never replaces a known one; nothing is invented); the description names the source of each field |
| Chapter aggregation | One entry per series; chapters from all linked providers merged and ordered |
| Deduplication | Structured chapter identities: `10`, `10.1`, `10.10`, `10 Part 1`, `10 Extra`, `S2 Ch 10`, volume-reset numbering are all distinct; `Ch. 010`, `Episode 10`, `Chapter 10 [English]`, `Chapter 10 - Reupload` are the same. Alternatives are never discarded |
| Missing chapters | Chapters absent from one provider are filled from another; gaps no provider fills are reported as *possible*, chapters beyond the translated range as *likely untranslated* — nothing is invented |
| Per-chapter quality | Top candidates' page lists and a few image headers (48 KB range requests) are compared: completeness first, then resolution/compression, reliability, preference |
| Fallback | A failing *or timing-out* provider → next release; a stalled candidate never holds up the per-chapter comparison; a failing page image — including one whose download breaks off after it started — → the same page of another release, located by comparing the pages around it: identical files, distinctive page shapes, or file sizes that follow each other (an extra credits page is skipped; when the pages contradict each other, nothing is substituted). When all pages share one size and their file sizes are unknown or uniform, the same position is used if the page counts match; that case is not verified and could show a wrong page |
| Offline resilience | Provider links and the last known chapter list of each linked provider survive app restarts (bounded); an outage keeps the chapters you already have instead of removing them, even when the cached list was evicted (rebuilt from the app's own chapter records); a list that suddenly shrinks (an error page) keeps its chapters until three refreshes in a row confirm the removal |
| Covers | Search results show the sharpest cover among the sites carrying the series (measured sizes, else each site's typical size; Google preview thumbnails last). Every linked source's cover (plus MangaBaka raw art / AniList when enabled) is measured at once — first 64 KB only, one 2.5 s budget, alongside the chapter list so it adds no wait — and sizes are remembered for 30 days; the highest resolution wins, scored by resolution, bytes/pixel (catches upscales and over-compression), aspect, authenticity, original-language edition; fallback to the next candidate if loading fails |
| External metadata | Off by default. MangaBaka and/or AniList (catalogue details, original chapter count, catalogue filters and popular lists), cached and rate-limited, when enabled |

English only. Bundled providers (the **18+ content** switch, off by default, controls exactly Hentai20, Hentai2Read,
NHentai, Hitomi, E-Hentai and Pururin; Hiperdex, Omega Scans, ManhwaRead and mixed catalogues follow their own source
checkbox, so the switch is not a promise that every remaining result is non-adult):

- **Series:** MangaDex (API, English chapters only; used for chapters, never for covers or standalone results),
  WeebCentral, MangaPill, MangaKatana, MangaRead, mgeko (mostly manhwa/manhua) and Atsumaru (API, several
  scanlation groups per chapter); since 1.6.6 also Asura Scans (API, manhwa) and MangaTown (large manga catalogue);
  since 1.6.8 MangaFire (API, large catalogue, original-size covers), MangaTaro (API), Flame Comics (manhwa group) and
  Manga Ball (API; only chapters on its mirror that loads without a Cloudflare browser check — a small part of its
  library). Provider ids added from 1.6.6 on are namespaced `loa_`.
- **Adult series:** Hiperdex, Omega Scans, ManhwaRead, Hentai20 and Hentai2Read — searched to link a series only
  when it is adult content. ManhwaRead and Hentai2Read sit behind Cloudflare and need the app to solve the challenge.
- **Galleries** (doujinshi, one-shots): NHentai, Hitomi, E-Hentai and Pururin — English galleries only, shown as
  their own search results (one chapter each), never searched to link catalogue series.
- **Numbered parts** ("Title", "Title 2", "Title 3" …) published as separate entries on the gallery sites, Hentai2Read
  and Manga Ball ("[H]" titles) are shown as one series whose chapters are the parts, combined across those sites;
  new parts are picked up when the chapter list refreshes.

See [Adding a provider](docs/ADDING_SOURCES.md).

Search results are ordered by how well each title matches the query (exact titles first); provider hits that
only loosely resemble the query are not shown. The filter sheet (sort, type, status, content rating, genres
with include/exclude) searches the MangaBaka catalogue when MangaBaka is enabled; otherwise the filters are
applied to provider results as far as the providers report each field (unreported values do not match an
include filter; only title sorting is available).

The series description ends with a short report: linked sources, recovered chapters, possible gaps,
untranslated range and metadata attribution.

## Settings

Fourteen settings, all optional. Deduplication, missing-chapter recovery, source fallback, timeouts, request pacing,
concurrency and caching are always on and tune themselves.

- **High-quality covers**
- **Reading quality** – Best / Balanced / Data saver / Fastest (first working source, no comparison)
- **Preferred source**, **Special chapters**, **Separate translations**
- **External metadata** – **Off** (default, no requests to metadata services) / MangaBaka + AniList / MangaBaka only /
  AniList only; **Source report** in the description
- **Sources** – enabled providers; **18+ content** (off by default; while off, the six explicit providers are not listed,
  searched, linked, read from or used for covers or fallback, and their saved on/off choices are kept — reopen settings
  to see the source lists change); **Search every source** (thorough discovery when a series is opened, and every
  provider on the first search page); **Manual series links** (`p:mangapill:<id> = weebcentral:<id>, mangadex:-`;
  older entries use their `mb:`/`al:` id). Removing a line returns that series to automatic matching.
- **Export / import confirmed links** – shows the links confirmed on this device in the manual-links syntax (to copy);
  pasting links exported elsewhere adds them to the manual links (existing entries are kept)
- **Provider health** – per provider: success rate, usual response time, and whether it is cooling down or broken
- **Clear cache**

Search also accepts identity keys directly: `mb:3397`, `al:105398`, `p:mangadex:<uuid>`.

## Development

```
core/        host-independent engine (pure Kotlin/JVM, unit tested)
extension/   Mihon/Tachiyomi glue (HttpSource, settings)
buildSrc/    signed JVM-jar packaging
scripts/     repository index generator, icon, signing key helper
docs/        architecture & research, compatibility, releasing, adding providers
```

```sh
./gradlew :core:test                               # offline unit tests
LOA_LIVE=1 ./gradlew :core:test --tests '*Live*'   # live tests against the real services
./gradlew :extension:assembleRelease               # APK + JAR
```

Read [Architecture](docs/ARCHITECTURE.md) for the research findings and design, and
[Releasing](docs/RELEASING.md) for signing and publishing.

## Credits and licence

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
Provider parsing for WeebCentral, MangaPill, MangaKatana, MangaRead (Madara), mgeko, Atsumaru, Hiperdex (Hiper), Omega Scans (HeanCMS), ManhwaRead, Asura Scans, MangaTown, MangaFire, MangaTaro, Flame Comics and Manga Ball and the JAR packaging are adapted from
[keiyoushi/extensions-source](https://github.com/keiyoushi/extensions-source) (Apache-2.0).
Optional metadata from [MangaBaka](https://mangabaka.org) (MangaBaka-original data CC BY-NC-SA 4.0) and
[AniList](https://anilist.co), only when enabled. Library of Alexandria hosts no content.
