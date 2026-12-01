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
