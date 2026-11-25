const { createApp } = Vue;

createApp({
  data() {
    return {
      tabs: [
        { id: 'search', label: 'Search' },
        { id: 'groups', label: 'Groups' },
        { id: 'downloads', label: 'Downloads' },
        { id: 'finished', label: 'Finished' },
        { id: 'trackers', label: 'Trackers' },
        { id: 'settings', label: 'Settings' },
      ],
      tab: 'search',
      query: '',
      fileTypes: [], selectedTypes: [],
      minValue: '', minUnit: 'MB', maxValue: '', maxUnit: 'GB',
      confirmingShutdown: false, shutdownText: '', stopped: false,
      sortKey: 'seeders', sortDir: 'desc',
      loading: false, searched: false, error: null, searchError: null,
      results: [], indexers: [], warnings: [], total: 0,
      reloading: false, reloadMsg: null,
      filtered: { quoted: 0, fileType: 0, size: 0 },
      selected: [], groupName: '', renameFile: true, creating: false,
      downloads: [], cancellingDl: null, dlDeleteData: false,
      finished: [],
      groups: [], openGroup: null, cancelling: null, deleteData: false, live: false,
      trackers: [],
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
    try {
      this.fileTypes = await this.api('/api/filetypes');
    } catch (e) { this.error = 'Could not load file types: ' + e.message; }
    this.connectEvents();
    this.loadGroups();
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
      if (this.detail) this.detail = null;
      else if (this.openGroup) this.closeDetail();
    });
  },
  watch: {
    sortKey() { this.saveSearch(); }, sortDir() { this.saveSearch(); },
    query() { this.saveSearch(); }, selectedTypes: { handler() { this.saveSearch(); }, deep: true },
    minValue() { this.saveSearch(); }, minUnit() { this.saveSearch(); },
    maxValue() { this.saveSearch(); }, maxUnit() { this.saveSearch(); },
    tab(t) {
      this.error = null; this.saved = false; this.detail = null;
      if (t === 'groups') this.refresh();
      if (t === 'downloads') this.loadDownloads();
      if (t === 'finished') this.loadFinished();
      if (t === 'trackers') this.loadTrackers();
      if (t === 'settings') this.loadSettings();
    },
  },
  methods: {
    connectEvents() {
      const es = new EventSource('/api/events');
      es.onopen = () => { this.live = true; this.refresh(); };
      es.onerror = () => { this.live = false; };
      for (const t of ['group', 'candidate']) es.addEventListener(t, () => this.debounce());
      es.addEventListener('tracker', ev => this.onTracker(JSON.parse(ev.data)));
      es.addEventListener('connections', ev => { this.conn = JSON.parse(ev.data); });
      es.addEventListener('settings', ev => { if (!this.dirty()) this.applySettings(JSON.parse(ev.data)); });
      es.addEventListener('download', ev => this.onDownload(JSON.parse(ev.data)));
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
      if (this.tab !== 'trackers') return;
      const i = this.trackers.findIndex(x => x.url === t.url);
      if (i >= 0) this.trackers[i] = { ...this.trackers[i], ...t };
      else this.loadTrackers();
    },
    async loadTrackers() {
      try { this.trackers = await this.api('/api/trackers'); } catch (e) { this.error = 'Could not load trackers: ' + e.message; }
    },
    async reloadIndexers() {
      this.reloading = true; this.reloadMsg = null; this.error = null;
      try { this.reloadMsg = (await this.api('/api/indexers/reload', {})).message; }
      catch (e) { this.error = 'Reload failed: ' + e.message; }
      finally { this.reloading = false; }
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
      if (this.tab === 'trackers') return this.loadTrackers();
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
    async candidateAction(hash, action) {
      try { this.openGroup = await this.api('/api/groups/' + this.openGroup.id + '/candidates/' + hash + '/' + action, {}); }
      catch (e) { this.error = e.message; }
    },
    async createGroup() {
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
    async api(url, body) {
      const opts = body === undefined ? {} : {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
      };
      const res = await fetch(url, opts);
      let data = null;
      try { data = await res.json(); } catch (_) { /* non-JSON */ }
      if (!res.ok) throw new Error((data && data.error) || ('HTTP ' + res.status));
      return data;
    },
    size(v, unit) {
      const n = parseFloat(v);
      return v === '' || v === null || isNaN(n) ? null : { value: n, unit };
    },
    async search() {
      this.loading = true; this.searchError = null;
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
