# Comparison with similar software

Torrentizer does three things in one process: it **searches** many sources, **verifies** that a candidate really has reachable seeders, and **downloads** it with its own BitTorrent engine. No single existing project covers all three. Most tools cover one or two, and are normally combined into a stack.

This page compares Torrentizer with the closest alternatives. It was compiled in November 2026 from the projects' public documentation and community guides. Projects change, so check the linked sources before relying on a detail. Corrections are welcome.

## Where each tool sits

The stages of getting a torrent, and which tool covers which. Torrentizer is the only one spanning find, verify and fetch.

```mermaid
flowchart LR
    subgraph Find["1. Find"]
        direction TB
        JP["Jackett / Prowlarr<br/>(indexer proxies)"]
        BM["bitmagnet<br/>(DHT crawler)"]
        AB["autobrr / FlexGet<br/>(announces, RSS)"]
    end
    subgraph Decide["2. Decide"]
        direction TB
        SR["Sonarr / Radarr<br/>(library rules)"]
        TZ["<b>Torrentizer</b><br/>live peer probe,<br/>content check, groups"]
    end
    subgraph Fetch["3. Fetch"]
        direction TB
        CL["qBittorrent / Transmission / aria2"]
        ST["TorrServer / WebTorrent<br/>Stremio + debrid"]
        TE["<b>Torrentizer engine</b><br/>racing, failover"]
    end
    JP --> SR
    BM --> SR
    AB --> SR
    SR --> CL
    JP --> TZ
    TZ --> TE
    JP --> ST
    style TZ stroke-width:3px
    style TE stroke-width:3px
```

## Typical setups

Left: the common stack, where each box is a separate program with its own configuration. Right: Torrentizer, where the same steps run in one process.

```mermaid
flowchart TB
    subgraph Stack["Typical stack"]
        direction TB
        A1["Prowlarr"] --> A2["Sonarr / Radarr"] --> A3["qBittorrent"]
        A3 -. "stalled: manual or helper script" .-> A2
    end
    subgraph Torrentizer["Torrentizer"]
        direction TB
        B1["Search<br/>(Jackett + 9 built-in)"] --> B2["Group"]
        B2 --> B3["Probe peers<br/>+ content check"]
        B3 --> B4["Race two downloads"]
        B4 --> B5["Verified file"]
        B4 -. "stalled: next best source" .-> B3
    end
```

## The short version

| Question | Closest tools | How Torrentizer differs |
|---|---|---|
| "Search many torrent sites at once" | [Jackett](https://github.com/Jackett/Jackett), [Prowlarr](https://github.com/Prowlarr/Prowlarr), qBittorrent search plugins | Uses Jackett itself as one source, adds nine built-in ones, and merges by infohash. |
| "Download new episodes and movies automatically" | [Sonarr](https://sonarr.tv/), [Radarr](https://radarr.video/) | They pick a release from indexer data and hand it to a client. Torrentizer checks the swarm itself and keeps several candidates alive. |
| "Find torrents without trusting indexers" | [bitmagnet](https://github.com/bitmagnet-io/bitmagnet), [magnetico](https://github.com/boramalper/magnetico) (archived) | They crawl the DHT to build an index. Torrentizer searches existing indexes, then probes the live swarm. |
| "Stream without waiting" | [Stremio](https://www.stremio.com/) with Torrentio / Comet / MediaFusion, [TorrServer](https://github.com/YouROK/TorrServer), [WebTorrent](https://webtorrent.io/) | They optimise for playback, often through a debrid service. Torrentizer optimises for a finished, verified file. |
| "Grab releases the moment they appear" | [autobrr](https://github.com/autobrr/autobrr), [FlexGet](https://flexget.com/) | Different goal: they react to announces and RSS. Torrentizer reacts to what is alive right now. |
| "A BitTorrent client" | [qBittorrent](https://www.qbittorrent.org/), [Transmission](https://transmissionbt.com/), [aria2](https://aria2.github.io/) | Full-featured clients with uTP, inbound connections and large ecosystems. Torrentizer's engine is deliberately smaller and outbound-only (TCP and uTP). |

## Feature matrix

`Yes` = built in. `Partial` = limited, manual, or needs a plug-in. `No` = not a goal of the tool. `n/a` = does not apply to what the tool is.

| Capability | Torrentizer | Jackett | Prowlarr | Sonarr / Radarr | bitmagnet | qBittorrent (+ search plugins) | Stremio + Torrentio / Comet | TorrServer | autobrr |
|---|---|---|---|---|---|---|---|---|---|
| Searches many sources in one query | Yes | Yes | Yes | Yes (via indexers) | Own DHT index | Yes (plugins) | Yes (scrapers) | Partial (Torznab) | No |
| Merges duplicates by infohash | Yes | No | No | Partial | Yes (index key) | No | Yes | n/a | n/a |
| Seeder counts checked live, by connecting to peers | **Yes** | No | No | No | No | No | No | No | No |
| Reads the real file list before downloading | **Yes** | No | No | Partial (after download) | Yes (from DHT metadata) | After you add it | Partial | After you add it | No |
| Rejects wrong size, file type, executables, password-protected archive hints | **Yes** | No | No | Partial | Partial (classifier) | No | Partial | No | Partial (filters) |
| Treats several results as one wanted item | **Yes (groups)** | No | No | Yes (per episode or movie) | No | No | No | No | No |
| Runs several sources in parallel and keeps the winner | **Yes (racing)** | n/a | n/a | No | n/a | No | n/a | No | n/a |
| Replaces a stalled download with the next best source | **Yes** | n/a | n/a | Partial (failed yes, stalled needs a helper script) | n/a | No | n/a | No | n/a |
| Has its own BitTorrent engine | Yes | No | No | No (uses a client) | No (DHT only) | Yes | No (debrid or local engine) | Yes | No |
| Piece verification, rarest-first, endgame, resume | Yes | n/a | n/a | n/a | n/a | Yes | n/a | Partial | n/a |
| Works with no inbound port at all, by design | **Yes** | n/a | n/a | n/a | n/a | Works, but not designed for it | n/a | Not a goal | n/a |
| Downloads video from sites (yt-dlp) | **Yes** | No | No | No | No | No | No | No | No |
| Accepts pasted magnet, .torrent and plain file links | Yes | No | No | Partial (torrents via client) | No | Yes (torrents) | Partial | Yes (torrents) | No |
| Catalogue, metadata and library management | No | No | No | **Yes** | Yes (classifier) | No | Yes | No | No |
| Streams while downloading | No | n/a | n/a | n/a | n/a | Partial (sequential) | **Yes** | **Yes** | n/a |
| Web UI | Yes | Yes | Yes | Yes | Yes | Yes | Client app | Yes | Yes |
| Single process, no database server | Yes (SQLite) | Yes | Yes | Yes | No (needs PostgreSQL) | Yes | No | Yes | Yes |
| Authentication | Yes (one account) | Yes | Yes | Yes | No | Yes | Yes | Optional | Yes |

## Tool by tool

### Jackett and Prowlarr: indexer proxies

Both turn tracker and index websites into one Torznab/search API. **Prowlarr** adds automatic indexer sync to the \*arr apps and health and statistics pages. **Jackett** has the longer list of indexer definitions, and Prowlarr can use Jackett as an indexer.

- They return what the site claims. Seeder counts are copied from the page or tracker and are not verified.
- They never download anything. They need a client or an \*arr app behind them.
- **Relationship with Torrentizer:** complementary. Torrentizer uses Jackett as its biggest source, and its extra checks start where Jackett's results end.

Sources: [Prowlarr vs Jackett](https://selfhosting.sh/compare/jackett-vs-prowlarr/), [Prowlarr](https://github.com/Prowlarr/Prowlarr/).

### Sonarr and Radarr: library automation

They monitor a library of shows or movies, search indexers, rank releases by quality profile, send the choice to a download client and import the result.

- Strong at **what** to get: quality profiles, upgrades, naming, calendars, metadata.
- They decide from indexer data. A release with many claimed seeders and no reachable peers is still chosen.
- Failed downloads can be blocklisted and searched again. Stalled torrents are not handled by default and community helpers such as [ArrStalledHandler](https://hub.docker.com/r/tommythebeast/arrstalledhandler) fill the gap.
- **Relationship:** different layer. Torrentizer has no library, calendar or quality profile. Use \*arr to decide what you want, and Torrentizer when you want one specific item to actually arrive.

### bitmagnet and magnetico: DHT crawlers

[bitmagnet](https://github.com/bitmagnet-io/bitmagnet) crawls the BitTorrent DHT, fetches metadata for every infohash it sees, classifies the content, stores it in PostgreSQL and serves a search UI, a GraphQL API and a Torznab endpoint for the \*arr apps. It is MIT licensed and pre-1.0. [magnetico](https://github.com/boramalper/magnetico) is the older equivalent and is archived.

- Independent of tracker sites, and good at finding things no indexer lists.
- It indexes that a hash **exists**. It does not check whether anyone can be reached **now**.
- It does not download, and it needs PostgreSQL plus a long crawl before the index is useful.
- **Relationship:** different approach. bitmagnet builds its own index, Torrentizer searches existing ones and checks what is alive. Torrentizer has no bitmagnet source today.

### qBittorrent, Transmission, aria2: BitTorrent clients

Mature, fast, full protocol coverage (DHT, PeX, uTP, encryption, port mapping, IPv6, BitTorrent v2 in some of them), huge communities and remote-control APIs. qBittorrent also has a [search plugin](https://github.com/qbittorrent/search-plugins) system based on Python scripts.

- They download whatever you add. They do not decide whether a torrent is a good choice, and they do not switch to another torrent of the same content if one is dead.
- They work best when they can accept inbound connections.
- **Relationship:** if you need uTP, v2 torrents, private-tracker features, or an established client with a large ecosystem, use one of these. Torrentizer replaces the client only for the "find a working one and fetch it" workflow.

### Stremio with Torrentio, Comet, MediaFusion, Zilean: streaming add-ons

These are stream finders. Torrentio scrapes many sources. [Comet](https://github.com/g0ldyy/comet) and MediaFusion can be self-hosted, use Jackett/Prowlarr and other scrapers, and typically check a debrid service for **already cached** releases. Zilean adds results from a debrid-community hash list.

- Excellent for instant playback, because a debrid service has already fetched the content.
- The availability check is about the debrid cache, not about live peers, and it depends on a paid third-party service.
- **Relationship:** different use case. Torrentizer is for people who want the file on their own disk, with no third-party debrid account.

### TorrServer and WebTorrent: streaming engines

[TorrServer](https://github.com/YouROK/TorrServer) (Go) streams a torrent over HTTP with a cache, a web UI, an API for other apps, optional DLNA, and Torznab search. [WebTorrent](https://webtorrent.io/) (JavaScript) streams in browsers and Node.

- Built to play while downloading. They prioritise early pieces over completeness.
- A dead torrent stays dead: no cross-source verification, no failover.
- **Relationship:** pick one when you want to watch immediately. Pick Torrentizer when you want a verified finished file and don't mind waiting for the check.

### autobrr and FlexGet: automation by announce and RSS

[autobrr](https://github.com/autobrr/autobrr) watches IRC announce channels and RSS feeds and pushes matching releases to a client, so you get the torrent very early in its life. [FlexGet](https://flexget.com/) is a scriptable pipeline (RSS, HTML, CSV and more) with a large plug-in set.

- Early grabs mean good swarms on private trackers, and they are built for ratio-conscious users.
- Configuration is rule-based and file-driven. There is no live peer check and no search box.
- **Relationship:** orthogonal. They answer "tell me when something new appears". Torrentizer answers "I want this one, find a source that works".

## What is unique to Torrentizer

1. **It verifies the swarm itself.** Tracker scrape and announce, DHT lookups and peer exchange find peers, then each peer gets an outbound BitTorrent handshake, a metadata fetch and a bitfield read. Only confirmed seeds count. None of the tools above does this as part of search.
2. **It judges the real content.** The file list from the torrent's own metadata is checked against your size and file-type filters, and for executables in non-software torrents and password-protected archive hints, before a byte is downloaded.
3. **It works on the want, not the torrent.** A *group* collects several results for the same content. All stay under watch, and failure of one never ends the job.
4. **It races and fails over.** Two downloads run at once, the faster has priority, the loser is deleted, and a stalled one is replaced by the next best source.
5. **It is one self-contained program.** Search, probe, engine, UI and optional Jackett and yt-dlp management run in one Java process with SQLite. No client to configure, no \*arr stack, no database server.
6. **It is built for outbound-only networks.** No open ports, no UPnP, no inbound dependency. Everything is discovered by polling.
7. **It also downloads video from websites** (yt-dlp and ffmpeg) and plain http(s)/ftp files from the same UI, next to magnet and `.torrent` links.

## Where other tools are better

Being honest about the trade-offs:

- **Protocol coverage.** Outbound TCP and uTP, and hole punching as the dialing side only (a relay must introduce the peer). No inbound uTP and no BitTorrent v2. Mature clients cover all of these, and their uTP congestion control has had years of tuning on real networks, which this one has not.
- **Library management.** No metadata, quality profiles, calendars or renaming beyond the group name. Sonarr, Radarr and bitmagnet are far ahead.
- **Streaming.** Files are available when they finish. Stremio stacks, TorrServer and WebTorrent play immediately.
- **Security.** A single account with no roles or API keys, and no TLS of its own. Run it on a trusted network or behind a reverse proxy with HTTPS.
- **Scale and maturity.** A younger project compared with tools that have large user bases and years of hardening.
- **Private trackers.** Ratio tracking, freeleech awareness and IRC announce are the territory of autobrr, the \*arr apps and mature clients.
- **Not a crawler.** Torrentizer finds only what existing indexes list. For content no index knows about, use a DHT crawler such as bitmagnet.

## Typical combinations

| You want | Use |
|---|---|
| One specific file that must actually arrive, with no babysitting | **Torrentizer** |
| A TV and movie library that grows by itself | Prowlarr + Sonarr + Radarr + a client such as qBittorrent |
| The widest independent index, no tracker sites involved | bitmagnet, optionally feeding the \*arr apps or Torrentizer |
| Instant playback on a TV | Stremio + Comet / Torrentio + a debrid service, or TorrServer |
| The earliest grab on private trackers | autobrr + a client |
| Maximum protocol support and tuning | qBittorrent, Transmission or aria2 |

These tools mix well. Torrentizer can use an existing Jackett as its source (see the [README](README.md)), and a client or \*arr stack can keep running next to it.
