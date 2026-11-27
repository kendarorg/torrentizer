# REST API

The web UI uses this API, and you can use it for scripts. Everything under `/api/` except `/api/health` and `/api/auth/*` needs the login (see below). All bodies are JSON (`Content-Type: application/json`) and all responses are JSON, except the event stream.

Errors are returned as `{"error": "message"}` with these status codes:

| Status | Meaning |
|---|---|
| 400 | Invalid input (`IllegalArgumentException`), for example a bad setting value |
| 401 | Not logged in. The body is `{"error":"login required","setup":true}` when no account exists yet |
| 404 | Unknown path, group or candidate |
| 405 | Wrong HTTP method (the message says `use POST`) |
| 409 | Conflict with the current state |
| 429 | Too many failed logins; see the `Retry-After` header |
| 500 | Unexpected error |

Static files (the UI) are served from `/`. Everything under `/api/` is the API.

## Login

The session is the `torrentizer_session` cookie (HttpOnly, SameSite=Strict, 30 days). For scripts, keep it with a cookie jar:

```sh
curl -c jar -H 'Content-Type: application/json' -d '{"username":"me","password":"..."}' http://localhost:8080/api/auth/login
curl -b jar http://localhost:8080/api/groups
```

| Method | Path | Body | Response |
|---|---|---|---|
| GET | `/api/auth/status` | | `{"enabled":true,"configured":bool,"authenticated":bool}` |
| POST | `/api/auth/setup` | `{"username","password"}` | Creates the account (only while none exists, else 409) and signs in. The password needs 8 or more characters. |
| POST | `/api/auth/login` | `{"username","password"}` | `{"authenticated":true}` and the cookie; 401 for wrong credentials, 429 after 5 failures |
| POST | `/api/auth/logout` | `{}` | Clears the cookie |

To remove the account, run the application with `--reset-password`.

## Health

| Method | Path | Response |
|---|---|---|
| GET | `/api/health` | `{"status":"ok"}` |
| POST | `/api/shutdown` | `{"status":"shutting down"}`; the process exits shortly after |

## Search

### `POST /api/search`

```json
{
  "query": "ubuntu \"22.04\" desktop",
  "fileTypes": ["software"],
  "minSize": { "value": 1, "unit": "GB" },
  "maxSize": { "value": 6, "unit": "GB" }
}
```

`fileTypes`, `minSize` and `maxSize` are optional. `unit` is `MB` or `GB`. An empty `value` means no bound.

Response:

```json
{
  "results": [ { "name": "...", "infoHash": "...", "magnet": "magnet:?...", "torrentUrl": null,
                 "seeders": 12, "leechers": 3, "sizeBytes": 4294967296, "source": "Jackett:1337x, PirateBay",
                 "kind": "software", "trackers": ["udp://..."], "category": "PC/ISO" } ],
  "indexers": [ { "name": "PirateBay", "ok": true, "ms": 412, "count": 25, "error": null } ],
  "filtered": { "quoted": 4, "fileType": 10, "size": 2 },
  "warnings": [],
  "total": 41
}
```

`total` is the number of merged results before filtering, and `filtered` is how many each filter removed. Results are sorted by reported seeders, which are claims by the source and are not verified. Results with the same infohash are merged.

### Other search endpoints

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/filetypes` | File type groups: `[{id, label, extensions}]` |
| GET | `/api/indexers` | Statistics for each source (requests, failures, average time, last error) |
| GET | `/api/indexers/blacklist` | Blacklisted indexer names, sorted: `["name", ...]` |
| POST | `/api/indexers/blacklist` | Body `{"name": "..."}`. Never search this indexer (case-insensitive). Returns the list. |
| DELETE | `/api/indexers/blacklist` | Body `{"name": "..."}`. Search it again. Returns the list. |
| POST | `/api/indexers/reload` | Re-read the Jackett indexer list. `{"message": "..."}` |

## Groups

A group is a set of candidate hashes for the same content.

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/groups` | List groups |
| POST | `/api/groups` | Create a group (201). Returns the group detail plus `skipped`. |
| GET | `/api/groups/{id}` | Group detail: candidates, peers, trackers, history |
| POST | `/api/groups/{id}/cancel` | Cancel. Body `{"deleteData": false}` |
| POST | `/api/groups/{id}/recheck` | Watch failed, expired, rejected and dropped candidates again, and restart checks of watched ones |
| POST | `/api/groups/{id}/remove` | Remove a complete group, moving its files to the completed folder. Returns the group list. |
| POST | `/api/groups/{id}/candidates` | Add candidates. Body `{"results": [...]}`. Returns the detail plus `skipped`. |
| POST | `/api/groups/{id}/candidates/{hash}/drop` | Drop one candidate |
| POST | `/api/groups/{id}/candidates/{hash}/promote` | Mark a candidate as your pick: it ranks first and, if it is ready, takes a download slot and the priority at once (see [Promoting a candidate](../README.md#promoting-a-candidate)) |
| POST | `/api/groups/{id}/candidates/{hash}/unpromote` | Take the pick off a candidate. It is ranked by the evidence again, and a running download of it is kept but loses its guaranteed priority. A no-op if it was not promoted. |
| POST | `/api/groups/{id}/update` | Start a background update: scrape the known trackers, then search the exact names of downloaded items and add new hashes. Returns 202 and the detail; `updating` is true while it runs. |
| POST | `/api/groups/update` | Update several groups (as the per-group update above, in the background). Body `{"ids": [...]}`. Groups that cannot take it (not active, already updating, unknown) are skipped. Returns `{done, failed, groups}`, where `failed` maps an id to the reason. |
| POST | `/api/groups/recheck` | Recheck several groups. Same body and result as the bulk update. |
| POST | `/api/groups/delete` | Delete several groups. Body `{"ids": [...], "deleteData": false}`. Returns `{failed, groups}`. |

Create body:

```json
{
  "name": "Ubuntu 22.04 desktop",
  "query": "ubuntu \"22.04\" desktop",
  "fileTypes": ["software"],
  "minSize": { "value": 1, "unit": "GB" },
  "maxSize": null,
  "renameFile": true,
  "results": [ { "name": "...", "infoHash": "...", "magnet": "magnet:?...", "trackers": ["udp://..."],
                 "sizeBytes": 4294967296, "source": "Jackett", "category": "PC" } ]
}
```

`results` takes the objects returned by `/api/search`. Hashes that are invalid, repeated, or already being watched by another group are not added and are listed in `skipped`. A hash is watched for one group at a time. With `renameFile` the finished file or folder is renamed to `name`.

Group states: `ACTIVE`, `NO_WORKING_SOURCE`, `COMPLETE`, `CANCELLED`. Candidate states are described in the [README](../README.md#candidate-states).

## Downloads

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/downloads` | Torrent downloads, running or recent: progress, speed, peers, priority |
| POST | `/api/downloads/{hash}/cancel` | Body `{"deleteData": false}`. The candidate is dropped and the next best takes its slot. |
| POST | `/api/downloads/delete` | Body `{"hashes": [...], "deleteData": false}`. Returns `{failed, downloads}`. |
| GET | `/api/finished` | Completed downloads, newest first: hash, name, size, path, completion time |
| POST | `/api/finished/delete` | Body `{"hashes": [...], "deleteData": false}`. Removes entries, and with `deleteData` also their files. |
| POST | `/api/finished/rename` | Body `{"hash": "...", "name": "new name"}`. Renames on disk and in the list. |

## Trackers and connections

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/trackers` | Health of every tracker and of the DHT (`dht`): state, failures, next attempt, last error |
| POST | `/api/trackers/enable` | Body `{"url": "..."}`. Re-enable a disabled tracker (or `dht`). |
| POST | `/api/trackers/recheck` | Reset all trackers and make every hash due now. `{rechecked, trackers}` |
| POST | `/api/trackers/clear` | Forget trackers no watched hash lists. `{cleared, trackers}` |
| GET | `/api/connections` | The shared connection budget: in use, current limit, adaptive bounds, failure rate |

## Settings

`GET /api/settings` returns every setting as a string map. `POST` (or `PUT`) takes the keys to change:

```sh
curl -X POST localhost:8080/api/settings -H 'Content-Type: application/json' \
     -d '{"downloadMaxRateKb": "2048", "dhtEnabled": "true"}'
```

The change is validated, applied immediately, saved, and the full settings are returned. An unknown key or an invalid combination gives a 400 and changes nothing. The keys are listed in [configuration.md](configuration.md).

## Cleanup

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/cleanup` | Leftover partial data nothing uses: `{items: [{path, kind, sizeBytes}], videoBusy, totalBytes}`. `kind` is `torrent` or `video`. Video temp files are not listed while a video download is active. |
| POST | `/api/cleanup/delete` | Body `{"paths": [...]}`. Only paths the scan reports can be deleted. Returns a fresh scan plus `failed`. |

## Direct links

| Method | Path | Meaning |
|---|---|---|
| POST | `/api/direct` | Body `{"url", "name", "torrent", "groupId"}`. A magnet link, `.torrent` URL or base64 `torrent` file becomes a new group (201, `{kind: "torrent", group}`), or a candidate of `groupId` when given. Any other http(s) or ftp link is downloaded as a plain file (`{kind: "file", download}`), retried and resumed automatically if the transfer fails. `name` is optional and replaces the group or file name. |

## Database

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/db/export` | All data as a JSON attachment (the login is not included) |
| POST | `/api/db/import` | Body `{"confirm": "import", "data": {...}}`. Replaces all data, then the application exits. |

## Video (yt-dlp)

Returns 500 with an error if yt-dlp is not configured.

| Method | Path | Meaning |
|---|---|---|
| GET | `/api/ytdlp` | Status: installed, version, installing |
| POST | `/api/ytdlp/install` | Install or update the latest portable yt-dlp and ffmpeg |
| POST | `/api/ytdlp/search` | Body `{"query": "...", "limit": 20, "minDurationSec": 0}`. A plain term searches YouTube. An http(s) URL is expanded (playlists and channels give several entries). |
| POST | `/api/ytdlp/formats` | Body `{"url": "..."}`. Available formats, best first. |
| GET | `/api/ytdlp/downloads` | `{downloads, dir}` |
| POST | `/api/ytdlp/downloads` | Body `{"url", "title", "format", "name"}` (all but `url` optional). `format` is a yt-dlp format selector, `name` replaces the file name. Returns 201 and the new download. |
| POST | `/api/ytdlp/downloads/{id}/cancel` | Cancel a download. A plain file keeps its partial data |
| POST | `/api/ytdlp/downloads/{id}/retry` | Restart a failed or cancelled download (404 for an unknown id, 409 when it is not failed or cancelled or is still stopping). A plain http(s)/ftp file continues from the data already downloaded when the server supports it. Returns the download. |
| POST | `/api/ytdlp/downloads/{id}/rename` | Body `{"name": "..."}` |
| POST | `/api/ytdlp/downloads/delete` | Body `{"ids": [...], "deleteData": false}` |
| POST | `/api/ytdlp/downloads/clear` | Remove finished, failed and cancelled entries from the list (files stay) |

## Event stream

`GET /api/events` is a [server-sent events](https://developer.mozilla.org/docs/Web/API/Server-sent_events) stream. Each message looks like:

```
event: group
data: {"id":"...","state":"ACTIVE", ...}
```

A comment line `: ping` is sent every 15 seconds as a heartbeat. A slow client loses events and never blocks the server, so after a reconnect refresh state with the GET endpoints.

| Event | Sent when |
|---|---|
| `group` | A group is created, changes state, or is updated |
| `download` | A torrent download changes (progress, state, priority) |
| `candidate` | A candidate changes state, or its probe counts change |
| `tracker` | A tracker's health changes |
| `connections` | The connection budget changes |
| `settings` | Settings were changed |
| `ytdlp` | A video download changes |

```js
const es = new EventSource('/api/events');
es.addEventListener('group', e => console.log(JSON.parse(e.data)));
```
