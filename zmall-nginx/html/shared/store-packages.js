(function () {
'use strict';
Vue.component('store-packages', {
 props: { orderId: [String, Number], merchant: Boolean },
 data: function () { return { packages: [], loading: false, busy: false, error: '', version: 0, forms: {} }; },
 watch: { orderId: { immediate: true, handler: function () { this.packages = []; this.forms = {}; this.load(); } } },
 methods: {
  base: function () { return '/orders/' + (this.merchant ? 'merchant/' : '') + encodeURIComponent(this.orderId) + '/packages'; },
  client: function () { return this.merchant ? ZM.http : axios; },
  load: async function () {
   var version = ++this.version; this.loading = true; this.error = '';
   try { var result = await this.client().get(this.base()); if (version === this.version) this.packages = Array.isArray(result) ? result : []; }
   catch (e) { if (version === this.version) this.error = '包裹加载失败，请重试'; }
   finally { if (version === this.version) this.loading = false; }
  },
  actions: function (p) {
   if (this.merchant) return p.status === 2 ? [['ship','发货']] : p.status === 7 ? [['approve-return','通过退货'],['reject-return','拒绝退货']] : [];
   return p.status === 2 ? [['refund','申请退款']] : p.status === 3 || p.status === 8 ? [['confirm','确认收货'],['return','申请退货']] : p.status === 7 ? [['cancel-return','取消退货']] : [];
  },
  form: function (p) { if (!this.forms[p.id]) this.$set(this.forms, p.id, {logisticsCompany:'', logisticsNumber:''}); return this.forms[p.id]; },
  act: async function (p, action) {
   if (this.busy || this.loading) return;
   var body = action === 'ship' ? this.form(p) : undefined;
   if (body && (!body.logisticsCompany.trim() || !body.logisticsNumber.trim())) { this.error = '请填写物流公司和物流单号'; return; }
   var version = this.version; var base = this.base(); this.busy = true; this.error = '';
   try { await this.client().put(base + '/' + encodeURIComponent(p.id) + '/' + action, body); if (version === this.version) { await this.load(); this.$emit('changed'); } }
   catch (e) { if (version === this.version) this.error = '操作失败，请核对包裹状态后重试'; }
   finally { this.busy = false; }
  }
 },
 template: `<section aria-label="店铺包裹" style="padding:12px;overflow-wrap:anywhere">
 <p v-if="loading" role="status">正在加载包裹…</p><p v-if="error" role="alert">{{error}} <button type="button" :disabled="loading || busy" @click="load">重新加载</button></p>
 <p v-if="!loading && !error && !packages.length">暂无包裹</p>
 <article v-for="p in packages" :key="p.id" style="border:1px solid #ddd;padding:12px;margin:8px 0">
 <strong>包裹 {{p.id}}</strong><p>状态：{{({1:'待付款',2:'待发货',3:'已发货',4:'已收货',5:'已退款',6:'已评价',7:'退货审核中',8:'退货被拒绝',9:'已关闭'})[p.status] || '待确认'}}</p>
 <p v-for="(item,index) in p.items" :key="index">{{item.name || item.itemName || '商品'}} × {{item.num}}</p>
 <p>实付 ￥{{((p.paidAmount || 0)/100).toFixed(2)}} · 已退 ￥{{((p.refundedAmount || 0)/100).toFixed(2)}}</p>
 <p>物流：{{p.logisticsCompany || '暂未发货'}} {{p.logisticsNumber || ''}}</p>
 <div v-if="merchant && p.status === 2"><label>物流公司 <input :disabled="busy" v-model="form(p).logisticsCompany"></label> <label>物流单号 <input :disabled="busy" v-model="form(p).logisticsNumber"></label></div>
 <button v-for="a in actions(p)" :key="a[0]" type="button" :disabled="busy || loading" @click="act(p,a[0])" style="margin:6px;padding:8px">{{a[1]}}</button>
 </article></section>`
});
})();
