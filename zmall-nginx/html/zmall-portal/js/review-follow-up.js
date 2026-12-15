// The item page loads private targets only on request. Public comments remain anonymous.
Vue.component('review-follow-up', {
  props: { orderId: [String, Number], lines: Array, itemId: [String, Number] },
  data() { return { expanded: false, busy: false, mine: [], selected: null, content: '', message: '' }; },
  computed: {
    targets() { return this.itemId ? this.mine : (this.lines || []).filter(line => line.canFollowUp); }
  },
  methods: {
    async open() {
      if (this.busy) return;
      this.message = '';
      if (this.itemId) {
        if (!util.isLogin()) { location.href = './login.html'; return; }
        this.busy = true;
        try {
          const rows = await axios.get('/comments/mine/' + encodeURIComponent(this.itemId));
          if (!Array.isArray(rows)) throw new Error();
          this.mine = rows;
        } catch (_) { this.message = '可追评商品加载失败，请重试'; return; }
        finally { this.busy = false; }
      }
      if (!this.targets.length) { this.message = '暂无可追评的购买记录，每条初评可追加一次。'; return; }
      this.selected = this.targets[0].id;
      this.content = '';
      this.expanded = true;
    },
    async submit() {
      if (this.busy) return;
      const target = this.targets.find(row => String(row.id) === String(this.selected));
      const content = this.content.trim();
      if (!target || !content || content.length > 1024) { this.message = '请选择购买记录并填写 1 至 1024 字追评'; return; }
      this.busy = true;
      try {
        await axios.post('/comments/follow-up', { orderId: this.orderId || target.orderId, orderDetailId: target.id, content });
        this.expanded = false;
        this.message = '已提交追评';
        this.$emit('saved', target.id);
      } catch (error) {
        this.message = error.response && error.response.status === 409
          ? '该明细已无法追评，请刷新查看' : '追评结果暂未确认，请刷新查看或稍后重试';
      } finally { this.busy = false; }
    }
  },
  template: `
    <div v-if="itemId || targets.length || message" class="follow-up-box">
      <button v-if="!expanded && (itemId || targets.length)" type="button" :disabled="busy" @click="open">追加评价</button>
      <form v-if="expanded" @submit.prevent="submit">
        <label>选择已评价商品
          <select v-model="selected" :disabled="busy">
            <option v-for="target in targets" :key="target.id" :value="target.id">{{target.name}} · 明细 {{target.id}} {{target.reviewedAt}}</option>
          </select>
        </label>
        <label>追评内容（匿名展示，每条初评仅可追加一次）
          <textarea v-model="content" aria-label="追评内容" :disabled="busy" rows="3" maxlength="1024" placeholder="使用一段时间后，商品体验如何？"></textarea>
        </label>
        <button type="submit" :disabled="busy || !content.trim()">{{busy ? '提交中…' : '提交追评'}}</button>
        <button type="button" :disabled="busy" @click="expanded = false; message = ''">取消</button>
      </form>
      <span role="status">{{message}}</span>
    </div>`
});
