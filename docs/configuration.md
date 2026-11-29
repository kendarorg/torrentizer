# Configuration

Torrentizer reads its settings from four layers. The later ones win.

1. **Built-in defaults.**
2. **`config.json`** (optional) at `{DATA_DIR}/config.json`, or the path in `CONFIG_FILE`.
3. **Environment variables.** They win over `config.json`.
4. **The Settings tab / `POST /api/settings`.** Values changed there are saved in the database and are used from then on, whatever the environment says. They apply immediately, with no restart.

Environment variables and `config.json` provide the *defaults* of a fresh installation. Once a value is saved from the UI, that stored value is used.

## Server and folders

| Environment variable | `config.json` key | Default | Meaning |
|---|---|---|---|
| `PORT` | `port` | `8080` | HTTP port |
| `DATA_DIR` | | `data` | SQLite database (`torrentizer.db`), DHT state (`dht/`), portable yt-dlp and ffmpeg |
| `CONFIG_FILE` | | `{DATA_DIR}/config.json` | Path of the JSON config file |
| `DOWNLOAD_DIR` | `downloadDir` | `downloads` | Work-in-progress data. Video temp files use `{DOWNLOAD_DIR}/yt-dlp`. |
| `COMPLETED_DIR` | `completedDir` | `completed` | Finished downloads are moved here |
| `DISABLED_ENGINES` | `disabled` (list) | | Comma-separated built-in source names to turn off |
| `YTDLP_PATH` | | | Use this yt-dlp binary instead of the bundled or installed one |

Relative paths are relative to the working directory. In Docker the container paths are `/data`, `/downloads` and `/completed`.

## Jackett

| Environment variable | `config.json` key | Default | Meaning |
|---|---|---|---|
| `JACKETT_API_KEY` | `jackettApiKey` | | API key of an external Jackett |
| `JACKETT_CONFIG_DIR` | `jackettConfigDir` | | Folder holding Jackett's `ServerConfig.json`. The API key is read from it. |
| `JACKETT_URL` | `jackettUrl` | `http://localhost:9117` | Address of the external Jackett |
| `JACKETT_EMBEDDED` | `jackettEmbedded` | `true` | `false` disables the portable Jackett |
| `JACKETT_PORT` | `jackettPort` | `9117` | Port of the portable Jackett |

Torrentizer picks one of three modes:

- **External Jackett.** `JACKETT_API_KEY` or `JACKETT_CONFIG_DIR` is set. It connects to `JACKETT_URL`. With a config dir it waits up to two minutes for the key to appear, then falls back to the default key `1234567890A`.
- **Portable Jackett.** Neither is set and `JACKETT_EMBEDDED` is not `false`. The first start downloads Jackett into `./.localJackett` (`bin/` for the program, `data/` for its configuration), generates a random API key, binds to `127.0.0.1` only, and stops it when Torrentizer exits.
- **No Jackett.** Only the built-in sources are used.

> `JACKETT_URL` alone does not switch to an external Jackett. Also set `JACKETT_API_KEY` or `JACKETT_CONFIG_DIR`.

On connecting, Torrentizer adds the public indexers it knows are missing. The indexer list is fetched fresh before every search, so changes made in Jackett apply to the next search. If the list cannot be fetched, the last known list is used and a warning is shown. *Settings → Indexers → Reload* forces a refresh.

In Docker Compose the `jackett-init` container writes `JACKETT_API_KEY` (default `1234567890A`) into Jackett's configuration so both sides agree. Set a different key in `.env` if the stack is reachable by others.

## Built-in sources

Nine sources run in addition to Jackett. Names are used for `DISABLED_ENGINES` and for the `urls` map in `config.json`.

| Name | Default base URL |
|---|---|
| `PirateBay` | `https://apibay.org` |
| `PirateBayWeb` | `https://thepiratebay.org` |
| `SolidTorrents` | `https://solidtorrents.to` |
| `TorrentsCsv` | `https://torrents-csv.com` |
| `LimeTorrents` | `https://www.limetorrents.lol` |
| `TorLock` | `https://www.torlock.com` |
| `TorrentProject` | `https://torrentproject.com.se` |
| `TheRarBg` | `https://therarbg.com` |
| `EZTV` | `https://eztvx.to` |

Mirrors change often. Override a URL in `config.json`:

```json
{
  "urls": { "PirateBayWeb": "https://mirror.example", "EZTV": "https://eztv.example" },
  "disabled": ["TorLock"],
  "port": 8080
}
```

## Tunable settings

Every setting below can be changed in the Settings tab or with the API, and is validated on save (an inconsistent combination is rejected with HTTP 400). The environment variable column shows the variable that sets the default, where one exists. The same key works in `config.json` for settings marked with a variable.

### Connection limits

| Key | Environment | Default | Meaning |
|---|---|---|---|
| `probeGlobalConnections` | `PROBE_GLOBAL_CONNECTIONS` | `200` | Simultaneous peer connections shared by probes and downloads (the starting value in adaptive mode) |
| `probeHashConnections` | `PROBE_HASH_CONNECTIONS` | `8` | Probe connections per hash, so popular hashes do not starve others. Cannot exceed the global limit. |
| `probeConnectTimeoutMs` | `PROBE_CONNECT_TIMEOUT_MS` | `4000` | TCP connect timeout. Short on purpose: most probed peers are dead. |
| `probeSessionTimeoutSec` | | `25` | Whole-probe time limit |
| `probeBackoffBaseSec` | | `60` | First wait before retrying a failed peer |
| `probeBackoffMaxSec` | | `21600` | Longest wait between retries of a peer |
| `probeMaxAttempts` | | `5` | Attempts per peer before it is given up on |
| `probeSeedTarget` | | `3` | Confirmed seeds after which a hash needs no further probing |
| `connectionsAdaptive` | `CONNECTIONS_ADAPTIVE` | `true` | Adjust the limit to the observed failure rate |
| `connectionsMin` | `CONNECTIONS_MIN` | `50` | Lower bound of the adaptive limit |
| `connectionsMax` | `CONNECTIONS_MAX` | `1000` | Upper bound of the adaptive limit |

The adaptive limit shrinks when nearly every attempt fails (above 92% failures, meaning the router or VPN is saturated), and grows when most attempts work (below 70%) and the budget is in use. Dead peers make high failure rates normal, so the thresholds are high. The real ceiling is your router or VPN, not the machine, so the defaults are conservative.

### Polling

| Key | Environment | Default | Meaning |
|---|---|---|---|
| `pollActiveSec` | `POLL_INTERVAL_SEC` | `300` | Interval for hashes that showed peers recently |
| `pollIdleSec` | `POLL_IDLE_SEC` | `600` | Interval for hashes with no peers |
| `pollSilentSec` | `POLL_SILENT_SEC` | `900` | Interval for hashes silent for `silentAfterHours` |
| `silentAfterHours` | | `2` | Time without a peer after which a hash is "silent" |
| `autoCheckMinutes` | | `45` | Every this many minutes, groups with no working source (not working, or active with no ready candidate) are rechecked and updated. `0` turns it off |
| `startSpreadSec` | | `30` | Random spread of start times, so polls never fire in bursts |
| `watchMinHours` | `WATCH_MIN_HOURS` | `6` | Shortest watch window |
| `watchMaxHours` | `WATCH_MAX_HOURS` | `12` | Longest watch window. Each hash gets a random value in between. |
| `trackerMaxFailures` | | `8` | Consecutive failures before a tracker is disabled |
| `backoffBaseSec` | | `60` | First tracker backoff |
| `backoffMaxSec` | | `21600` | Longest tracker backoff |
| `trackerIntervalCapSec` | | `900` | Upper limit applied to the interval a tracker asks for |
| `requestTimeoutSec` | | `10` | Tracker request timeout |

Trackers and the DHT keep peer lists for around half an hour, so polling every five to fifteen minutes catches peers that announced while Torrentizer was not listening.

### DHT

| Key | Environment | Default | Meaning |
|---|---|---|---|
| `dhtEnabled` | `DHT_ENABLED` | `true` | Use the DHT as an additional tracker |
| `dhtRatePerMin` | `DHT_RATE_PER_MIN` | `6` | Lookups started per minute (1 to 600) |
| `dhtMinPeers` | `DHT_MIN_PEERS` | `10` | A hash is looked up when all its trackers are dead or it has fewer known peers than this |
| `dhtLookupTimeoutSec` | | `30` | Time limit of one lookup |

### uTP

| Key | Environment | Default | Meaning |
|---|---|---|---|
| | `UTP_ENABLED` | `true` | Dial peers over uTP (BEP 29) as well as TCP, and use hole punching (BEP 55). Read once at start. |
| | `UTP_PORT` | `0` | Local UDP port for uTP (0 = any). No port needs to be opened: traffic is outbound, and the answers come back through the same mapping. |

### Transfer

Rates are in KiB/s, and `0` means unlimited.

| Key | Environment | Default | Meaning |
|---|---|---|---|
| `downloadDir` | `DOWNLOAD_DIR` | `downloads` | Work-in-progress folder |
| `completedDir` | `COMPLETED_DIR` | `completed` | Finished files |
| `downloadMaxRateKb` | `DOWNLOAD_MAX_RATE_KB` | `0` | Global download rate |
| `uploadMaxRateKb` | `UPLOAD_MAX_RATE_KB` | `0` | Global upload rate |
| `perDownloadMaxRateKb` | `DOWNLOAD_PER_RATE_KB` | `0` | Cap for the priority download of a race |
| `downloadMaxPeers` | `DOWNLOAD_MAX_PEERS` | `30` | Peers per download |
| `downloadPeerRequests` | `DOWNLOAD_PEER_REQUESTS` | `8` | Outstanding block requests per peer |
| `downloadBlockSize` | `DOWNLOAD_BLOCK_SIZE` | `16384` | Request block size in bytes (1024 to 32768) |
| `uploadSlots` | | `4` | Peers uploaded to at once |
| `downloadBanThreshold` | | `3` | Bad pieces after which a peer is banned |
| `downloadPersistSec` | | `10` | How often verified-piece progress is saved |

### Racing

| Key | Environment | Default | Meaning |
|---|---|---|---|
| `raceThrottleSharePct` | `RACE_THROTTLE_SHARE_PCT` | `10` | The slower download gets this percentage of the faster of the global rate and the winner's measured speed, and at least 16 KiB/s |
| `raceReRankSec` | `RACE_RERANK_SEC` | `180` | How often priority is re-ranked by measured throughput |
| `stallTimeoutSec` | `STALL_TIMEOUT_SEC` | `120` | A download with no data for this long is replaced |

## Folders and files on disk

| Path | Content |
|---|---|
| `{DATA_DIR}/torrentizer.db` | SQLite database (WAL mode): groups, candidates and state changes, tracker health, indexer statistics, download progress, finished downloads, settings, video downloads |
| `{DATA_DIR}/dht/` | DHT routing state |
| `{DATA_DIR}` | Portable yt-dlp and ffmpeg when installed |
| `{DOWNLOAD_DIR}` | Torrent data being downloaded. A torrent goes into a folder named after it. On a name clash it goes in `{DOWNLOAD_DIR}/{hash}`. |
| `{COMPLETED_DIR}` | Finished downloads |
| `./.localJackett` | Portable Jackett (local mode only) |

Only what is needed to resume after a restart is saved. Live peer lists, probe attempts and speeds stay in memory, and `READY` is re-proven after a restart.
