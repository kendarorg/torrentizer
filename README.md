# Torrentizer

A self-hosted, all-Java tool that finds torrents **that actually have reachable seeders** and downloads them.

<img src="docs/screenshots/02-search.png" alt="Torrent search" width="400">

Peer counts in search results are often wrong: they are stale, copied between sites, or include peers that nobody can reach. Torrentizer searches many sources, then verifies each candidate itself by polling trackers and the DHT and connecting to the peers. It downloads from the best verified source with a built-in BitTorrent engine. No external torrent client is used.

It is built for an **outbound-only network**: no open ports and no inbound connections. Everything is discovered by polling. It is controlled from a browser behind a username and password that you choose on first start. There is no TLS, so run it on a trusted network or behind a reverse proxy.

> Torrentizer is a general-purpose BitTorrent tool. You are responsible for what you download and for complying with the laws that apply to you.

## What makes it special

- **It checks the swarm itself.** Search results and tracker counts are not trusted. Torrentizer finds peers through trackers, the DHT and peer exchange, connects to them, reads their bitfields, and counts only confirmed seeds.
- **It judges the real content.** The torrent's own file list is checked against your size and file type filters, and for executables in non-software torrents and password-protected archive hints, before anything is downloaded.
- **It works on what you want, not on one torrent.** A group watches several results for the same content, so one dead torrent never ends the job.
- **It races and fails over.** Two sources download at once, the faster gets priority, the first to finish wins, and a stalled one is replaced by the next best source.
- **It is one self-contained program.** Search, verification, the BitTorrent engine, the web UI and optional Jackett and yt-dlp management run in a single Java process with SQLite. There is no torrent client to configure and no database server.
- **It needs no open ports.** It is designed for outbound-only networks.

Most related tools cover only one part: indexer proxies (Jackett, Prowlarr), library automation (Sonarr, Radarr), DHT crawlers (bitmagnet), streaming (Stremio add-ons, TorrServer) or plain clients (qBittorrent, Transmission). See the **[comparison with similar software](comparison.md)** for a feature matrix and for where other tools are the better choice.

## Features

- **Search** across [Jackett](https://github.com/Jackett/Jackett) indexers plus nine built-in sources, in parallel, with a per-source timeout. Results are merged by infohash. There are no tracker checks at search time, so searches return as soon as the sources answer.
- **Filters** applied by Torrentizer itself, so they behave the same on every source: `"quoted phrases"`, file type groups, and a size range.
- **Groups.** You select several results for the same content. The group keeps watching all of them and produces one finished download.
- **Verification.** Peers are dialed over TCP and uTP, whichever answers first. Batched tracker scrape and announce, DHT lookups and peer exchange find peers. Each peer is probed with an outbound BitTorrent handshake, metadata is fetched, and the bitfield is read. Only confirmed seeds count.
- **Content check.** The real file list is checked against sane sizes, your file type and size filters, executables in non-software torrents, and password-protected archive hints.
- **Download engine.** Rarest-first picking, endgame mode, piece hash verification, peer banning, uploading to connected peers, rate limits, and resume after restart.
- **Racing.** Each group keeps two downloads running. The faster one gets priority, the other is throttled. The first to finish wins and the loser is deleted. A stalled download is replaced by the next best source.
- **Video downloads** with yt-dlp and ffmpeg (search, format choice, playlists), managed from the same UI.
- **Direct download.** Paste magnet links, `.torrent` URLs, plain http(s)/ftp file links or video pages, or drop `.torrent` files. Torrents become groups (or one shared group), files and videos go to Downloads.
- **Group update.** One click re-scrapes the group's trackers and searches the exact names of its downloaded items for new hashes, in the background.
- **Data export and import** of all groups, settings and history as one JSON file.
- **Web UI.** Vue 3 with no build step, live updates through server-sent events, and a REST API. Protected by a login.
- **Zero-setup Jackett.** With no Jackett configured, a portable Jackett is downloaded and run locally. In Docker Compose it uses a dedicated Jackett container.

## Quick start

### Docker Compose (recommended)

```sh
git clone <this repository>
cd torrentizer
cp .env.example .env     # optional: edit paths, ports, tuning
docker compose up -d --build
```

Open <http://localhost:8080> and choose your username and password (see [Login](#login)).

Compose starts two services, plus a one-shot init container that writes the Jackett API key:

| Service | Role |
|---|---|
| `jackett` | Indexer proxy. Publishes no ports and is reachable only from Torrentizer. |
| `torrentizer` | The application and web UI on port 8080. |

Host folders are mounted into the containers. Set them in `.env`, preferably as absolute paths:

| Variable | Default | Content |
|---|---|---|
| `DATA_HOST_DIR` | `./data` | SQLite database, DHT state, portable yt-dlp and ffmpeg |
| `DOWNLOAD_HOST_DIR` | `./downloads` | Work-in-progress data |
| `COMPLETED_HOST_DIR` | `./completed` | Finished downloads |
| `JACKETT_CONFIG_HOST_DIR` | `./jackett-config` | Jackett configuration (holds the API key) |
| `TORRENTIZER_HOST_PORT` | `8080` | Port published on the host |

**Portainer:** deploy as a *Git repository* stack, because the image is built from this repo. Enter the variables above in the stack's environment panel.

**VPN:** to route all traffic through a VPN container, uncomment `network_mode: "service:vpn"` in `docker-compose.yml`, remove `ports` from `torrentizer`, and publish 8080 on the VPN service. Jackett must then be reachable from the VPN network, for example `JACKETT_URL=http://host.docker.internal:9117`.

### Run locally

Requirements: JDK 21 and Maven.

```sh
./run.sh --serve        # Linux, macOS, Git Bash
.\run.ps1 --serve       # Windows PowerShell
```

The scripts find a JDK 21+ (`JAVA_HOME` or `~/.jdks`), build `target/torrentizer-1.0.jar` if it is missing, and start it. To do it by hand:

```sh
mvn -DskipTests package
java -jar target/torrentizer-1.0.jar --serve
```

Open <http://localhost:8080> and choose your username and password (see [Login](#login)). With no Jackett settings, the first start downloads a portable Jackett into `./.localJackett` and starts it on `127.0.0.1:9117`. Nothing outside that folder is installed. It runs on Windows, Linux and macOS.

By default state lives in `./data`, work in progress in `./downloads` and finished files in `./completed`, all relative to the working directory.

## Login

The first time you open the web UI it asks you to choose a username and password (at least 8 characters). Do this right after the first start: until an account exists, anybody who can reach the port can create it. After that every page and API call needs the login, and the session lasts 30 days in that browser. Use *Log out* in the top bar to end it.

The password is stored only as a salted PBKDF2 hash in the database in the data folder.

<img src="docs/screenshots/01-login.png" alt="Sign-in page" width="250">

**Forgot the password?** Run the application once with `--reset-password`. It removes the stored login and exits. The next visit to the web UI asks for a new username and password, and all existing sessions stop working. It works while the application is running.

```sh
./run.sh --reset-password                                    # Linux, macOS, Git Bash
.\run.ps1 --reset-password                                   # Windows PowerShell
docker compose run --rm --no-deps torrentizer --reset-password   # Docker Compose
```

With Docker you can also run `docker exec <container> java -jar /app/torrentizer.jar --reset-password`, which is the way to do it from the Portainer console. Wrong passwords are throttled: five failures lock that address out for a minute.

## Using it

1. **Search.** Type a query. Quote the parts that must appear in the title: `ubuntu "22.04" desktop`. Optionally tick file type groups and set a minimum or maximum size. The result list shows which sources answered, how fast, and how many results each filter removed.
2. **Create a group.** Select the results that are the same content, give the group a name, and create it. Tick *rename file* to rename the finished download to the group name.
3. **Watch it.** The *Groups* tab lists groups. Open one to see every candidate: its state, confirmed seeds against reachable peers, the tracker's claimed counts, and its history. You can drop a candidate, promote (or unpromote) your favourite, or recheck everything.
4. **Download.** You do nothing. As soon as candidates become *ready* the group starts up to two downloads. Progress, speed and priority are on the *Downloads* tab.
5. **Finish.** When a download verifies, the other is cancelled and deleted, the group is completed and removed from the list, and the files are moved to the completed folder. The *Finished* tab keeps a record and lets you rename or delete entries.

<img src="docs/screenshots/03-groups.png" alt="Groups tab" width="400">

<img src="docs/screenshots/06-downloads.png" alt="Downloads tab" width="400">

<img src="docs/screenshots/07-finished.png" alt="Finished tab" width="400">

If every candidate expires with no peers, the group becomes **No working source**. Repeat the search later, or use *Recheck all* (on the Groups list, *Recheck on selected* does it for several groups at once).

### Query handling

Every source is queried with all terms, quotes stripped, to get the widest result set. Then:

1. **Quoted phrases**: a result is kept only if its title contains every quoted phrase, ignoring case. Unquoted terms are left to the sources.
2. **File types** (multi-select): videos, audio, archives, images, documents, software and ebooks. A result matches when its indexer category or an extension in its title matches.
3. **Size range**: minimum and maximum, each in MB or GB. Results whose size is unknown are kept.

The group remembers the same filters and enforces them again against the real file list and total size once metadata arrives, because indexer data is often wrong.

### Promoting a candidate

Normally you never choose a source: Torrentizer ranks the candidates and downloads the best verified ones. **Promote** (a button on each candidate in the group detail) is the manual override: "use this one first, whatever the ranking says". It is useful when you know a release is the better one, for example a specific encode, language or uploader, even though another candidate has more seeds.

What it does:

- The candidate gets a *promoted* badge and moves to the top of the group's ranking, above candidates with more confirmed seeds. Only candidates that are still live (`WATCHING`, `ALIVE` or `READY`) can be promoted, and a group can have several promoted ones.
- If the candidate is already `READY`, it starts downloading **immediately** with priority. If both race slots are busy, it replaces the slower racer. That racer is benched and its partial data is kept.
- If it is not ready yet, nothing starts. As soon as it becomes ready, the ranking starts it first.
- It is not a guarantee. The candidate still has to pass verification, and it can still stall or fail and be replaced like any other. The race rules are unchanged: the first download to finish wins.
- A promotion is saved and survives restarts.
- **Unpromote** (the same button, once a candidate is promoted) takes the pick off. The candidate is ranked by the evidence again. If it is downloading, that download keeps running and is not displaced, but it no longer has guaranteed priority: the race goes back to giving priority to the fastest download. Use *Drop* instead if you no longer want the candidate at all.

### Candidate states

| State | Meaning |
|---|---|
| `WATCHING` | Being polled, no peer seen yet |
| `ALIVE` | A tracker reported peers, or a peer was reached |
| `READY` | Metadata received, content check passed, at least one confirmed seed. Can be downloaded. |
| `REJECTED` | Failed the content check; the reason is shown |
| `EXPIRED` | The watch window ran out |
| `DROPPED` | Removed by you |
| `FAILED` | Its download stalled or failed and was replaced |
| `DOWNLOADED` | Its download completed and verified: it won the group |

```mermaid
stateDiagram-v2
    [*] --> WATCHING
    WATCHING --> ALIVE: peers seen
    ALIVE --> READY: metadata, content check, confirmed seed
    ALIVE --> REJECTED: content check failed
    READY --> DOWNLOADED: download verified
    READY --> FAILED: stalled or failed
    WATCHING --> EXPIRED: watch window ran out
    ALIVE --> EXPIRED: watch window ran out
    WATCHING --> DROPPED: removed by you
    ALIVE --> DROPPED: removed by you
    READY --> DROPPED: removed by you
```

Candidates are ranked by confirmed seeds, then reachable peers, then metadata speed. Tracker scrape counts only break ties, because they include peers an outbound-only client can never reach.

### Video tab

The *Video* tab uses yt-dlp: search YouTube, expand a URL (video, playlist or channel), pick a format, set a minimum length, and download. The tab only shows the yt-dlp and ffmpeg status, with a link to *Settings → yt-dlp*, where you install or reinstall the latest portable copy. The Docker image already ships both. Locally they are installed on demand into the data folder, and a reinstalled copy takes precedence. Set `YTDLP_PATH` to use a specific binary. Up to two video downloads run at a time, and their files go to the completed folder.

<img src="docs/screenshots/04-video.png" alt="Video search tab" width="400">

### Direct tab

Paste one link per line and/or drop `.torrent` files. Magnet links and `.torrent` URLs become torrent candidates, each in its own group unless *Group torrents* is checked. Plain http(s) and ftp links are downloaded as files, and video page links go to yt-dlp. *Plain http(s) links as* overrides the auto-detection. For each file or video you can set a file name (without extension). Files are fetched into a temporary `.part` file and moved to the completed folder when done. A failed or stalled transfer (no data for 60 seconds) is retried up to 5 times, each time continuing from the `.part` file (HTTP `Range` requests, FTP `REST`); if the server cannot resume, it starts over. A failed or cancelled download keeps its `.part` file, and *Restart* on the Downloads tab continues it.

<img src="docs/screenshots/05-direct.png" alt="Direct download tab" width="400">

### Updating a group

*Update group* on an active group runs in the background (the badge shows UPDATING): it scrapes the known trackers for the group's hashes, then searches the exact names of its downloaded items and adds new hashes found. On the Groups list, *Update group on selected* and *Recheck on selected* do the same for every ticked group (groups that are not active are skipped); one request starts them all in the background and the list refreshes as the groups report back.

### Settings tab

- **Database:** *Export data* downloads everything (groups, candidates, settings, tracker records, progress, finished downloads; not the login) as JSON. *Import data* replaces all current data and then stops the application; you must type `import` to confirm.

- **Settings:** connection limits, polling intervals, watch windows, DHT and transfer rates, plus the live connection budget. Changes apply immediately, are saved, and **override** environment defaults from then on.
- **Trackers:** health and backoff of every tracker and the DHT. You can re-enable, recheck all, or clear unused trackers.
- **Indexers:** response time and failure statistics for each source, a button to reload the Jackett indexer list, and a *Blacklist* button on each row.
- **Blacklist:** indexers that are never searched. Add one from the Indexers tab or by typing its name (not case sensitive); remove it here. The list is saved.
- **yt-dlp:** status of yt-dlp and ffmpeg, and *Install / Reinstall latest*. Update it when video searches start failing.
- **Cleanup:** finds leftover partial data (torrent folders and yt-dlp temp files) that nothing uses (partial files of failed downloads that can still be restarted are not listed), and deletes the ones you select.
- **Shutdown:** stops the application.

<img src="docs/screenshots/08-settings.png" alt="Settings" width="400">

<img src="docs/screenshots/12-ytdlp.png" alt="yt-dlp" width="400">

<img src="docs/screenshots/13-cleanup.png" alt="Cleanup" width="400">

The full [Trackers](docs/screenshots/09-trackers.png) and [Indexers](docs/screenshots/10-indexers.png) pages are also available as screenshots.

## Configuration

Configuration comes from environment variables, an optional `config.json` and the Settings tab. See **[docs/configuration.md](docs/configuration.md)** for every option.

The most important ones:

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | `8080` | HTTP port |
| `DATA_DIR` | `data` | Database and state folder |
| `DOWNLOAD_DIR` | `downloads` | Work-in-progress folder |
| `COMPLETED_DIR` | `completed` | Finished files |
| `JACKETT_API_KEY` | | Use an external Jackett with this key |
| `JACKETT_CONFIG_DIR` | | Read the key from a Jackett config folder |
| `JACKETT_URL` | `http://localhost:9117` | Address of the external Jackett |
| `JACKETT_EMBEDDED` | `true` | Set to `false` to never start the portable Jackett |

## Documentation

- [comparison.md](comparison.md): how Torrentizer compares with similar software
- [docs/configuration.md](docs/configuration.md): every setting, environment variable and config file key
- [docs/architecture.md](docs/architecture.md): how it works internally
- [docs/api.md](docs/api.md): REST API and event stream

## Development

```sh
mvn test                          # about 180 tests, no network needed
mvn -DskipTests package           # builds the runnable jar in target/
```

Tests cover the peer protocol with fake peers and seeders, the tracker clients, polling, the probe and download engines, racing, storage, the API and the search pipeline. The code is Java 21 and uses virtual threads for network work.

Main dependencies: [mldht](https://github.com/the8472/mldht) (DHT), SQLite JDBC, Jackson, jsoup, commons-compress. Vue 3 is bundled in the jar, so the UI works offline.

## Limitations

- Peer connections are outbound only: TCP, plus uTP (BEP 29) and hole punching (BEP 55). There is no inbound uTP and no BitTorrent v2 support yet. Hole punching needs a relay peer connected over uTP that supports `ut_holepunch`, and only works against peers that support uTP.
- One account only, and no TLS. Put it behind a reverse proxy with HTTPS if it must be reachable beyond a trusted network, because the password and session cookie travel in clear text otherwise.
- Outbound-only means peers that are behind NAT and need to connect to you cannot be reached.

## License

Torrentizer is released under the [MIT License](LICENSE).

---

<p align="center">Proudly made by <a href="https://www.github.com/kendarorg">kendar.org</a></p>
