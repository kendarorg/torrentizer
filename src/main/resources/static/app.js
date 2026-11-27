const { createApp } = Vue;

createApp({
  data() {
    return {
      tabs: [
        { id: 'search', label: 'Torrent search', icon: 'M15.5 14h-.79l-.28-.27A6.471 6.471 0 0 0 16 9.5 6.5 6.5 0 1 0 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z' },
        { id: 'video', label: 'Video search', icon: 'M17 10.5V7c0-.55-.45-1-1-1H4c-.55 0-1 .45-1 1v10c0 .55.45 1 1 1h12c.55 0 1-.45 1-1v-3.5l4 4v-11l-4 4z' },
        { id: 'direct', label: 'Direct download', icon: 'M5 20h14v-2H5v2zM19 9h-4V3H9v6H5l7 7 7-7z' },
        { id: 'downloads', label: 'Downloads', icon: 'M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z' },
        { id: 'finished', label: 'Finished', icon: 'M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z' },
        { id: 'settings', label: 'Settings', icon: 'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.488.488 0 0 0-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.484.484 0 0 0-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z' },
      ],
      tab: 'search',
      auth: { checked: false, ok: false, enabled: true, configured: true }, authForm: { username: '', password: '', confirm: '' }, authBusy: false, authError: null,
      sub: 'settings', clean: { items: [], totalBytes: 0, videoBusy: false }, cleanSel: [], cleanBusy: false,
      subtabs: [{ id: 'settings', label: 'Settings' }, { id: 'trackers', label: 'Trackers' }, { id: 'indexers', label: 'Indexers' }, { id: 'blacklist', label: 'Blacklist' }, { id: 'ytdlp', label: 'yt-dlp' }, { id: 'cleanup', label: 'Cleanup' }],
      query: '',
      fileTypes: [], selectedTypes: [],
      minValue: '', minUnit: 'MB', maxValue: '', maxUnit: 'GB',
      importData: null, importText: '', importing: false, confirmingShutdown: false, shutdownText: '', stopped: false,
      sortKey: 'seeders', sortDir: 'desc',
      loading: false, searched: false, error: null, searchError: null,
      blacklist: [], blName: '', results: [], indexers: [], warnings: [], total: 0,
      reloading: false, reloadMsg: null,
      rechecking: false, recheckMsg: null,
      filtered: { quoted: 0, fileType: 0, size: 0 },
      selected: [], groupName: '', renameFile: true, creating: false, nameAsk: null,
      downloads: [], selDownloads: [], selGroups: [], delAsk: null, delBusy: false, clearing: false,
      finished: [], ren: null,
      groups: [], openGroup: null, cancelling: null, deleteData: false, live: false,
      trackers: [],
      yt: null, ytInstalling: false, ytQuery: '', ytLoading: false, ytResults: [], ytSearched: false, ytError: null, ytDownloads: [], ytDir: '', ytMinMinutes: '', ytLink: '', ytLinkMode: 'auto', linkAsk: null, linkQueue: [], queueTotal: 0, queueActive: false, groupTorrents: false, queueRes: { groups: 0, files: 0, last: null }, ytFiles: [], ddOver: false, ytAdding: false, fmtAsk: null, withVideos: false,
      detail: null,
      settings: {}, form: {}, conn: null, saving: false, saved: false,
      settingGroups: [
        { title: 'Connection limits', fields: [
          { key: 'probeGlobalConnections', label: 'Global connections (start / fixed value)', type: 'number' },
          { key: 'connectionsAdaptive', label: 'Adapt the limit to the connection failure rate', type: 'bool' },
          { key: 'connectionsMin', label: 'Adaptive minimum', type: 'number' },
          { key: 'connectionsMax', label: 'Adaptive maximum', type: 'number' },
          { key: 'probeHashConnections', label: 'Connections per hash', type: 'number' },
          { key: 'probeConnectTimeoutMs', label: 'Connect timeout (ms)', type: 'number' },
          { key: 'probeMaxAttempts', label: 'Attempts before a peer is dead', type: 'number' },
          { key: 'probeSeedTarget', label: 'Confirmed seeds wanted per hash', type: 'number' },
          { key: 'downloadMaxPeers', label: 'Peers per download', type: 'number' },
        ] },
        { title: 'Polling intervals', fields: [
          { key: 'pollActiveSec', label: 'Hashes with peers (s)', type: 'number' },
          { key: 'pollIdleSec', label: 'Empty hashes (s)', type: 'number' },
          { key: 'pollSilentSec', label: 'Silent hashes (s)', type: 'number' },
          { key: 'silentAfterHours', label: 'Silent after (hours)', type: 'number' },
          { key: 'startSpreadSec', label: 'Start spread (s)', type: 'number' },
          { key: 'trackerMaxFailures', label: 'Failures before a tracker is disabled', type: 'number' },
          { key: 'backoffBaseSec', label: 'Tracker backoff base (s)', type: 'number' },
          { key: 'backoffMaxSec', label: 'Tracker backoff maximum (s)', type: 'number' },
          { key: 'requestTimeoutSec', label: 'Tracker request timeout (s)', type: 'number' },
        ] },
        { title: 'Watch windows', fields: [
          { key: 'watchMinHours', label: 'Minimum (hours)', type: 'number' },
          { key: 'watchMaxHours', label: 'Maximum (hours)', type: 'number' },
        ] },
        { title: 'DHT', fields: [
          { key: 'dhtEnabled', label: 'Use the DHT', type: 'bool' },
          { key: 'dhtRatePerMin', label: 'Lookups per minute (rate limit)', type: 'number' },
          { key: 'dhtMinPeers', label: 'Look up hashes with fewer peers than', type: 'number' },
          { key: 'dhtLookupTimeoutSec', label: 'Lookup timeout (s)', type: 'number' },
        ] },
        { title: 'Transfer rates (KiB/s, 0 = unlimited)', fields: [
          { key: 'downloadMaxRateKb', label: 'Download, global', type: 'number' },
          { key: 'uploadMaxRateKb', label: 'Upload, global', type: 'number' },
          { key: 'perDownloadMaxRateKb', label: 'Per download', type: 'number' },
        ] },
      ],
    };
  },
  computed: {
    ytItems() { return this.ytItemsOf(); },
    ytActive() { return this.ytDownloads.filter(d => d.state !== 'DONE'); },
    ytDone() { return this.ytDownloads.filter(d => d.state === 'DONE'); },
    /** The item shown in the details dialog, looked up live so it follows updates. */
    detailItem() {
      const d = this.detail;
      if (!d) return null;
      const list = d.kind === 'candidate' ? (this.openGroup && this.openGroup.candidates) || []
        : d.kind === 'download' ? this.downloads : d.kind === 'finished' ? this.finished : this.trackers;
      return list.find(x => (d.kind === 'tracker' ? x.url : x.hash) === d.key) || null;
    },
    detailTitle() {
      const x = this.detailItem;
      if (!x) return '';
      return this.detail.kind === 'tracker' ? (x.dht ? 'DHT (mainline)' : x.url) : x.name;
    },
    allSelected() { return this.results.length > 0 && this.selected.length === this.results.length; },
    sortedResults() {
      const k = this.sortKey, dir = this.sortDir === 'asc' ? 1 : -1;
      const val = r => k === 'name' ? (r.name || '').toLowerCase()
        : k === 'size' ? (r.sizeBytes ?? -1)
        : k === 'seeders' ? r.seeders : k === 'leechers' ? r.leechers
        : k === 'sources' ? this.srcCount(r) : (r.trackers || []).length;
      return [...this.results].sort((a, b) => {
        const x = val(a), y = val(b);
        return (x < y ? -1 : x > y ? 1 : 0) * dir;
      });
    },
  },
  async mounted() {
    this.restoreSearch();
    try { this.ytMinMinutes = JSON.parse(localStorage.getItem('torrentizer.ytMinMinutes') || '""'); } catch (_) { /* ignore */ }
    // Truncated text (ellipsis) shows its full content as a tooltip on hover.
    document.addEventListener('mouseover', e => {
      for (let el = e.target; el && el !== document.body; el = el.parentElement) {
        if (!el.matches('.item-title, .item-info, .item-info > *, .modal-title')) continue;
        if (el.scrollWidth > el.clientWidth) el.title = el.innerText.replace(/\s+/g, ' ').trim();
        else if (el.dataset.autoTitle) el.removeAttribute('title');
        if (el.title) el.dataset.autoTitle = '1';
      }
    });
    window.addEventListener('keydown', e => {
      if (e.key !== 'Escape') return;
      if (this.linkAsk) this.linkAsk = null;
      else if (this.fmtAsk) this.fmtAsk = null;
      else if (this.nameAsk) this.nameAsk = null;
      else if (this.detail) this.detail = null;
      else if (this.openGroup) this.closeDetail();
    });
    await this.checkAuth();
  },
  watch: {
    // closing a dialog (done, cancelled or Escape) moves on to the next queued item
    fmtAsk(v) { if (!v && !this.linkAsk && this.queueActive) this.nextLink(); },
    linkAsk(v) { if (!v && !this.fmtAsk && this.queueActive) this.nextLink(); },
    ytMinMinutes(v) { try { localStorage.setItem('torrentizer.ytMinMinutes', JSON.stringify(v)); } catch (_) { /* storage unavailable */ } },
    sortKey() { this.saveSearch(); }, sortDir() { this.saveSearch(); },
    query() { this.saveSearch(); }, selectedTypes: { handler() { this.saveSearch(); }, deep: true },
    minValue() { this.saveSearch(); }, minUnit() { this.saveSearch(); },
    maxValue() { this.saveSearch(); }, maxUnit() { this.saveSearch(); },
    sub(s) { this.error = null; if (s === 'trackers') this.loadTrackers(); if (s === 'cleanup') this.loadCleanup(); if (s === 'ytdlp') this.loadYt(); if (s === 'blacklist' || s === 'indexers') this.loadBlacklist(); },
    tab(t) {
      this.error = null; this.saved = false; this.detail = null;
      if (t === 'groups') this.refresh();
      if (t === 'downloads') { this.loadDownloads(); this.loadYtDownloads(); }
      if (t === 'finished') { this.loadFinished(); this.loadYtDownloads(); }
      if (t === 'video' || t === 'direct') this.loadYt();
      if (t === 'settings') { this.loadSettings(); if (this.sub === 'trackers') this.loadTrackers(); if (this.sub === 'cleanup') this.loadCleanup(); if (this.sub === 'ytdlp') this.loadYt(); if (this.sub === 'blacklist' || this.sub === 'indexers') this.loadBlacklist(); }
    },
  },
  methods: {
    /** Asks whether this browser is signed in; shows the login (or first-time setup) page if not. */
    async checkAuth() {
      try {
        const s = await (await fetch('/api/auth/status')).json();
        this.auth = { checked: true, ok: !!s.authenticated, enabled: s.enabled !== false, configured: !!s.configured };
      } catch (e) {
        this.auth.checked = true; this.authError = 'Cannot reach the server: ' + e.message;
      }
      if (this.auth.ok) this.start();
    },
    async submitAuth() {
      const f = this.authForm;
      this.authError = null;
      if (!this.auth.configured && f.password !== f.confirm) { this.authError = 'The passwords do not match.'; return; }
      this.authBusy = true;
      try {
        await this.api(this.auth.configured ? '/api/auth/login' : '/api/auth/setup', { username: f.username, password: f.password });
        this.authForm = { username: '', password: '', confirm: '' };
        this.auth.ok = true; this.auth.configured = true;
        this.start();
      } catch (e) { this.authError = e.message; }
      finally { this.authBusy = false; }
    },
    async logout() {
      try { await this.api('/api/auth/logout', {}); } catch (_) { /* reload anyway */ }
      try { localStorage.removeItem('torrentizer.search'); } catch (_) { /* storage unavailable */ }
      location.reload();
    },
    /** Loads the data once signed in. */
    async start() {
      try {
        this.fileTypes = await this.api('/api/filetypes');
      } catch (e) { this.error = 'Could not load file types: ' + e.message; }
      this.connectEvents();
      this.loadGroups();
    },
    connectEvents() {
      const es = new EventSource('/api/events');
      es.onopen = () => { this.live = true; this.refresh(); };
      es.onerror = () => { this.live = false; };
      for (const t of ['group', 'candidate']) es.addEventListener(t, () => this.debounce());
      es.addEventListener('tracker', ev => this.onTracker(JSON.parse(ev.data)));
      es.addEventListener('connections', ev => { this.conn = JSON.parse(ev.data); });
      es.addEventListener('settings', ev => { if (!this.dirty()) this.applySettings(JSON.parse(ev.data)); });
      es.addEventListener('ytdlp', ev => this.onYtDownload(JSON.parse(ev.data)));
      es.addEventListener('download', ev => this.onDownload(JSON.parse(ev.data)));
    },
    async loadYt() {
      try { this.yt = await this.api('/api/ytdlp'); } catch (e) { this.ytError = e.message; }
    },
    async installYt() {
      this.ytInstalling = true; this.ytError = null;
      try { this.yt = await this.api('/api/ytdlp/install', {}); }
      catch (e) { this.ytError = 'Install failed: ' + e.message; this.loadYt(); }
      finally { this.ytInstalling = false; }
    },
    async searchYt() {
      this.ytLoading = true; this.ytError = null;
      try {
        this.ytResults = await this.api('/api/ytdlp/search', { query: this.ytQuery.trim(), limit: 25, minDurationSec: Math.round(60 * (parseFloat(this.ytMinMinutes) || 0)) });
        this.ytSearched = true;
        this.loadYt();
      } catch (e) { this.ytError = 'Search failed: ' + e.message; }
      finally { this.ytLoading = false; }
    },
    /** Opens the format picker for a link; the formats are read from the video itself. */
    async askFormat(url, title, result) {
      this.ytError = null;
      this.fmtAsk = { url, title, result, name: '', loading: true, formats: [], choice: '', error: null, busy: false };
      try {
        const fs = await this.api('/api/ytdlp/formats', { url });
        if (!this.fmtAsk || this.fmtAsk.url !== url) return;
        this.fmtAsk.formats = fs;
      } catch (e) { if (this.fmtAsk) this.fmtAsk.error = 'Could not read the formats: ' + e.message; }
      finally { if (this.fmtAsk) this.fmtAsk.loading = false; }
    },
    /** yt-dlp selector for a chosen format: video-only formats get the best audio merged in. */
    formatSelector(f) { return f.kind === 'video' ? f.id + '+bestaudio/' + f.id : f.id; },
    fmtLabel(f) {
      const parts = [f.resolution || '', f.fps ? Math.round(f.fps) + 'fps' : '', f.ext, f.kind === 'audio' ? '' : f.vcodec, f.kind === 'video' ? 'no audio (best audio added)' : '',
        f.kind === 'audio' ? (f.acodec || '') + (f.bitrateKbps ? ' ' + Math.round(f.bitrateKbps) + 'k' : '') : '', f.sizeBytes ? '~' + this.fmtSize(f.sizeBytes) : '']
      return parts.filter(Boolean).join(' · ');
    },
    async confirmFormat() {
      const a = this.fmtAsk;
      a.busy = true; a.error = null;
      try {
        const f = a.formats.find(x => x.id === a.choice);
        const d = await this.api('/api/ytdlp/downloads', { url: a.url, title: a.title, format: f ? this.formatSelector(f) : null, name: a.name.trim() || null });
        if (a.result) a.result.queued = true;
        this.onYtDownload(d);
        if (this.queueActive) this.queueRes.files++;
        this.fmtAsk = null;
      } catch (e) { a.error = 'Could not start download: ' + e.message; a.busy = false; }
    },
    /** magnet / torrent / file ask for a name; video (yt-dlp) pages ask for a format, which also has a name field. */
    linkKind(url) {
      if (/^magnet:/i.test(url)) return 'magnet';
      if (/^ftp:\/\//i.test(url)) return 'file';
      if (!/^https?:\/\//i.test(url)) return null;
      let path = '';
      try { path = new URL(url).pathname.toLowerCase(); } catch (e) { return null; }
      if (path.endsWith('.torrent')) return 'torrent';
      if (this.ytLinkMode === 'file') return 'file';
      if (this.ytLinkMode === 'video') return 'video';
      return /\.[a-z0-9]{1,6}$/.test(path) && !/\.(html?|php\d?|aspx?|jsp)$/.test(path) ? 'file' : 'video';
    },
    pickFiles(ev) { this.addFiles(ev.target.files); ev.target.value = ''; },
    onDrop(ev) { this.ddOver = false; this.addFiles(ev.dataTransfer ? ev.dataTransfer.files : []); },
    addFiles(list) {
      for (const f of list) {
        if (!/\.torrent$/i.test(f.name)) { this.ytError = f.name + ' is not a .torrent file.'; continue; }
        this.ytError = null;
        if (!this.ytFiles.some(x => x.name === f.name && x.size === f.size)) this.ytFiles.push(f);
      }
    },
    /** Everything pasted or dropped, as items {url|file, kind, label}. */
    ytItemsOf() {
      const items = this.ytLink.split(/\s*\n\s*/).map(l => l.trim()).filter(Boolean).map(url => ({ url, kind: this.linkKind(url), label: url }));
      return items.concat(this.ytFiles.map(file => ({ file, kind: 'torrent', label: file.name })));
    },
    async fileB64(f) {
      const buf = new Uint8Array(await f.arrayBuffer());
      let s = '';
      for (let i = 0; i < buf.length; i += 0x8000) s += String.fromCharCode.apply(null, buf.subarray(i, i + 0x8000));
      return btoa(s);
    },
    /** Items are handled one at a time: each gets its own dialog (name for torrents and files, format and name for videos). */
    addYtLink() {
      const items = this.ytItemsOf();
      if (!items.length) return;
      const bad = items.find(i => !i.kind);
      if (bad) { this.ytError = 'Unsupported link: ' + bad.label + ' (use http(s), ftp or magnet links).'; return; }
      this.ytError = null;
      this.linkQueue = items.slice(); this.queueTotal = items.length; this.queueActive = true;
      this.queueRes = { groups: 0, files: 0, last: null, groupId: null };
      this.ytLink = ''; this.ytFiles = [];
      this.nextLink();
    },
    nextLink() {
      if (!this.linkQueue.length) { this.finishQueue(); return; }
      const it = this.linkQueue.shift();
      const pos = this.queueTotal > 1 ? 'Item ' + (this.queueTotal - this.linkQueue.length) + ' of ' + this.queueTotal : null;
      if (it.kind === 'video') { this.askFormat(it.url, null, null); this.fmtAsk.pos = pos; }
      else this.linkAsk = { item: it, label: it.label, value: '', busy: false, error: null, pos, joins: this.groupTorrents && it.kind !== 'file' && !!this.queueRes.groupId };
    },
    finishQueue() {
      this.queueActive = false;
      const r = this.queueRes;
      if (r.groups === 1 && !r.files && r.last) { this.tab = 'groups'; this.openGroup = r.last; }
      else if (r.groups) this.tab = 'groups';
      else if (r.files) this.tab = 'downloads';
    },
    /** Stops the rest of the queue and closes the open dialog. */
    cancelQueue() { this.linkQueue = []; this.queueActive = false; this.linkAsk = null; this.fmtAsk = null; },
    async confirmLink() {
      const a = this.linkAsk, it = a.item;
      a.busy = true; a.error = null;
      try {
        const name = a.value.trim() || null;
        const gid = a.joins ? this.queueRes.groupId : null;
        const r = await this.api('/api/direct', it.file ? { torrent: await this.fileB64(it.file), name, groupId: gid } : { url: it.url, name, groupId: gid });
        if (r.kind === 'torrent') {
          if (!gid) this.queueRes.groups++;
          this.queueRes.last = r.group;
          if (this.groupTorrents) this.queueRes.groupId = r.group.id;
        }
        else { this.queueRes.files++; this.onYtDownload(r.download); }
        this.linkAsk = null;
      } catch (e) { a.error = 'Could not start download: ' + e.message; a.busy = false; }
    },
    applyYtDownloads(r) { this.ytDownloads = r.downloads; this.ytDir = r.dir; },
    async loadYtDownloads() {
      try { this.applyYtDownloads(await this.api('/api/ytdlp/downloads')); } catch (e) { this.ytError = e.message; }
    },
    onYtDownload(d) {
      const i = this.ytDownloads.findIndex(x => x.id === d.id);
      if (i >= 0) this.ytDownloads[i] = d;
      else this.ytDownloads.unshift(d);
    },
    async retryYt(id) {
      this.ytError = null;
      try { this.onYtDownload(await this.api('/api/ytdlp/downloads/' + id + '/retry', {})); } catch (e) { this.ytError = e.message; }
    },
    async cancelYt(id) {
      try { this.applyYtDownloads(await this.api('/api/ytdlp/downloads/' + id + '/cancel', {})); } catch (e) { this.ytError = e.message; }
    },
    async clearYt() {
      try { this.applyYtDownloads(await this.api('/api/ytdlp/downloads/clear', {})); } catch (e) { this.ytError = e.message; }
    },
    fmtDuration(s) {
      if (s == null) return '';
      const h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60;
      return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0');
    },
    debounce() {
      clearTimeout(this._t);
      this._t = setTimeout(() => this.refresh(), 300);
    },
    onDownload(d) {
      if (this.tab === 'groups') this.debounce();
      if (this.tab !== 'downloads') return;
      const i = this.downloads.findIndex(x => x.hash === d.hash);
      if (d.state === 'REMOVED' || d.state === 'CANCELLED' || d.state === 'GONE') { if (i >= 0) this.downloads.splice(i, 1); }
      else if (i >= 0 && d.groupId) this.downloads[i] = { ...this.downloads[i], ...d };
      else { clearTimeout(this._d); this._d = setTimeout(() => this.loadDownloads(), 300); }
    },
    async loadDownloads() {
      try { this.downloads = await this.api('/api/downloads'); } catch (e) { this.error = 'Could not load downloads: ' + e.message; }
    },
    baseName(p) { return (p || '').split(/[\\/]/).pop(); },
    startRename(key, value) { this.ren = { key, value, orig: value }; this.$nextTick(() => { const el = document.querySelector('.item-title input.linkbox'); if (el) { el.focus(); el.select(); } }); },
    async doRename() {
      const r = this.ren; if (!r) return;
      this.ren = null;
      const v = r.value.trim();
      if (!v || v === r.orig) return;
      this.error = null;
      try {
        if (r.key[0] === 't') this.finished = await this.api('/api/finished/rename', { hash: r.key.slice(1), name: v });
        else this.onYtDownload(await this.api('/api/ytdlp/downloads/' + r.key.slice(1) + '/rename', { name: v }));
      } catch (e) { this.error = 'Rename failed: ' + e.message; }
    },
    async loadCleanup() {
      this.cleanBusy = true; this.error = null;
      try { this.clean = await this.api('/api/cleanup'); this.cleanSel = this.cleanSel.filter(p => this.clean.items.some(i => i.path === p)); }
      catch (e) { this.error = 'Could not scan: ' + e.message; }
      finally { this.cleanBusy = false; }
    },
    async doCleanup() {
      this.cleanBusy = true; this.error = null;
      try {
        const r = await this.api('/api/cleanup/delete', { paths: this.cleanSel });
        this.clean = r; this.cleanSel = [];
        const f = Object.entries(r.failed || {});
        if (f.length) this.error = 'Could not delete ' + f.length + ': ' + f.map(([k, v]) => v).join('; ');
      } catch (e) { this.error = 'Cleanup failed: ' + e.message; }
      finally { this.cleanBusy = false; }
    },
    async loadFinished() {
      try { this.finished = await this.api('/api/finished'); } catch (e) { this.error = 'Could not load finished downloads: ' + e.message; }
    },
    /** Gives a throttled download the priority (the race's full rate); the one that had it becomes throttled. */
    async prioritize(d) {
      try {
        await this.api('/api/groups/' + d.groupId + '/candidates/' + d.hash + '/promote', {});
        this.downloads = await this.api('/api/downloads');
      } catch (e) { this.error = 'Priority failed: ' + e.message; }
    },
    async cancelDownload(hash) {
      try {
        this.downloads = await this.api('/api/downloads/' + hash + '/cancel', { deleteData: this.dlDeleteData });
        this.cancellingDl = null;
      } catch (e) { this.error = 'Cancel failed: ' + e.message; }
    },
    fmtSpeed(b) { return b ? this.fmtSize(b) + '/s' : '0'; },
    fmtEta(s) {
      if (s == null) return '';
      const h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60);
      return h ? h + 'h ' + m + 'm' : m ? m + 'm ' + (s % 60) + 's' : s + 's';
    },
    onTracker(t) {
      if (this.tab === 'groups') this.debounce();
      if (this.tab !== 'settings' || this.sub !== 'trackers') return;
      const i = this.trackers.findIndex(x => x.url === t.url);
      if (i >= 0) this.trackers[i] = { ...this.trackers[i], ...t };
      else this.loadTrackers();
    },
    async loadTrackers() {
      try { this.trackers = await this.api('/api/trackers'); } catch (e) { this.error = 'Could not load trackers: ' + e.message; }
    },
    isBlacklisted(name) { const n = String(name).toLowerCase(); return this.blacklist.some(b => b.toLowerCase() === n); },
    async loadBlacklist() {
      try { this.blacklist = await this.api('/api/indexers/blacklist'); }
      catch (e) { this.error = 'Could not load the blacklist: ' + e.message; }
    },
    async blacklistAdd(name) {
      name = String(name || '').trim();
      if (!name) return;
      this.error = null;
      try { this.blacklist = await this.api('/api/indexers/blacklist', { name }); this.blName = ''; }
      catch (e) { this.error = 'Could not blacklist: ' + e.message; }
    },
    async blacklistRemove(name) {
      this.error = null;
      try { this.blacklist = await this.api('/api/indexers/blacklist', { name }, 'DELETE'); }
      catch (e) { this.error = 'Could not remove: ' + e.message; }
    },
    async reloadIndexers() {
      this.reloading = true; this.reloadMsg = null; this.error = null;
      try { this.reloadMsg = (await this.api('/api/indexers/reload', {})).message; }
      catch (e) { this.error = 'Reload failed: ' + e.message; }
      finally { this.reloading = false; }
    },
    async recheckTrackers() {
      this.rechecking = true; this.recheckMsg = null; this.error = null;
      try {
        const r = await this.api('/api/trackers/recheck', {});
        this.trackers = r.trackers;
        this.recheckMsg = r.rechecked + ' tracker' + (r.rechecked === 1 ? '' : 's') + ' reset and queued for an immediate poll.';
      } catch (e) { this.error = 'Recheck failed: ' + e.message; }
      finally { this.rechecking = false; }
    },
    async enableTracker(url) {
      try { this.trackers = await this.api('/api/trackers/enable', { url }); } catch (e) { this.error = 'Enable failed: ' + e.message; }
    },
    applySettings(s) {
      this.settings = s;
      const f = {};
      for (const g of this.settingGroups) for (const x of g.fields) f[x.key] = x.type === 'bool' ? s[x.key] === 'true' : s[x.key];
      this.form = f;
    },
    changes() {
      const out = {};
      for (const g of this.settingGroups) for (const x of g.fields) {
        const v = this.form[x.key], old = this.settings[x.key];
        if (String(v) !== String(old)) out[x.key] = String(v);
      }
      return out;
    },
    dirty() { return Object.keys(this.changes()).length > 0; },
    async loadSettings() {
      try {
        this.applySettings(await this.api('/api/settings'));
        this.conn = await this.api('/api/connections');
      } catch (e) { this.error = 'Could not load settings: ' + e.message; }
    },
    async saveSettings() {
      this.saving = true; this.error = null; this.saved = false;
      try {
        this.applySettings(await this.api('/api/settings', this.changes()));
        this.conn = await this.api('/api/connections');
        this.saved = true;
      } catch (e) { this.error = 'Could not save settings: ' + e.message; }
      finally { this.saving = false; }
    },
    refresh() {
      if (this.tab === 'settings' && this.sub === 'trackers') return this.loadTrackers();
      if (this.tab !== 'groups') return;
      if (this.openGroup) this.loadDetail(this.openGroup.id);
      return this.loadGroups();
    },
    async loadGroups() {
      try { this.groups = await this.api('/api/groups'); } catch (e) { this.error = 'Could not load groups: ' + e.message; }
    },
    async loadDetail(id) {
      try { this.openGroup = await this.api('/api/groups/' + id); } catch (e) { this.error = e.message; }
    },
    async openDetail(id) { this.error = null; this.cancelling = null; await this.loadDetail(id); },
    closeDetail() { this.openGroup = null; this.cancelling = null; this.detail = null; this.error = null; this.loadGroups(); },
    showDetail(kind, key) { this.detail = { kind, key }; },
    pct(d) { return d.pieces ? Math.floor(100 * d.verified / d.pieces) : 0; },
    /** Non-zero candidate counts of a group, e.g. "1 downloaded, 2 ready of 9". */
    groupCounts(g) {
      const c = g.counts, parts = ['downloaded', 'failed', 'ready', 'alive', 'watching', 'rejected']
        .filter(k => c[k]).map(k => c[k] + ' ' + k);
      return (parts.length ? parts.join(', ') + ' of ' : '') + c.total + ' candidates';
    },
    async cancelGroup(id) {
      try {
        const g = await this.api('/api/groups/' + id + '/cancel', { deleteData: this.deleteData });
        if (this.openGroup) this.openGroup = g;
        this.cancelling = null; this.loadGroups();
      } catch (e) { this.error = 'Cancel failed: ' + e.message; }
    },
    /** Removes a complete group from the list; its finished files are moved to the completed folder first. */
    async removeGroup(id) {
      this.error = null;
      try {
        await this.api('/api/groups/' + id + '/remove', {});
        if (this.openGroup && this.openGroup.id === id) this.openGroup = null;
        this.loadGroups();
      } catch (e) { this.error = 'Remove failed: ' + e.message; }
    },
    askDelete(kind, ids) { this.error = null; this.delAsk = { kind, ids: [...ids], deleteData: false }; },
    async doDelete() {
      const { kind, ids, deleteData } = this.delAsk;
      this.delBusy = true;
      try {
        let failed = [];
        if (kind === 'group') {
          const r = await this.api('/api/groups/delete', { ids, deleteData });
          this.groups = r.groups; this.selGroups = [];
          if (this.openGroup && ids.includes(this.openGroup.id)) this.openGroup = null;
          failed = Object.entries(r.failed || {});
        } else if (kind === 'finished') {
          const hashes = ids.filter(i => !i.startsWith('yt:')), yts = ids.filter(i => i.startsWith('yt:')).map(i => i.slice(3));
          if (hashes.length) { const r = await this.api('/api/finished/delete', { hashes, deleteData }); this.finished = r.finished; failed.push(...Object.entries(r.failed || {})); }
          if (yts.length) { const r = await this.api('/api/ytdlp/downloads/delete', { ids: yts, deleteData }); this.applyYtDownloads(r); failed.push(...Object.entries(r.failed || {})); }
        } else {
          const hashes = ids.filter(i => !i.startsWith('yt:')), yts = ids.filter(i => i.startsWith('yt:')).map(i => i.slice(3));
          if (hashes.length) { const r = await this.api('/api/downloads/delete', { hashes, deleteData }); this.downloads = r.downloads; failed.push(...Object.entries(r.failed || {})); }
          if (yts.length) { const r = await this.api('/api/ytdlp/downloads/delete', { ids: yts, deleteData }); this.applyYtDownloads(r); failed.push(...Object.entries(r.failed || {})); }
          this.selDownloads = [];
        }
        if (failed.length) this.error = 'Could not delete ' + failed.length + ': ' + failed.map(([k, v]) => v).join('; ');
        this.delAsk = null;
      } catch (e) { this.error = 'Delete failed: ' + e.message; this.delAsk = null; }
      finally { this.delBusy = false; }
    },
    async clearTrackers() {
      this.clearing = true; this.recheckMsg = null; this.error = null;
      try {
        const r = await this.api('/api/trackers/clear', {});
        this.trackers = r.trackers;
        this.recheckMsg = r.cleared + ' unused tracker' + (r.cleared === 1 ? '' : 's') + ' cleared.';
      } catch (e) { this.error = 'Clear failed: ' + e.message; }
      finally { this.clearing = false; }
    },
    /** Starts "update" or "recheck" on every selected group that can take it (active, or without a working source). Fire and forget: the UI stays usable and the list refreshes as the groups report back. */
    bulkGroups(action) {
      this.error = null;
      const ok = g => (g.state === 'ACTIVE' || g.state === 'NO_WORKING_SOURCE') && !(action === 'update' && g.updating);
      const ids = this.groups.filter(g => this.selGroups.includes(g.id) && ok(g)).map(g => g.id);
      const skipped = this.selGroups.length - ids.length;
      if (skipped) this.error = skipped + ' selected group(s) skipped: not active' + (action === 'update' ? ' or already updating' : '') + '.';
      Promise.allSettled(ids.map(id => this.api('/api/groups/' + id + '/' + action, {}))).then(rs => {
        const bad = rs.find(r => r.status === 'rejected');
        if (bad) this.error = rs.filter(r => r.status === 'rejected').length + ' group(s) failed: ' + bad.reason.message;
        this.loadGroups();
      });
    },
    async updateGroup() {
      try { this.openGroup = await this.api('/api/groups/' + this.openGroup.id + '/update', {}); }
      catch (e) { this.error = e.message; }
    },
    async recheckGroup() {
      try { this.openGroup = await this.api('/api/groups/' + this.openGroup.id + '/recheck', {}); }
      catch (e) { this.error = e.message; }
    },
    async candidateAction(hash, action) {
      try { this.openGroup = await this.api('/api/groups/' + this.openGroup.id + '/candidates/' + hash + '/' + action, {}); }
      catch (e) { this.error = e.message; }
    },
    async createGroup() {
      const nm = this.nameAsk ? this.nameAsk.value.trim() : '';
      this.groupName = nm; this.renameFile = !!nm; this.nameAsk = null;
      this.creating = true; this.error = null;
      try {
        const sel = new Set(this.selected);
        const g = await this.api('/api/groups', {
          name: this.groupName.trim() || null, query: this.query.trim(), fileTypes: this.selectedTypes,
          minSize: this.size(this.minValue, this.minUnit), maxSize: this.size(this.maxValue, this.maxUnit),
          results: this.results.filter(r => sel.has(r.infoHash)),
          renameFile: this.renameFile,
        });
        this.warnings = g.skipped && g.skipped.length ? [g.skipped.length + ' hash(es) skipped (already watched or invalid).'] : [];
        this.selected = []; this.groupName = '';
        this.tab = 'groups'; this.openGroup = g;
      } catch (e) { this.error = 'Could not create group: ' + e.message; }
      finally { this.creating = false; }
    },
    fmtTime(ms) { return ms ? new Date(ms).toLocaleString() : ''; },
    async api(url, body, method) {
      const opts = body === undefined ? {} : {
        method: method || 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
      };
      const res = await fetch(url, opts);
      let data = null;
      try { data = await res.json(); } catch (_) { /* non-JSON */ }
      if (res.status === 401 && !url.startsWith('/api/auth/')) { location.reload(); throw new Error('Signed out'); }
      if (!res.ok) throw new Error((data && data.error) || ('HTTP ' + res.status));
      return data;
    },
    size(v, unit) {
      const n = parseFloat(v);
      return v === '' || v === null || isNaN(n) ? null : { value: n, unit };
    },
    async search() {
      this.loading = true; this.searchError = null;
      if (this.withVideos) { this.ytQuery = this.query.replace(/"/g, '').trim(); this.searchYt(); }
      try {
        const data = await this.api('/api/search', {
          query: this.query.trim(),
          fileTypes: this.selectedTypes,
          minSize: this.size(this.minValue, this.minUnit),
          maxSize: this.size(this.maxValue, this.maxUnit),
        });
        this.results = data.results || [];
        this.indexers = data.indexers || [];
        this.warnings = data.warnings || [];
        this.filtered = data.filtered || { quoted: 0, fileType: 0, size: 0 };
        this.total = data.total ?? this.results.length;
        this.selected = [];
        this.searched = true;
        this.saveSearch();
      } catch (e) {
        this.searchError = 'Search failed: ' + e.message;
      } finally { this.loading = false; }
    },
    clearSearch() {
      this.query = ''; this.results = []; this.warnings = []; this.total = 0; this.selected = [];
      this.filtered = { quoted: 0, fileType: 0, size: 0 }; this.searched = false; this.searchError = null;
      this.saveSearch();
    },
    clearYtSearch() { this.ytQuery = ''; this.ytResults = []; this.ytSearched = false; this.ytError = null; },
    pickImport() { this.$refs.importFile.value = ''; this.$refs.importFile.click(); },
    async onImportFile(ev) {
      const f = ev.target.files[0];
      if (!f) return;
      try { this.importData = JSON.parse(await f.text()); this.importText = ''; this.error = null; }
      catch (e) { this.importData = null; this.error = 'Not a valid JSON file: ' + e.message; }
    },
    async runImport() {
      this.importing = true;
      try { await this.api('/api/db/import', { confirm: 'import', data: this.importData }); }
      catch (e) { if (!(e instanceof TypeError)) { this.error = 'Import failed: ' + e.message; this.importing = false; return; } }
      this.importing = false; this.importData = null; this.stopped = true; this.live = false;
    },
    async shutdown() {
      try { await this.api('/api/shutdown', {}); } catch (e) { if (!(e instanceof TypeError)) { this.error = 'Shutdown failed: ' + e.message; return; } }
      this.stopped = true; this.live = false;
    },
    srcCount(r) { return r.source ? r.source.split(', ').filter(Boolean).length : 0; },
    setSort(k) {
      if (this.sortKey === k) this.sortDir = this.sortDir === 'asc' ? 'desc' : 'asc';
      else { this.sortKey = k; this.sortDir = k === 'name' ? 'asc' : 'desc'; }
    },
    sortMark(k) { return this.sortKey === k ? (this.sortDir === 'asc' ? ' ▲' : ' ▼') : ''; },
    saveSearch() {
      try {
        localStorage.setItem('torrentizer.search', JSON.stringify({
          query: this.query, selectedTypes: this.selectedTypes, minValue: this.minValue, minUnit: this.minUnit,
          maxValue: this.maxValue, maxUnit: this.maxUnit, sortKey: this.sortKey, sortDir: this.sortDir,
          results: this.results, indexers: this.indexers, warnings: this.warnings, total: this.total,
          filtered: this.filtered, searched: this.searched,
        }));
      } catch (_) { /* storage unavailable or full */ }
    },
    restoreSearch() {
      try {
        const s = JSON.parse(localStorage.getItem('torrentizer.search') || 'null');
        if (s) Object.assign(this, s);
      } catch (_) { /* ignore */ }
    },
    toggleAll(on) { this.selected = on ? this.results.map(r => r.infoHash) : []; },
    fmtSize(b) {
      if (b == null) return '';
      const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0, n = b;
      while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
      return (i ? n.toFixed(n >= 100 ? 0 : 1) : n) + ' ' + u[i];
    },
  },
}).mount('#app');
