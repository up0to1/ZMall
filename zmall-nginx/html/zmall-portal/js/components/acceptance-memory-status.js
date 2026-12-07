/* Status of the independent background write for an already accepted outfit. */
Vue.component('acceptance-memory-status', {
  props: { taskId: { type: String, required: true } },
  data() { return { status: '', unavailable: false, busy: false, timer: null, version: 0 }; },
  watch: { taskId: { immediate: true, handler() {
    this.version++;
    clearTimeout(this.timer);
    this.status = '';
    this.unavailable = false;
    this.load(false);
  } } },
  beforeDestroy() { this.version++; clearTimeout(this.timer); },
  methods: {
    async load(retry) {
      if (!this.taskId) return;
      const version = this.version;
      const path = '/v1/outfit/agent/memory/' + encodeURIComponent(this.taskId);
      this.busy = true;
      try {
        const receipt = retry ? await axios.post(path + '/retry') : await axios.get(path);
        if (version !== this.version) return;
        this.status = receipt.memorySyncStatus;
        this.unavailable = false;
        if (this.status === 'pending') this.timer = setTimeout(() => this.load(false), 3000);
      } catch (error) {
        if (version !== this.version) return;
        this.unavailable = !(error.response && error.response.status === 404);
      } finally {
        if (version === this.version) this.busy = false;
      }
    },
  },
  template: `<div role="status" aria-live="polite">
    <template v-if="unavailable">暂时无法读取记忆同步状态。
      <button type="button" :disabled="busy" @click="load(false)">刷新状态</button></template>
    <span v-else-if="status === 'pending'">搭配记忆待同步</span>
    <span v-else-if="status === 'synced'">搭配记忆已同步</span>
    <template v-else-if="status === 'failed'">搭配记忆同步失败。
      <button type="button" :disabled="busy" @click="load(true)">重试同步</button></template>
  </div>`,
});


Vue.component('preference-memory-status', {
  data() { return { items: [], nextOffset: null, busy: false, unavailable: false, timer: null, disposed: false }; },
  mounted() { this.load(); },
  beforeDestroy() { this.disposed = true; clearTimeout(this.timer); },
  computed: {
    pending() { return this.items.filter(item => item.memorySyncStatus === 'pending'); },
    failed() { return this.items.filter(item => item.memorySyncStatus === 'failed'); },
    synced() { return this.items.some(item => item.memorySyncStatus === 'synced'); },
  },
  methods: {
    label(item) {
      const labels = { dislike_colors: '颜色', dislike_styles: '风格', like_styles: '风格', preferred_price_range: '预算' };
      return Array.from(new Set((item.fields || []).map(field => labels[field]).filter(Boolean))).join('、') || '长期偏好';
    },
    async load(more = false) {
      if (this.busy || this.disposed) return;
      clearTimeout(this.timer);
      this.busy = true;
      try {
        const offset = more ? this.nextOffset : 0;
        const response = await axios.get('/v1/outfit/agent/preference-memory?offset=' + (offset || 0));
        if (this.disposed) return;
        const merged = new Map(this.items.map(item => [item.operationId, item]));
        (response.items || []).forEach(item => merged.set(item.operationId, item));
        this.items = Array.from(merged.values()).sort((a, b) => b.createdAt.localeCompare(a.createdAt));
        if (more || this.nextOffset === null) this.nextOffset = response.nextOffset;
        this.unavailable = false;
      } catch (error) {
        if (this.disposed) return;
        this.unavailable = !(error.response && error.response.status === 401);
      } finally {
        if (!this.disposed) {
          this.busy = false;
          this.timer = setTimeout(() => this.load(), 5000);
        }
      }
    },
    async retry(item) {
      if (this.busy) return;
      this.busy = true;
      try {
        const receipt = await axios.post('/v1/outfit/agent/preference-memory/' + encodeURIComponent(item.operationId) + '/retry');
        Object.assign(item, receipt);
        this.unavailable = false;
      } catch (error) { this.unavailable = true; }
      finally { this.busy = false; }
    },
  },
  template: `<div role="status" aria-live="polite" class="ai-text-muted">
    <span v-if="unavailable">暂时无法读取偏好保存状态。<button type="button" :disabled="busy" @click="load()">刷新</button></span>
    <span v-if="pending.length">{{ pending.length }} 项长期偏好待同步。</span>
    <div v-for="item in failed" :key="item.operationId">{{ label(item) }}长期保存失败（{{ item.createdAt }}）。
      <button type="button" :disabled="busy" @click="retry(item)">重试保存</button></div>
    <span v-if="!pending.length && !failed.length && synced">最近的长期偏好已保存</span>
    <button v-if="nextOffset !== null" type="button" :disabled="busy" @click="load(true)">查看更多保存记录</button>
  </div>`,
});
