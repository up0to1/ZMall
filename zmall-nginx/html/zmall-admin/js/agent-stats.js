(function () {
  const token = sessionStorage.getItem('zmall-platform-token');
  if (!token) { location.replace('login.html'); return; }
  const api = axios.create({baseURL: '/api/v1/outfit/agent/platform-stats', timeout: 60000,
    headers: {authorization: 'Bearer ' + token}});
  const localDate = date => [date.getFullYear(), String(date.getMonth()+1).padStart(2,'0'), String(date.getDate()).padStart(2,'0')].join('-');
  const now = new Date(), earlier = new Date(now);
  earlier.setDate(earlier.getDate()-6);
  new Vue({el: '#app', data: {
    today: localDate(now), start: localDate(earlier), end: localDate(now),
    stats: null, evaluation: null, busy: false, evalBusy: false, error: '', evalError: '', denied: false
  }, mounted() { this.load(); }, methods: {
    callName(key) {
      return ({select:'选搭', reflect:'反思', repair:'修正', model:'模型轮次', re_search:'重新检索',
        get_item_details:'商品详情', call_price_balance:'价格核验', call_trending_styles:'流行趋势'})[key] || key;
    },
    percent(r) { return r.rate == null ? '暂无' : (r.rate * 100).toFixed(1) + '%'; },
    fraction(r) { return `${r.numerator} / ${r.denominator}`; },
    ratio(r) { return `${this.percent(r)}（${this.fraction(r)}）`; },
    latency(r) { return r.samples ? `${Math.round(r.averageMilliseconds)} ms（${r.samples} 样本）` : '暂无（0 样本）'; },
    display(value) { return JSON.stringify(value); },
    fail(e) {
      const status = e.response && e.response.status;
      if (status === 401 || status === 403) {
        this.denied = true; this.stats = null; this.evaluation = null;
        return '需要有效的平台管理员权限，请重新登录平台后台。';
      }
      const detail = e.response && e.response.data && e.response.data.detail;
      return typeof detail === 'string' ? detail : '读取失败，请稍后重试。';
    },
    async load() {
      if (this.busy) return;
      this.stats = null; this.error = ''; this.denied = false;
      if (!this.start || !this.end || this.start > this.end || this.end > this.today ||
          (Date.parse(this.end) - Date.parse(this.start)) / 86400000 >= 90) {
        this.error = '请选择有效日期，最多90天且不晚于今天。'; return;
      }
      this.busy = true;
      try {
        const result = await api.get('', {params: {start: this.start, end: this.end}});
        if (!this.denied) this.stats = result.data;
      } catch (e) { this.error = this.fail(e); }
      finally { this.busy = false; }
    },
    async evaluate() {
      if (this.evalBusy) return;
      this.evalBusy = true; this.evalError = ''; this.evaluation = null;
      try {
        const result = await api.get('/evaluation');
        if (!this.denied) this.evaluation = result.data;
      } catch (e) { this.evalError = this.fail(e); }
      finally { this.evalBusy = false; }
    }
  }});
})();
