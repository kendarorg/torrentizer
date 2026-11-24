# Torrent Hunter: Project Plan 

## Purpose

A self-hosted, all-Java application for situations where torrent search results show unreliable peer counts. It takes the results of a search, verifies which magnets actually have reachable seeders, and downloads the content from the best sources. It is designed for an outbound-only network: no open ports and no inbound connections, with all discovery done by polling. It is installed with Docker Compose and controlled through a web interface.

## Scope

The application covers searching, grouping results by search, polling and verifying candidates, downloading with a built-in engine, and managing everything through a browser. It is built on the existing tracker search engine, which is adapted to fit. It has no authentication and is intended for a trusted local network. It uses no external torrent client.

## Architecture

The system runs as two containers: Jackett and a single Java 21 application that contains every other part. The application exposes a REST API, serves the web interface as static files, and stores its state in a SQLite database on a mounted volume. Downloads are written to a second mounted volume. If a VPN container is used, the application shares its network.

Inside the application, the parts are the search engine, a group manager, tracker pollers, a DHT poller, a probe engine, a download engine, a storage layer and an event stream to the browser. All network work runs on virtual threads under shared global limits. Database work and any native calls run on a small set of platform threads.

## Search engine

The existing tracker search engine is the foundation of the application, and it can be modified freely to fit the new design. Its code is reviewed against this plan, and every part that overlaps is reused and adapted rather than rewritten. Likely candidates are the Jackett and other source clients, result parsing and normalization, magnet link parsing, any tracker communication code, the HTTP client setup, configuration handling, and the result data model. Only what is missing is written from scratch.

Before every search, the engine fetches the current list of configured indexers from Jackett, so the search always uses the indexers that are set up at that moment. Indexers added, removed or disabled in Jackett take effect on the next search, with no restart and no manual sync. The search then queries the indexers from that fresh list in parallel, each with its own timeout, so one slow or failing indexer delays nothing and is simply missing from that search's results. Each indexer's response time and failures are recorded and shown in the interface. If the list can't be fetched, the search falls back to the last known list and warns the user.

The engine's result model is extended directly to become the application's candidate format, with title, size, infohash, magnet link, tracker list and source indexer. Infohash and tracker extraction from magnet links, and merging of duplicates that share an infohash, are built into its result handling. Its configuration is adapted to read from environment variables or a mounted file, and its network work is moved to virtual threads.

The engine's instant tracker vitality check, which makes searches slow, is removed. Searches return results as soon as the indexers answer, with no network checks against trackers or peers. Checking whether a hash is alive is handled entirely by the background polling and probing described below. Any tracker scrape or announce code from the old check is reworked into the new batched tracker pollers.

### Query handling

The indexers are always queried with every term of the search, with the quotation marks stripped, so they return the widest possible set of results. Double-quoted parts of the query are then applied as filters on the returned results: a result is kept only if its title contains every quoted phrase exactly, ignoring case. Unquoted terms are left to the indexers' own matching and are not filtered again. A query with no quoted parts returns the indexers' results unfiltered.

### Optional filters

The user can also narrow the results with two optional filters, applied after the quoted-phrase filter.

**File type groups.** A multi-select set of checkboxes for groups such as videos, audio, compressed archives, images, documents, software and ebooks. Each group is defined by a list of file extensions and the matching indexer categories. At search time, a result is kept if its indexer category or the extensions visible in its title match any selected group. Because a result's real file list is only known once its metadata arrives, the same selection is stored with the group and enforced again during the content check, and candidates whose files don't match are rejected. With no group selected, this filter is off.

**Size range.** An optional minimum and maximum size, each entered with a unit of MB or GB. Either bound can be left empty. At search time the filter uses the size reported by the indexer, and it is enforced again against the real total size once metadata arrives, since reported sizes are sometimes wrong.

All filters are applied by the application, not by the indexers, so they behave the same across every source. The interface shows how many results each filter removed, so an overly strict filter is easy to spot.

The user reviews the filtered results in the interface and selects which hashes to hunt. The query, filters and selection are saved with the group.

## Groups

Each search produces a content group: the set of hashes the user selected as sources for the same content. A group exists to produce one completed download. Groups are the unit the user creates, monitors and cancels.

Each group keeps two downloads running at all times, as long as enough working candidates exist. The two race each other. The faster one gets bandwidth priority, and the other is throttled to a small share. Priority is re-ranked every few minutes based on actual throughput. When one completes and verifies, the other is cancelled and its partial data deleted, polling for the group stops, and the group is marked complete. If a download stalls or fails, the best remaining candidate is promoted in its place. If every candidate expires without finding peers, the group is marked as having no working source, so the user can repeat the search later.

## Polling

Polling uses two groupings that cross each other. Content groups decide which hash wins. Tracker groups decide how hashes are polled. Every hash belongs to one content group and to the tracker groups of every tracker it lists.

Each tracker has its own poller and schedule. It first scrapes all of its hashes in batches, which costs only a few requests for hundreds of hashes. It then announces only for the hashes the scrape showed as alive, or for which no scrape data is available, and reuses its connection identifier across announces. Each tracker's own intervals are respected. Tracker health is tracked, and unresponsive trackers are backed off progressively and eventually disabled.

The DHT acts as an additional tracker with its own rate limit. It is used for hashes whose trackers are all dead or return too few peers. Peer exchange adds peers from connections that are already open.

Polling intervals adapt to each hash's state: frequent for hashes that have shown any peers, slower for empty hashes, and slower still after hours of silence. A hash stops being polled when its watch window expires, which defaults to between six and twelve hours. Start times are spread randomly so polls never fire in bursts. Because trackers and the DHT store peer lists for around half an hour, polling every five to fifteen minutes catches peers that announced while the application wasn't listening.

When a hash is removed, because its group won, it expired or it failed verification, it is removed from every tracker group. A tracker left with no hashes stops polling.

## Verification

Each new peer for a hash is probed with an outbound connection. A probe performs the BitTorrent handshake and the extension handshake, fetches the torrent's metadata, and reads the peer's bitfield. A peer with a complete bitfield counts as a confirmed seed. Once metadata arrives, the file list is checked for sane sizes and expected file types, and rejected if it contains executables or password-protected archives where none belong. The group's file type and size filters, if set, are enforced at this point against the real file list and total size.

A candidate is ready for download when its metadata has been received, it has passed the content check, and it has at least one confirmed seed. Candidates are ranked mainly by confirmed seeds, then by reachable peers, then by how quickly their metadata arrived. Scrape counts are used only to decide what to probe first, never for the final decision, because they include peers that an outbound-only client can never reach.

Each hash keeps a record of every peer tried and the result, with growing intervals between retries. Dead peers are never redialed in a loop.

## Download engine

The download engine shares its peer-wire code with the probe engine, so a successful probe connection can become a download connection directly. It requests data in small blocks with several requests outstanding per peer. It picks the rarest pieces first after a random start, and switches to endgame mode for the final pieces. Every piece is verified by its hash, and peers that repeatedly send bad data are banned. Data is written directly into the target files. The engine uploads to the peers it is connected to, because peers favor clients that give back; this works even without inbound connections. Rate limiting per download and globally implements the priority and throttling between racing downloads. Verified-piece progress is saved periodically so downloads resume after a restart.

The DHT is handled by the mldht library. Everything else is either adapted from the existing engine or written in-house, using the unmaintained bt project only as reference material. TCP is the only transport at first. Support for the newer v2 torrent format, which allows identical files to be shared across different torrents, comes later, followed by uTP and holepunching, which recover some connections to peers that are also behind routers.

## Concurrency

All probes and downloads share one connection budget, which starts at a few hundred simultaneous connections and adjusts automatically to the observed connection failure rate. Each hash also has its own smaller limit, so popular hashes don't starve the others. Connection timeouts are short, because most probed peers are dead. Probe connections are closed in a way that avoids leaving sockets waiting in the operating system, which would otherwise exhaust the available ports. The real limits come from the router and the VPN, not from the machine, so the defaults are conservative and the limits can be changed in settings.

## Storage

SQLite runs in write-ahead logging mode, so reads never block writes. A single dedicated writer thread owns the only write connection. All other parts of the application submit their writes to it through a queue, and it commits them in batches. Reads use a small pool of read-only connections. Because the database driver uses native calls, all database access stays off virtual threads.

Only what is needed to resume after a restart is persisted: groups, candidates and their state changes, tracker health, indexer statistics, download progress, and settings. Fast-changing data stays in memory, including probe attempts, live connections, speeds, peer lists and retry history.

## Interface

The web interface is built with Vue 3 loaded directly in the browser, with no build step. The Vue library is bundled inside the application so it works offline. The backend pushes live updates to the browser through server-sent events.

The interface has these views:

- **Search:** run queries with optional quoted phrases, file type group checkboxes, and a minimum and maximum size with an MB or GB unit for each. See which indexers answered and how fast, and how many results each filter removed, then create groups from the selected results.
- **Groups:** each group's state, best candidates, and a cancel control.
- **Group detail:** every candidate's state, peers and trackers, with controls to force-promote or drop individual hashes.
- **Downloads:** progress, speed, estimated time and priority, with cancel controls.
- **Trackers:** health and backoff state.
- **Settings:** connection limits, polling intervals and watch windows.

When cancelling a group or a download, the user chooses whether to keep or delete partial data.

## API

The REST API covers running searches with their optional filters, listing the available file type groups, creating groups and adding hashes to them, listing groups and showing their details, cancelling groups, dropping or force-promoting individual candidates, listing and cancelling downloads, reporting tracker and indexer health, reading and changing settings, and providing the live event stream. It requires no authentication.

## Installation

The project includes a Compose file with two services, Jackett and the application. The application image is built in two stages: one compiles the Java code into a single runnable archive, and the other runs it on a Java 21 runtime image. Configuration comes from environment variables or a mounted file: the Jackett address and key, other source settings, connection limits, polling interval and watch window. The database and downloads live on mounted volumes. Optionally, the application can be attached to a VPN container's network.

## Milestones

1. **Engine adaptation:** review the existing search engine, remove the vitality check, add the indexer list refresh before each search, add quoted-phrase, file type and size filtering, extend the result model, and adapt configuration and threading. Set up Compose, expose search through the API, and build the search view. NO RETROCOMAPTIBILIY
2. **Groups and polling:** groups, storage, batched tracker polling built on any reusable tracker code from the engine, the groups view and live events.NO RETROCOMAPTIBILIY
3. **Probe engine:** the probe engine and content checks, producing a working tool that identifies live hashes.NO RETROCOMAPTIBILIY
4. **Download engine:** piece picking, verification, storage, uploading and resume.NO RETROCOMAPTIBILIY
5. **Racing and control:** the two-download race, rate limiting, the stall watchdog, cancellation, and the downloads view.NO RETROCOMAPTIBILIY
6. **Discovery and tuning:** the DHT, peer exchange, adaptive limits, and the trackers and settings views.NO RETROCOMAPTIBILIY
7. **Later additions:** v2 torrent support, file deduplication across torrents, then uTP and holepunching.NO RETROCOMAPTIBILIY
8. **Inline Jackett (done: JackettManager, ServerConfig JACKETT_* settings)** when starting without jackett configured should create a local jackett downloading it and running it internally. when running in docker compose should have jacket settings. like this can run locally without other crap and when dockerized can have a dedicated instance. Should download a "portable jackett" without polluting the environment .should work win,linux,possibly macos


Milestone four is the largest. Milestones one through three are useful on their own.