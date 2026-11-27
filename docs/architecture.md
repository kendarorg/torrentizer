# Architecture

Torrentizer is one Java 21 process, optionally next to a Jackett process or container. It exposes a REST API, serves the UI as static files, and keeps its state in SQLite.

```mermaid
flowchart LR
    browser1([browser]) -- HTTP/SSE --> WebServer
    WebServer --> SearchService
    SearchService --> Sources["Jackett + 9 sources"]
    WebServer --> GroupManager
    GroupManager -- events --> EventBus
    EventBus -- SSE --> browser2([browser])
    GroupManager --> RaceManager --> DownloadEngine --> peers1([peers])
    GroupManager --> ProbeEngine --> PeerProbe --> peers2([peers])
    GroupManager --> Pollers["PollManager (one TrackerPoller per tracker) + DhtPoller"]
    GroupManager --> Store --> Db["Db (SQLite, one writer thread)"]
```

The entry point is `com.torrentizer.web.Server`, which wires everything together from `ServerConfig`.

## Packages

| Package | Responsibility |
|---|---|
| `web` | `WebServer` (JDK `HttpServer` on virtual threads): REST API, static files and the SSE stream. `EventBus` fans events out to browsers. `Server` is the wiring. |
| `config` | `ServerConfig`: environment variables and `config.json` |
| `search` | `SearchService` pipeline, merging, filters (`FileTypes`), per-source statistics (`IndexerStats`) |
| `search.engines` | One class per source plus the Jackett client |
| `jackett` | `JackettManager` and `JackettInstaller`: run a portable Jackett and add public indexers |
| `group` | `GroupManager`, candidates, states, ranking, rename and move of finished files |
| `poll` | `PollManager`, one `TrackerPoller` per tracker, schedules, tracker health and backoff |
| `tracker` | HTTP and UDP tracker clients (scrape and announce) and bencode |
| `dht` | `DhtPoller` and the mldht client |
| `peer` | The wire protocol: handshake, extension handshake, metadata transfer (BEP 9), peer exchange (BEP 11), hole punching messages (BEP 55), bitfields, `PeerProbe` |
| `utp` | uTP (BEP 29): `UtpMux` (one shared UDP socket, demultiplexing, timer) and `UtpConnection` (reliable stream, selective acks, LEDBAT congestion control) |
| `probe` | `ProbeEngine`, the shared `ConnectionBudget`, retry backoff and the `ContentCheck` |
| `download` | `DownloadEngine` and `Download`, `PiecePicker`, `PieceStorage`, `FileMap`, rate limiter, resume progress, `RaceManager` |
| `storage` | `Db` (schema, writer thread, read pool) and `Store` |
| `ytdlp` | yt-dlp and ffmpeg management and the video download queue, plus plain http(s)/ftp file downloads (`Ftp` is a small resumable FTP client; failed transfers are retried and continue from the `.part` file) |
| `cleanup` | Finds and deletes unused partial data |

## The search pipeline

1. **Fetch the indexer list.** Before every search the Jackett engine asks Jackett for its currently configured indexers. Added, removed and disabled indexers take effect on the next search, with no restart. Indexers on the blacklist (`IndexerBlacklist`, saved in the `settings` table under `indexers.blacklist`) are skipped, both Jackett indexers and built-in sources.
2. **Query everything in parallel**, one virtual thread each, with every term and the quotes stripped. Each source has its own timeout (30 seconds per Jackett indexer), so a slow or failing source is simply missing from that search. Response times and failures are recorded in `IndexerStats` and saved.
3. **Merge** results by infohash. The best seeder count wins and trackers, sources, magnet and torrent URL are combined. Results without a usable hash are dropped.
4. **Filter**: quoted phrases, then file types, then size. Unknown sizes pass, because they are enforced later against the real size.
5. **Guess the kind** (`video`, `audio`, `software`, `ebook`, `iso`) from the title and sort by reported seeders.

There are no tracker or peer checks here. Whether a hash is alive is decided only by the background polling and probing below.

## Groups

A group is the unit you create, watch and cancel. It has one purpose: produce a single finished download of one piece of content. It holds the candidates (hashes) you selected, the filters, and a history of state changes.

A hash is watched for **one group at a time**. `GroupManager` owns the lifecycle (create, add, drop, promote, cancel, expire, recheck) and writes every change to the store. A sweeper runs every 30 seconds and expires candidates whose watch window ended. A group with no live candidates left becomes `NO_WORKING_SOURCE`.

## Polling

Two groupings cross each other. **Content groups** decide which hash wins. **Tracker groups** decide how hashes are polled. Every hash belongs to one content group and to the tracker group of every tracker it lists.

Each tracker has its own `TrackerPoller` and schedule:

1. It **scrapes** all its hashes in batches, which costs a few requests for hundreds of hashes.
2. It **announces** only for hashes the scrape showed as alive, or those with no scrape data, and reuses its connection id across announces.
3. It respects the interval the tracker asks for, capped by `trackerIntervalCapSec`.
4. Failures are counted per tracker. It backs off progressively (`backoffBaseSec` up to `backoffMaxSec`) and is disabled after `trackerMaxFailures`. You can re-enable it in the UI.

Polling frequency adapts to each hash: `pollActiveSec` if it showed peers recently, `pollIdleSec` if empty, `pollSilentSec` after `silentAfterHours` without a peer. Start times are spread randomly (`startSpreadSec`). A hash stops being polled when its watch window (a random value between `watchMinHours` and `watchMaxHours`) ends. When a hash is removed it leaves all tracker groups, and a tracker with no hashes stops polling.

The **DHT** acts as one more tracker with its own rate limit (`dhtRatePerMin`). It is used for a hash when all its trackers are dead or unsupported, or when it has fewer than `dhtMinPeers` known peers. **Peer exchange** adds peers from connections that are already open.

## Connections: TCP, uTP and hole punching

`PeerConnection.open` is the one place peers are dialed (probes and downloads). TCP starts first. uTP joins after 300 ms, or at once when TCP fails, and the first connection that completes the BitTorrent handshake wins; the other is dropped. A host that answers TCP but does not speak BitTorrent fails at once, without trying uTP. Everything above the handshake is the same for both, because `PeerConnection` only sees a stream.

- **uTP** (`utp` package): one UDP socket for all connections, with the connection id and remote address as the demultiplexing key. Packets carry at most 1200 bytes of payload (fits the IPv6 minimum MTU). Reliability uses sequence numbers, selective acks, fast retransmit on three SACKed packets or duplicate acks, and a retransmission timer. Congestion control is LEDBAT: slow start until the first sign of queueing delay, then a window aimed at 100 ms of delay over the base delay. It is tuned only against loopback with simulated loss.
- **Hole punching** (BEP 55): a download remembers which connected peer told it about each address (peer exchange). When dialing an address fails on both transports, and that introducer is connected over uTP and advertised `ut_holepunch`, the download sends it a rendezvous request. Addresses the introducer flagged as having no uTP (PEX flag `0x02`) are skipped. When a relay answers with `connect`, the download dials that address over uTP from the same UDP port, so the NAT mapping matches. A rendezvous request sent to us is answered with a "not supported" error, because we never relay.
- **Limits:** no inbound uTP, so a peer that dials us first cannot be accepted; only the dialing side of a punch exists. A relay connected over TCP cannot be used, because the address it sees for us would be our TCP port.

## Verification

Every new peer of a hash is **probed** by `PeerProbe` with an outbound connection (see below):

1. BitTorrent handshake for the infohash.
2. Extension handshake.
3. Metadata download (if the group does not have it yet), checked against the infohash.
4. Bitfield read. A peer with a complete bitfield is a **confirmed seed**.
5. The connection lingers briefly for the peer's first peer exchange message, which can reveal more peers.

The `ProbeEngine` runs probes under the shared `ConnectionBudget` (global limit, per-hash limit, short connect timeouts). It remembers each peer tried and the outcome, and retries with growing waits and a maximum number of attempts, so dead peers are never redialed in a loop. Probe connections are closed in a way that avoids leaving sockets waiting in the operating system.

When metadata arrives, `ContentCheck` rejects a torrent if any of these is true:

- It has no files, a total size of 0, or an implausible size (over 20 TiB).
- A file path is unsafe (for example `..` segments).
- The total size is outside your size filter, or no file matches your file type filter.
- It contains an executable (`exe`, `scr`, `bat`, `cmd`, `msi`, `vbs`, `jar`, `lnk`, `com`, `ps1`) although the title does not say it is software.
- The title announces one kind of content (for example video) and no file is of that kind.
- A file or the torrent name hints at a password-protected archive.

A candidate is **ready** when it has metadata, passed the check, and has at least one confirmed seed. See the ranking in the [README](../README.md#candidate-states).

### The connection budget

Probes and downloads share one budget of simultaneous connections. In adaptive mode the limit follows the failure rate of the last 10 seconds (at least 30 samples): it shrinks above 92% failures and grows below 70% while the budget is in use, always within `connectionsMin` and `connectionsMax`. Since most peers in the wild are dead, high failure rates are normal, and the thresholds reflect that.

## Download engine

`DownloadEngine` and `Download` share the peer-wire code with the probe engine. A download:

- requests small blocks (`downloadBlockSize`) with several requests outstanding per peer;
- picks pieces with `PiecePicker`: a few random pieces first, then rarest first, then endgame mode for the last pieces;
- verifies every piece against its hash. Peers that send bad data too often are banned;
- writes straight into the target files through `PieceStorage` and `FileMap`;
- uploads to the peers it is connected to, because peers favour clients that give back (this works without inbound connections);
- applies global and per-download rate limits;
- saves verified-piece progress every `downloadPersistSec` seconds, and re-verifies on resume.

### Racing

`RaceManager` keeps two downloads running per active group, as long as enough ready candidates exist.

- The faster one has priority. The other is throttled to `raceThrottleSharePct` percent of the faster of the global rate and the winner's measured speed (at least 16 KiB/s).
- Priority is re-ranked every `raceReRankSec` seconds by measured throughput.
- A download with no data for `stallTimeoutSec` seconds, or one that fails, is retired and replaced by the best remaining candidate. The candidate becomes `FAILED`.
- When one verifies, the other is cancelled and its partial data deleted. The group becomes `COMPLETE`.
- Promoting a candidate gives it a slot and the priority immediately, and pins that priority until it is unpromoted, finishes or fails. See the [README](../README.md#promoting-a-candidate).

Data is written into `{downloadDir}/{name}` and, when two racing copies would share a name, into `{downloadDir}/{hash}`, so racing copies never touch the same files. On completion the group is removed from the list, its files are moved to the completed folder (copied and then deleted when the folders are on different file systems, such as Docker volumes), and a record goes to the Finished list. If the move fails, the files stay in the download folder and the Finished tab shows their path.

## Storage

SQLite runs in WAL mode, so reads never block writes.

- A single dedicated **writer thread** owns the only write connection. Everything else submits writes to a queue, and the writer commits them in batches.
- Reads use a small pool of read-only connections.
- Because the JDBC driver uses native calls, all database access stays off virtual threads.

Tables: `content_groups`, `candidates`, `state_changes` (the history), `tracker_health`, `indexer_stats`, `settings`, `download_progress`, `finished_downloads`, `yt_downloads`.

Only what is needed to resume is persisted. Peer lists, probe attempts, live connections, speeds and `READY` state stay in memory and are rebuilt after a restart.

## Concurrency

All network work (searches, probes, tracker requests, the HTTP server) runs on virtual threads, so thousands of mostly idle connections are cheap. Database access and native calls use platform threads. `GroupManager` serialises state changes with one lock, and the race manager's lock is always taken before it, with no calls back into either while holding the other.

## Live events

State changes are published on the `EventBus` and streamed to browsers over SSE (`/api/events`). Each subscriber has a bounded queue (1000 events). A slow subscriber loses events and never blocks the server, and the UI refreshes from the REST API when it reconnects.

## Embedded Jackett

When no external Jackett is configured, `JackettManager` downloads the portable release for the current OS into `./.localJackett/bin`, writes `./.localJackett/data/ServerConfig.json` with a random API key, `AllowExternal: false` and the chosen port, starts the process with `--NoUpdates --NoRestart`, waits up to 90 seconds for it, adds public indexers, and stops it on shutdown. Nothing outside `.localJackett` is touched.

## Yt-dlp

`YtDlp` finds a yt-dlp binary (`YTDLP_PATH`, a copy in the data folder, or the one on the PATH) and can install the latest standalone build. `Ffmpeg` does the same for ffmpeg, which yt-dlp needs to merge video and audio. `YtDlpDownloads` runs at most two downloads at a time, parses progress, saves the list in the database, and kills leftover yt-dlp processes at startup and cancelled ones with their children.

## Design notes

- **Outbound only.** There is no listening socket for peers (the UDP socket of uTP only sends SYNs and receives the answers). Discovery is by polling trackers and the DHT.
- **Scrape counts are advisory.** They decide what to probe first and never the final choice, because they include peers an outbound-only client can never reach.
- **No trust in the sources.** Sizes, categories and seeders from indexers are re-checked against the real metadata.
