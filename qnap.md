# Torrentizer on QNAP (QPKG + Docker) — Plan, first draft

## Goal
Ship Torrentizer as a QNAP QPKG that runs the upstream Docker image behind QTS, embeds the web UI in the QTS desktop (iframe), signs users in with their QTS session (SID), and lets administrators choose the download directories.

## Principles
- Keep Torrentizer upstream-first. The QPKG is a thin integration layer.
- Never trust a SID from the browser. Validate it against QTS, server to server.
- Mount all of `/share` (decided), so directory changes never need a container recreate. Because of that, the app is the security boundary: every path is authorized as the *actual NAS user*, by calling QTS with that user's own SID, never by the container's own rights.
- Multi-user with private data: a normal user sees only their own jobs, groups and downloads. Torrentizer itself gets a user manager (owner per job); it is disabled in QNAP mode, where users come from QTS.

## Architecture
```
QTS desktop (iframe) -> QTS HTTP proxy path (/torrentizer/)
  -> Docker container: Torrentizer (web UI, REST, SSE, engine, SQLite)
       /data       -> /share/<AppData>/Torrentizer   (db, config)
       /downloads  -> admin-selected share(s)
QPKG: install/remove, start/stop, config page (admin only), container recreate
```

## Reference: `C:\Data\Tmp\qnap\baseapp` (findings)
A Python 2.7 / bottle sample QPKG ("USBRun"). Reusable knowledge, not code:
- **`qpkg.cfg` keys:** `QPKG_NAME`, `QPKG_DISPLAY_NAME`, `QPKG_VER`, `QPKG_AUTHOR`, `QPKG_RC_NUM`, `QPKG_DESKTOP_APP="1"`, `QPKG_WEB_PORT=<port>`, `QPKG_USE_PROXY=1`, `QPKG_WEBUI="/<Name>/"`, `QTS_MINI_VERSION="4.1.0"`, `QTS_MAX_VERSION="6.0.0"`. `QPKG_USE_PROXY=1` plus `QPKG_WEBUI` gives the same-origin proxy path and desktop iframe.
- **Start script (`<Name>.sh`):** `CONF=/etc/config/qpkg.conf`; `QPKG_ROOT=$(/sbin/getcfg $QPKG_NAME Install_Path -f $CONF)`; start exits 1 unless `getcfg $QPKG_NAME Enable -u -d FALSE -f $CONF` is `TRUE`; `case start|stop|restart`; `app_log` for the QTS log. The sample also symlinks into `/home/Qhttpd/Web/<Name>` (not needed for the Docker approach).
- **NAS tooling:** `/sbin/getcfg SYSTEM "Web Access Port"` (values live in `/etc/config/uLinux.conf`), `/sbin/getsysinfo` (model, volumes, disks), `get_hwsn`, `qcli_users`, `qcli_admin`, `get_suid`, `user_status`, `http_link`.
- **Auth, two routes seen in the sample:**
  1. HTTP: `GET http://<nas>:<webport>/cgi-bin/authLogin.cgi?user=..&pwd=base64(..)` returns XML with `authPassed`, `authSid`, `isAdmin`. This is login by password only; SID-only validation is **not** demonstrated and must be tested.
  2. Native: `ctypes` on `/usr/lib/libuLinux_nasauth.so` (`auth_add_session`, `auth_get_session`, `auth_del_session`). Host-only: it is not available inside a container.
- The sample's controller guards a local endpoint by checking the caller is `127.0.0.1`. Same idea can protect internal endpoints.
- **`oopdibottles`** is an identical copy of `baseapp` (only a `.gitignore` differs), so it adds nothing new.
- **Share discovery (useful for Phase 3):** `scripts/validsambausers.sh` lists shares from `/etc/config/smb.conf` (section names) with `getcfg "<share>" "valid users" | "write list" | "read list" -f /etc/config/smb.conf`. The admin directory picker can be built on this. Share paths are in `/etc/config/smb.conf` (`path` key) and `/etc/config/def_share.info`.
- **Host-to-app hook:** udev trigger script calls `curl http://127.0.0.1:<port>/api/...` on the app. The reverse direction (QPKG script to the container's localhost-only API) works the same way for admin actions.
- **CrontabUI (`C:\Data\Tmp\qnap\CrontabUI`)** has the same insecure `NAS_USER` cookie auth and no SID validation. It shows how SIDs are used when calling QTS: CGIs accept `?sid=<sid>` (`apis.php`), and the QVS API accepts `NAS_USER` + `NAS_SID` cookies plus a `csrftoken`/`X-CSRFToken` pair taken from the first response (`QVMApi.sh`). An HTTP validation would be a cheap CGI call with the user's SID, rejecting an auth failure; the exact response is not documented in the samples.
- The sample is Python on the NAS. Torrentizer is Java, and QNAP has no Java 21, so Docker remains the right call.

## Reference: `C:\Data\Tmp\qnap\USBRun` (real QDK package, findings)
- **QDK project layout:** `qpkg.cfg`, `package_routines`, `shared/` (files for all archs, includes the init script `USBRun.sh`), per-arch dirs (`x86`, `x86_64`, `x86_ce53xx`, `arm-x19`, `arm-x31`, `arm-x41`, `arm_64`), `icons/` (`<Name>.gif`, `<Name>_80.gif`, `<Name>_grey.gif`), `config/`, `build/`.
- **Build:** install QDK from App Center, put the project on the NAS, run `qbuild`. Output: `build/<Name>_<ver>_<arch>.qpkg` plus `.md5`, one per arch. A `.qpkg` is a self-extracting shell script with the data appended. For Docker we ship arch-neutral files only (scripts + compose/config), so one package covers all archs if the image is pulled or loaded at install.
- **Extra `qpkg.cfg` keys:** `QPKG_SERVICE_PROGRAM` (the init script), `QPKG_REQUIRE` (dependencies, use for Container Station), `QPKG_CONFLICT`, `QPKG_CONFIG` (config files preserved), `QPKG_VISIBLE` (1 = admins only, 2 = all NAS users), `QPKG_TIMEOUT="enable,disable"` seconds (raise the disable value for graceful container stop), `QPKG_VOLUME_SELECT`, `QPKG_DESKTOP_APP_WIN_WIDTH/HEIGHT` (width max 1178, height max 600), `QPKG_PROXY_PATH`. QTS max version here is `5.0.0`; check it for QTS 5.x/6.
- **`package_routines` hooks:** `pkg_init`, `pkg_check_requirement`, `pkg_pre_install`, `pkg_install`, `pkg_post_install`, `PKG_PRE_REMOVE`, `PKG_MAIN_REMOVE`, `PKG_POST_REMOVE`; call `err_log MSG` to abort. Variables available: `SYS_DOWNLOAD_PATH`/`SYS_DOWNLOAD_SHARE`, `SYS_PUBLIC_PATH`, `SYS_MULTIMEDIA_PATH`, `SYS_CPU_ARCH`, `SYS_QPKG_DIR`, `CMD_*`. Use `pkg_check_requirement` to check Container Station and `SYS_DOWNLOAD_PATH` as the default download dir.
- **Identity in the sample is insecure:** `auth.php` trusts the `NAS_USER` cookie without validating `NAS_SID`, and decides admin by `groups <user>` containing the `administrators` group. Cookies are client-controlled, so we must **not** copy this; validate `NAS_SID` (see Phase 2). The cookie names `NAS_USER` and `NAS_SID` do reach the app through the QTS proxy, which confirms the same-origin approach.
- **Host-side SID:** `auth_add_session(sid, user, 1, '')` from `libuLinux_nasauth.so` accepts any username (`getsid.py` hardcodes `admin`, `qnapAuth.getSid(uid)` in baseapp passes one). Confirmed working by the project owner (as in the sample projects). So a host helper can mint a SID for any NAS user and call CGIs (e.g. File Station) as that user, which gives per-user permission checks. `auth_get_session(sid, 1, None)` returning 0 means the session is valid (per `qnapCgi.py`); whether the third argument returns the username is untested. This is a powerful capability: keep it in a host-side helper bound to localhost only; never expose the library or helper to the container's network unauthenticated.
- Notes in the README show Container Station data under `/share/CACHEDEV1_DATA/Container/container-station-data` (the NAS the author tested on), and volumes under `/share/CACHEDEV1_DATA`, `/share/external/<dev>`.
- `/share/<name>` entries are symlinks to the real volume path; resolve them before bind-mounting.

## Admin role (kept simple)
- The helper and container run as root, like any QNAP app. Temp dir, chown at final move and container control are root work; no admin SID and no admin account is needed.
- "Admin" = the logged-in user whose validated session QTS reports as administrator (`isAdmin`). Only that user can change global settings (e.g. temp dir). Everyone else is a normal user.
- Never rely on an account named `admin` (it may be disabled or renamed, e.g. `main` on one NAS); the role comes from the session, not the name.

## Authentication in QNAP mode (replaces the local login)
Today: `WebServer` gates `/api/*` on the `torrentizer_session` cookie; `AuthService` holds one local account (first-run `/api/auth/setup`, `/login`, `/logout`, signed 30-day cookie, lockout after 5 failures).

In QNAP mode (env `TORRENTIZER_AUTH=qnap`) QTS is the only authority:
- **No local accounts:** no first-run setup, no passwords, no lockout, no `--reset-password`, no user manager. `/api/auth/setup` and `/api/auth/login` return 404/disabled.
- **Gate:** each request carries the QTS cookies (via the QTS proxy). The gate validates the SID cookie (`QTS_SSL_SSID`/`QTS_SSID`, or `NAS_SID` on old QTS) with the QTS `authLogin.cgi` call, either directly from the container or, preferred, through the root helper on the host (it can use the host's `127.0.0.1`); if QTS accepts it, the user is logged in and takes `{user, isAdmin}` from QTS's reply, not from the `NAS_USER` cookie; invalid or missing returns 401. Validated results are cached briefly (seconds), keyed by SID, so a logged-out SID stops working quickly.
- **Fail closed:** missing/invalid/expired SID -> 401 (UI: "session expired, reopen from QTS"); helper or QTS unreachable -> 503 and access denied; never fall back to `NAS_USER` or any client-supplied identity. Open streams (SSE) are closed on the next failed re-check.
- **Fallback if a QTS version cannot validate SIDs:** an in-app login form that posts user and password to `authLogin.cgi` (server to server) and starts a Torrentizer session from the reply (`authPassed`, `isAdmin`). Not planned unless needed.
- **`/api/auth/status`:** returns `{enabled: true, mode: "qnap", authenticated, user, isAdmin}`. The Vue page skips the login/setup screens in this mode and shows the user name instead; logout is the QTS logout (the app's logout button hidden).
- **Request identity:** the validated `user` and `isAdmin` are attached to the request and used for the final-destination checks and admin-only settings (temp dir, global settings). Settings endpoints return 403 for non-admins.
- **Pluggable:** introduce an `AuthProvider` interface in the Java app (`authenticate(request) -> Optional<Principal>`), with `LocalAuth` (users table, default for standalone/Docker-compose) and `QnapAuth`.
- **Not reachable around QTS:** bind the container port to `127.0.0.1` on the NAS so only the QTS proxy can reach it; otherwise anyone could skip the SID check by hitting the port directly. Trust only the cookies the proxy forwards, never a user-supplied identity header.
- **SSE:** the event stream goes through the same gate; re-check the SID on connect and periodically so a revoked session drops the stream.
- **Non-browser API clients (e.g. scripts):** not supported through QTS auth in v1; they would need an API token feature later.

## Analysis of the built packages (`USBRun/build/*.qpkg`, unpacked and read)
- **Format:** each `.qpkg` is a shell self-extractor: header script (arch check with `uname -m`, install-base discovery), then `control.tar.gz` (`qinstall.sh`, `qpkg.cfg`, `package_routines`, `built_info`) and `data.tar.gz` (the `shared/` content). `.md5` next to each. Seven archs are built from the same sources; only the header's arch check differs, so we can build them all from one project.
- **Install location:** `<volume>/.qpkg/<Name>` (volume holding the `Public` share, or the volume picked at install via `QINSTALL_PATH`). **Uninstall runs `rm -fr` on that directory** (`.uninstall.sh`, generated at install). So the SQLite DB, config and any user data must live outside it (e.g. a share such as `/share/<AppData>/Torrentizer`), never in the QPKG dir.
- **Install flow in `qinstall.sh`:** firmware check, `init`, `check_requirements`, `pkg_pre_install`, install files, `pkg_post_install`, write `.uninstall.sh` (it re-sources `package_routines` to embed `PKG_PRE/MAIN/POST_REMOVE`), then `set_qpkg_status`: enable and run the init script `start` (waits 5 s).
- **`QTS_MAX_VERSION` is enforced:** the installer compares the digits of the versions (`cut -c 1,3,5`) and refuses to install on newer QTS. USBRun's `5.0.0` would reject QTS 5.1+. **Omit `QTS_MAX_VERSION`** in our `qpkg.cfg` (an empty value means no limit).
- **`qpkg.cfg` is translated into `/etc/config/qpkg.conf` fields:** `Install_Path`, `Shell` (init script), `WebUI`, `Web_Port`, `Use_Proxy`, `Proxy_Path`, `Desktop`, `Win_Width/Win_Height`, `Visible`, `Volume_Select`, `FW_Ver_Min/Max`, `RC_Number`, `Enable`. At runtime `getcfg`/`setcfg` read these, so the init script can read its own `Install_Path` and `Web_Port`.
- **USBRun has no `QPKG_WEB_PORT`:** it is a PHP app served by QTS's own web server from `/home/Qhttpd/Web/USBRun` (symlink made in the start script), so its proxy flag does nothing useful. We must set `QPKG_WEB_PORT` (the app's own port) together with `QPKG_USE_PROXY=1` and `QPKG_WEBUI`, which is the real proxy case; no sample here exercises it, so Phase 2's proxy behavior is untested.
- **Service lifecycle:** the init script is linked as `/etc/rcS.d/QS<RC_NUM><Name>` (start at boot) and `rcK.d/QK...` (stop at shutdown). Stop is followed by `sleep 5`, so `QPKG_TIMEOUT` and our container stop grace must fit the limits.
- **Requirements:** `QPKG_REQUIRE` is comma = AND, `|` = OR, with optional `>=`-style versions, matched against the QPKG name in `qpkg.conf` and requires it installed and enabled; the installer can try to install the missing dependency. Container Station's QPKG name in `qpkg.conf` needs checking on a NAS (likely `container-station`).
- **Config files:** names listed in `QPKG_CONFIG` are tracked by md5 (`cfg:` entries) so upgrades keep admin edits; use it for our settings file (it must still not hold data).
- The packages were built on a NAS with the user `admin` (files owned `admin/administrators`), 2021 QDK.

## Reference: Music Station (`C:\Data\Tmp\qnap\musicstation`): SID validation, confirmed in real QNAP code
This QNAP-authored PHP app validates a session from the cookie SID. This is the call to reuse:
- **Cookie names:** `QTS_SSID` (plain HTTP), `QTS_SSL_SSID` (HTTPS), and `NAS_SID`, which a code comment says was **removed from firmware 4.5.0**. The gate must read `QTS_SSL_SSID`/`QTS_SSID` first and fall back to `NAS_SID` for older QTS. This corrects my earlier plan that only named `NAS_SID`.
- **Validation call:** `GET http://127.0.0.1:<port>/cgi-bin/authLogin.cgi?sid=<sid>&service=102&remote_ip=<client ip>` (optionally `&check_privilege=<APP>` to also require the per-app privilege). Port: `cat /var/lock/._thttpd_.port` for HTTP; for HTTPS `getcfg Stunnel Port -d 443`. Send `X-Forwarded-For: <client ip>`. The reply is XML in a `QDocRoot` namespace with `authPassed` (1 = valid), `userid`, `username`, `isAdmin`, `authSid`. Music Station treats `username == admin` as admin, otherwise `isAdmin`.
- **Fallback call:** `GET /cgi-bin/filemanager/utilRequest.cgi?func=check_sid&sid=<sid>` returns JSON `{status: "1", username, sid, admingroup}`; Music Station tries this when `authLogin.cgi` fails.
- **Login with credentials (not needed for SSO):** `authLogin.cgi?user=..&pwd=..` (and 2-step verification variants); the same `authPassed` reply.
- **Other CGIs take `?sid=<sid>`** (`wizReq.cgi`, `disk_manage.cgi`): that is how the app acts as the user.
- **Per-app privilege:** `check_privilege=MUSIC_STATION` is QTS's Application Privilege (admins can allow or deny an app per user). Optional for Torrentizer, requires registering the app with QTS; not planned.
- **Home folder:** `getent passwd <uid>` gives the user's home (usually `/share/homes/<user>`): a natural default final destination.
- **Container note:** these calls use `127.0.0.1` on the host. From a bridge-network container that is not the host, so use host networking or the gateway address, and check that thttpd listens there (open item).
- The app keeps its own session table after validating (cookie `STATIONSID`); Torrentizer should likewise cache validated SIDs for a short time rather than call QTS on every request.

## Reference: official containerized QPKG (qnap-dev/containerized-qpkg and tutorials; internet)
Sources: https://github.com/qnap-dev/containerized-qpkg and https://cheng-yuan-hong.gitbook.io/how-to-quick-build-containerized-qpkg/step-4-edit-qpkg-setting. The real `qpkg.cfg`, `package_routines` and Makefile returned HTTP 503, so the details below come from the README tutorial copies and may differ from current main.
- **`qpkg.cfg`:** `QPKG_REQUIRE="container-station >= 2.0"`, `QPKG_SERVICE_PROGRAM="start-stop.sh"`, `QPKG_WEB_PORT=<port>`, `QPKG_VOLUME_SELECT=3`, `QPKG_TIMEOUT="180,180"`, `QTS_MINI_VERSION="4.5.0"`, `QDK_DATA_DIR_X86_64`, `QDK_DATA_DIR_SHARED`. Layout: `icons/`, `shared/`, `x86_64/` (with `docker-compose.yml` and a generated `docker-images/`), `Dockerfile`, `Makefile`, `package_routines`.
- **Docker binaries:** `QCS_QPKG_DIR=$(/sbin/getcfg container-station Install_Path -f /etc/config/qpkg.conf)`; `$QCS_QPKG_DIR/bin/system-docker` and `system-docker-compose` (not on `PATH`).
- **Images are bundled, not pulled:** the build does `docker pull` + `docker save` to `docker-images/<name>.tar`; at start the script checks `curl http://127.0.0.1:2375/images/<image>/json` and runs `system-docker load` only when the image is missing. Offline-install friendly; per architecture.
- **Start/stop:** start = check `Enable`, load images, `system-docker-compose up -d`, then register the proxy; stop = remove proxy, `compose down --remove-orphans`; remove = `compose down --rmi all -v`.
- **The proxy is just files:** `proxy_start` writes `/etc/container-proxy.d/<Name>` with `ProxyPass /<name> http://127.0.0.1:<port>` and `ProxyPassReverse ...`, then reloads thttpd and stunnel; `proxy_stop` deletes it and reloads. So the prefix is `/<name>` and requests reach the app at `127.0.0.1:<port>`. Whether the prefix is stripped is still to verify; with `ProxyPass /x http://host:port` (no trailing path) Apache-style proxies keep the prefix, so the app probably needs a base path.
- `pkg_pre_install` checks the port with `lsof -i :<port>` and fails if taken (this is our port-conflict check).
- **Pitfalls:** the tutorial script uses `#!/bin/sh` but `[[ ]]` tests (busybox may not support them: write plain POSIX); the compose bind mounts are under the QPKG dir (`${PWD}/data`), which uninstall deletes: we put data in a share.
- **Official bundle is x86_64 only** in the example; for ARM NAS we need an arm64 image tar in an arm_64 build.

## Reference: Music Station users, groups and permissions
- **Shares a user can access:** `/sbin/user_cmd -sv -a <user>` prints one line per share: `ShareName:<RW|R|...>:/share/<VOLUME>/<Share>` (name, permission, real path). Music Station keeps only `R`/`RW`. This is the authoritative share-level permission (it is what QTS computes, including group membership), and it also returns the real volume path behind `/share/<Share>`. It is a host binary: only root-side code (the helper) can run it, not the container.
- **Per-user home:** `getent passwd <user>` (home path), `getcfg Samba HomeLink` (homes enabled); homes live under `/share/homes/<user>` and are always accessible to that user.
- **User ids:** 0 = admin account, below 1000000 = local users, 1000000 and above = domain (AD/LDAP) users, 65534 = guest. Domain users may have prefixed names; do not assume the plain name exists in `/etc/passwd`.
- **Advanced Folder Permissions (ACL):** `getcfg System "ACL Enable" -f /etc/config/uLinux.conf` = TRUE means folder-level ACLs apply inside shares. Check with `getfacl -npt <dir>`; copy parent ACLs to new folders with `getfacl <parent> | setfacl -b -M - <new>` (Music Station does this after creating folders). So share-level `R/RW` is necessary but not sufficient for a write check in a subfolder.
- **Quota:** `/sbin/get_user_quota -a <user> -Q <share path>` returns `used:total`. Useful to refuse or warn before a final move when quotas are on.
- **Per-app privilege list:** `/sbin/user_cmd -3 -5 <user>` (JSON) / `-4 -6` (XML) list the apps a user may use; Music Station greps it for its app name. Not used by us.
- **Groups:** Music Station does not enumerate groups; USBRun uses `groups <user>`. Group permissions are already folded into `user_cmd -sv`, so we do not need to read groups ourselves. Admin = `isAdmin` from `authLogin.cgi`.
- **Consequence for the design:** the share picker and share-level write check should use `user_cmd -sv -a <user>` in the root helper (fast, exact), plus `getfacl` when ACL is on, instead of walking File Station. Because the helper runs on the host, it can also call `authLogin.cgi` on the host's `127.0.0.1`, so the container needs no route to the QTS web port: the app sends the SID cookie to the helper (localhost + shared secret), the helper validates it and returns `{user, isAdmin}`. The helper never accepts a username from the container for these calls; it derives it from the validated SID (or the job owner for background steps).
- Helper language: **Python on the NAS** (confirmed by the project owner; the samples run `/usr/local/bin/python` with `ctypes` on `libuLinux_nasauth.so`). Note the samples are Python 2.7-era (`urllib.urlencode`, `'str'` to `c_char_p`): write the helper to run on the NAS's actual Python (check `python --version` on each target) and keep to the standard library. Python is a host dependency: add it to `QPKG_REQUIRE` only if it comes from an App Center package (check what provides `/usr/local/bin/python` on the target QTS versions).
- **Interpreter chosen at install:** `pkg_check_requirement` looks for `python3`, then `python`, checks that `ctypes` loads `/usr/lib/libuLinux_nasauth.so`, stores the interpreter path in the package config (used by the start script), and aborts the install with `err_log` if none works. The Python version itself is not enforced.
- **Helper must run on Python 2.7 and Python 3** (one source file, decided by the project owner), standard library only. Rules: `from __future__ import print_function, unicode_literals`; `try: from urllib.request import urlopen, Request; from urllib.parse import quote, urlencode, parse_qs; from http.server import BaseHTTPRequestHandler, HTTPServer except ImportError:` fall back to `urllib2`/`urllib`/`BaseHTTPServer`; pass `bytes` to `ctypes` (`c_char_p(b"...")`, `.encode("ascii")` on user names, `.decode()` on results); no f-strings, no `subprocess.run`, no type hints, no `nonlocal`; use `subprocess.Popen(...).communicate()` and decode output explicitly; JSON with `json`, XML with `xml.etree.ElementTree` (handle the `QDocRoot` namespace). Pick the interpreter in the start script (`python3` if present, else `python`) and test the helper on both in CI-like manual runs (a small test script run with each).

## Build and distribution decisions
- The package is **built directly on a NAS** with `qbuild` (QDK), producing every architecture's `.qpkg` in one go. Mixed ARM and x86 is required.
- **Proposed (project owner's idea, replaces the per-arch image tar plan): no custom image.** Ship the arch-neutral `torrentizer.jar` in the QPKG's `shared/` and run it in the stock multi-arch image `eclipse-temurin:21-jre` with the jar bind-mounted (`java -jar /app/torrentizer.jar --serve`). Docker pulls the right architecture on each NAS, so there is one package for ARM and x86, no `buildx`, no image tar. Cost: the first install needs internet (pull of the JRE image); the jar is built once on a dev machine (`mvn package`) and copied into `shared/`.
- Why it works: the repo's `Dockerfile` only adds `ffmpeg` and `yt-dlp` to the JRE image, but the app **already installs yt-dlp, ffmpeg and Jackett portably at runtime into `/data`, choosing the binary by OS/CPU arch** (`YtDlp`, `Ffmpeg`, `JackettInstaller`: yt-dlp falls back to a portable copy when none is on the PATH, Jackett runs embedded when `JACKETT_URL` is not set). So the stock JRE image is enough.
- Jackett is **not** inside the Torrentizer container: as in the repo's `docker-compose.yml` it runs in its own container (`lscr.io/linuxserver/jackett`, multi-arch, no Java involved), reached over the compose network at `http://jackett:9117`, with the one-shot `jackett-init` (alpine) writing the API key into Jackett's config. So the embedded portable Jackett (and its .NET library question) is not used; only yt-dlp and ffmpeg are downloaded portably by the app (plain glibc binaries, fine on the Ubuntu-based JRE image).
- To verify on a NAS: the runtime downloads of yt-dlp and ffmpeg need internet and GitHub access (first-run time); the Jackett and alpine images are pulled at install (internet).
- Fallbacks if needed: (a) a tiny `Dockerfile` in the QPKG built on the NAS at install (`docker build` adds `apt-get install ffmpeg`, native arch, still one package); (b) per-arch image tars built with `buildx` on a dev machine.
- **Compose-based start script:** the QPKG ships a `docker-compose.yml` derived from the repo's (services `jackett-init`, `jackett`, `torrentizer` with `image: eclipse-temurin:21-jre` and the jar mounted, instead of `build: .`) and runs it with Container Station's `system-docker-compose up -d` / `down`, as the official containerized QPKG does. Jackett's `PUID`/`PGID` and its config dir must point to a persistent folder outside the QPKG dir (uninstall deletes the QPKG dir); the Jackett API key is generated at install and kept in the package config file.
- Container settings from the existing `docker-compose.yml` that the start script must reproduce: `PORT`, `DATA_DIR=/data`, `DOWNLOAD_DIR`, `COMPLETED_DIR`, restart policy `always`, tuning env vars (optional). In QNAP mode add `TORRENTIZER_AUTH=qnap`, helper URL and secret, and publish the port on `127.0.0.1`. The compose `VOLUME`s `/downloads` and `/completed` become the single `/share` mount plus per-job target dirs.

## Decisions
| Topic | Decision |
|---|---|
| Runtime | Docker via Container Station (`QPKG_REQUIRE="container-station >= 2.0"`); use its `bin/system-docker` and `system-docker-compose` (path from `getcfg container-station Install_Path`), as the official containerized-QPKG does |
| Architectures | Multi-arch image: amd64 + arm64 |
| Queue model | Per-user visibility: each job/group/finished download has an `owner`; normal users see and act only on their own |
| Identity | QTS SID validated via `authLogin.cgi` from inside the app (forward-auth mode) |
| Same-origin | Use QTS HTTP proxy path so the `NAS_SID` cookie reaches the app |
| TLS | Handled by QTS / its reverse proxy |
| Directories | `/share` mounted read-write; the picker lists and validates paths as the actual NAS user by calling QTS with the user's own SID |
| Permissions | `PUID`/`PGID` mapping, non-root container |

## Phases

### Phase 1 — Container and QPKG skeleton
- Dockerfile (Java 21, non-root) and multi-arch build (buildx).
- Env-driven config: data dir, download root(s), port, base path.
- QDK project skeleton (see USBRun layout): `qpkg.cfg`, `package_routines`, `shared/Torrentizer.sh` (start/stop/restart), icons; built with `qbuild` on a NAS with QDK installed.
- `package_routines`: check Container Station in `pkg_check_requirement`; bundle the image as a tar per architecture (`docker save`) and `system-docker load` it at start when missing (offline-friendly, as the official example); register the proxy by writing `/etc/container-proxy.d/Torrentizer` (`ProxyPass`/`ProxyPassReverse` to the app port) and reload thttpd/stunnel, remove it on stop; port-conflict check in `pkg_pre_install`; stop and remove the container in `PKG_MAIN_REMOVE`; keep `/data` on removal unless the admin asks otherwise.
- Start script reads a config file and runs `docker run` (or compose) with mounts and restart policy.
- Persistent `/data`; clean stop (SIGTERM, grace period) and recovery after NAS reboot.
- Port conflict detection at install/start.
- Exit: install on a NAS, UI reachable by port, downloads land in a mounted share, state survives reboot.

### Phase 2 — QTS embedding and SSO
- `qpkg.cfg` (no `QTS_MAX_VERSION`) with `QPKG_DESKTOP_APP=1`, `QPKG_USE_PROXY=1`, `QPKG_WEBUI="/Torrentizer/"`, `QPKG_WEB_PORT=<host port mapped to the container>`, as in the baseapp sample.
- App supports a configurable base path (UI assets, API, SSE).
- Verify SSE through the QTS proxy (no buffering); add `X-Accel-Buffering: no` or equivalent if needed.
- Frame headers: no `X-Frame-Options: DENY`; CSP `frame-ancestors` allows the QTS origin.
- Forward-auth mode (env-enabled only):
  - Read the SID cookie: `QTS_SSL_SSID` (HTTPS) or `QTS_SSID` (HTTP), falling back to `NAS_SID` (removed from 4.5.0); never trust `NAS_USER` alone, as the USBRun sample does.
  - Call `authLogin.cgi?sid=<sid>&service=102&remote_ip=<ip>` (see the Music Station reference for port, headers and reply fields; fallback `utilRequest.cgi?func=check_sid`), server to server, reachable from the container via host networking or the gateway. Confirmed in real QNAP code. Fallback only if a QTS version needs it: a host-side helper using `libuLinux_nasauth.so`.
  - Extract username and `isAdmin`; short-lived cache; issue Torrentizer session.
  - Reject on invalid or expired SID.
- Roles: QTS admin = settings and directories; other NAS users = manage downloads.
- Exit: opening the app from the QTS desktop logs in automatically with the right role; invalid SID is rejected.

### Phase 3 — Directory selection as the actual user
- Mount `/share` (resolve symlinks like `/share/Download` to the real volume path in the helper and map them consistently inside the container).
- **Share permissions via the root helper:** `shares(sid)` = validate the SID (host `authLogin.cgi`), then `user_cmd -sv -a <user>` gives the shares the user may use and whether `R` or `RW`, with the real path. The picker lists those shares (plus the user's home), then browses folders inside them. Admins see every share the same way (their own `user_cmd` result; if it is not complete for admins, list all from `smb.conf`: to test).
- **Write check:** `check_write(sid, path)` = path is inside a share where the user has `RW`, and, when `ACL Enable` is TRUE, the folder's `getfacl` also allows the user; optionally `get_user_quota` for a warning. Alternative if `getfacl` parsing proves fragile: do the write test as the user (File Station call with the user's SID, or `su`).
- **Direct SID calls from the container remain an option** (File Station with `?sid=`) if the container can reach the QTS web port; the helper route avoids that dependency.
- **Host helper (root, localhost only + shared secret):** `validate(sid)`, `shares`, `list`, `check_write`, `mint_for_job` (background steps), chown at the final move. It never takes a username from the container.
- Scope of per-user logic: only the **final destination** is per user. The temp/incomplete directory is global, set by the admin, and used only by the service account (no user check, never shown to users). The final destination is chosen by the requesting user with the picker; an admin sees every share, a normal user only theirs.
- Per-task destination: a user may pick any folder where the write check (`check_write` in the helper) passes. The check runs at task creation, and again right before the final move when the move is triggered by the user (e.g. removing a complete group, a live session). Background completion (e.g. yt-dlp finishing, auto-move) has no live SID: there the root helper mints a SID for the job's `owner` (`auth_add_session`, any username works) and the same QTS access check runs with the owner's own rights. The minted SID is short-lived and deleted after use (`auth_del_session`); it is never given to the container or the browser, and the helper only mints for an `owner` of an existing job, never for a name supplied by a request.
- No same-volume requirement. The final step is always a move; across volumes it is done as copy then delete, which is slower, and that is the admin's/user's choice.
- App-side hardening: canonicalize paths, reject `..`, refuse to follow symlinks out of the validated path, never accept a raw path that did not pass the user's own access check.
- File ownership: the service writes the file in the temp dir; at the final move chown/chmod to the requesting user (needs CAP_CHOWN or a root helper), otherwise files end up owned by the service account.
- Exit: user A cannot browse or write into user B's private share; an admin can pick any share; a share the user loses access to is rejected on the next write.

### Phase 3b — Per-job final target (app change)
Findings in the current code: data is downloaded to `{downloadDir}/{groupId}/{hash}` (global `downloadDir`, `RaceManager`); the move to the global `completedDir` happens in `GroupManager.remove(groupId)` when a complete group is removed from the list (`DownloadRename.moveInto`); yt-dlp downloads go straight to `completedDir`. `finished_downloads.path` records where the file ended up.
- Add `final_dir` (nullable) and a mandatory `owner` to the group/job record in the new schema (no migration). Null `final_dir` = the global `completedDir` default.
- Create/add job API takes an optional `finalDir`; in QNAP mode the app checks write access with the user's SID, stores it with the owner, and rejects otherwise.
- `GroupManager.remove` and the yt-dlp completion step use the job's `final_dir` instead of the global `completedDir`; re-run `check_write` for the owner right before the move. On failure the group stays listed (existing behavior) and the error names the reason (e.g. permission lost).
- Global `completedDir` setting stays as the default offered in the UI when no target is picked; admin-only to change. Temp (`downloadDir`) remains global, admin-only.
- UI: destination picker on add-job (and editable while the job is not finished); the job list shows the target.
- **Ownership filter (all modes):** every read and write on jobs, groups, finished downloads and their SSE events is filtered by `owner` for normal users; a normal user cannot read, modify, remove or see the existence of another user's items (404, not 403).
- **Admins see and manage everything** (all users' jobs, groups, downloads); normal users only their own.
- **Search and Jackett are shared and admin-managed**: all users can search, only admins change Jackett/indexer and global settings.
- **No cross-user sharing:** each user gets their own group and their own copy of the data, even for identical content (same hash added by two users = two independent jobs). Download and group are bound to the owner. Consequence: data path becomes `{downloadDir}/{owner}/{groupId}/{hash}` (today `{downloadDir}/{groupId}/{hash}`), so racing copies and file names never collide across users, and removing a user's job deletes only their copy. Costs extra disk and bandwidth for duplicates; accepted.
- Torrentizer changes needed: `owner` column on groups, candidates/downloads and `finished_downloads`; owner-scoped queries in `Store` and `GroupManager`; `RaceManager` path layout; SSE events tagged with owner and filtered per subscriber; any in-memory dedupe keyed by hash must be keyed by (owner, hash).
- **Name collisions at the final move** (`DownloadRename.moveInto`, which today throws `FileAlreadyExistsException`): never fail and never overwrite. If the target name exists, add a timestamp: `name_YYYYMMDD-HHmmss.ext` for files, `name_YYYYMMDD-HHmmss` for folders (inserted before the last extension); if that also exists, append a counter (`_2`, `_3`). Applies to both the rename path and the copy-then-delete path across volumes, and to the yt-dlp completion step. The recorded `finished_downloads.path` is the final, possibly renamed, path.
- chown to `owner` at the final move (root helper), so the files belong to the user.

### Phase 4 — Torrentizer user manager (app change, not QNAP-specific)
- Replaces the single local account: users table (username, password hash, role admin/user), admin-only UI to create, disable and delete users and reset passwords. First-run setup creates the first admin; `--reset-password` keeps working for the admin.
- `AuthProvider` returns a `Principal(user, isAdmin)`; `LocalAuth` backed by the users table, `QnapAuth` by QTS. Ownership filtering (Phase 3b) works the same for both.
- New major version, no backward compatibility: new schema, no migration of the old single-account row, jobs or data layout. First-run setup creates the first admin.
- **In QNAP mode the user manager is disabled:** its endpoints return 404 and the UI hides it; users and roles come only from QTS.
- Exit: two local users cannot see each other's jobs; in QNAP mode the same holds for two QTS users.

## Risks / open questions
- Disk usage grows when users add the same content; there is no cross-user dedupe by design.
- Keys that assume a hash is unique (e.g. `finished_downloads(hash)` with `INSERT OR REPLACE`) become composite (owner, hash) in the new schema; audit `Store`, `GroupManager`, `RaceManager` for other hash-only lookups.
- ~~SID validation~~: solved (Music Station reference). Remaining: confirm behavior on the target QTS versions (4.x vs 5.x) and that the QTS web port accepts the call from the container.
- QTS HTTP proxy path support and its handling of WebSocket/SSE.
- Container Station availability and behavior on target NAS models.
- File ownership on shares when running non-root; ACL interaction.
- Mounting all of `/share` means a compromise of the container reaches every share. Mitigate: no `--privileged`, read-only root filesystem, per-user access check on every path, keep image minimal.
- TOCTOU between `check_write` and the actual write; and symlinks inside shares pointing outside the validated path.
- Minting a SID for any user is powerful: the helper endpoint must be localhost-only, require the shared secret, and accept a job id (looking up the owner itself) instead of a username.
- Cost of calling QTS for each listing and validation; cache with a short TTL.
- Container must reach the QTS web port on the host (gateway address, `getcfg SYSTEM "Web Access Port"`); test with the container network mode chosen.
- Java engine native dependencies on arm64.
- Image distribution: registry vs. bundling the image tar inside the QPKG (offline installs).
- QPKG upgrade path (between versions of the new line): preserve `/data`; schema migrations only from this version on.

## Out of scope (v1)
Built-in TLS, per-user quotas, bundling Java natively in the QPKG.
