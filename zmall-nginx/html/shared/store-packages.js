(function () {
'use strict';
Vue.component('store-packages', {
 props: { orderId: [String, Number], initialPackages: Array, merchant: Boolean, catalog: Object, returnCaseFlow: Boolean, reviews: { type: Array, default: function () { return []; } } },
 data: function () { return { packages: [], loading: false, busy: false, error: '', version: 0, forms: {}, supportForms: {} }; },
 watch: {
  orderId: { immediate: true, handler: function () {
   this.packages = []; this.forms = {}; this.supportForms = {};
   if (!this.useInitial(this.initialPackages)) this.load();
  } },
  initialPackages: function (parcels) { this.useInitial(parcels); }
 },
 methods: {
  useInitial: function (parcels) {
   if (!parcels || !parcels.length) return false;
   this.version++; this.loading = false; this.error = ''; this.packages = parcels;
   return true;
  },
  base: function () { return '/orders/' + (this.merchant ? 'merchant/' : '') + encodeURIComponent(this.orderId) + '/packages'; },
  client: function () { return this.merchant ? ZM.http : axios; },
  load: async function () {
   var version = ++this.version; this.loading = true; this.error = '';
   try { var result = await this.client().get(this.base()); if (version === this.version) this.packages = Array.isArray(result) ? result : []; }
   catch (e) { if (version === this.version) this.error = '包裹加载失败，请重试'; }
   finally { if (version === this.version) this.loading = false; }
  },
  reviewState: function (id) { var line = this.reviews.find(function (line) { return String(line.id) === String(id); }); return line && line.state; },
  statusLabel: function (status) {
   return ({1:'待付款',2:'待发货',3:'已发货',4:'已收货',5:'已退款',6:'已评价',7:'退货审核中',8:'退货被拒绝',9:'已关闭'})[status] || '待确认';
  },
  amount: function (value) { return ((value || 0)/100).toFixed(2); },
  usesReturnCases: function (p) { return p.returnCaseFlow === true || (p.returnCaseFlow !== false && this.returnCaseFlow); },
  returnCaseChanged: function () { if (this.merchant) { this.load(); this.$emit('changed'); } },
  actions: function (p) {
   if (this.merchant) return p.status === 2 ? [['ship','发货']] : p.status === 7 ? [['approve-return','通过退货'],['reject-return','拒绝退货']] : [];
   const caseFlow = p.returnCaseFlow === true || (p.returnCaseFlow !== false && this.returnCaseFlow);
   return p.status === 2 ? [['refund','申请退款']] : p.status === 3 || p.status === 8
     ? (caseFlow ? [['confirm','确认收货']] : [['confirm','确认收货'],['return','申请退货']])
     : p.status === 7 ? [['cancel-return','取消退货']] : [];
  },
  form: function (p) { if (!this.forms[p.id]) this.$set(this.forms, p.id, {logisticsCompany:'', logisticsNumber:''}); return this.forms[p.id]; },
  support: function (p) {
   if (!this.supportForms[p.id]) this.$set(this.supportForms, p.id, {kind:'delivery', description:'', evidence:'', status:'transit',
     complaint:'', proof:'', responses:{}});
   return this.supportForms[p.id];
  },
  eventLabel: function (action) {
   return ({ship:'商家已发货',transit:'运输中', 'out-for-delivery':'派送中', delivered:'商家登记已签收',
     'delivery-exception':'物流异常',confirm:'买家确认收货',return:'买家申请退货','cancel-return':'买家撤销退货',
     'reject-return':'商家拒绝退货',refund:'已退款','approve-return':'退货审核通过并退款',
     'dispute-open':'买家已提交申诉','dispute-close':'平台已处理申诉'})[action] || action;
  },
  disputeName: function (kind) { return ({delivery:'物流申诉',aftersales:'售后申诉',complaint:'商家投诉'})[kind]; },
  phaseName: function (d) {
   return ({OPEN:'处理中',REVIEW:'平台已受理',WAIT_BUYER:'待买家举证',WAIT_MERCHANT:'待商家说明',
      DECIDED:'平台已裁定',CLOSED:'已处理'})[d.phase || d.status];
  },
  stepName: function (action) {
   return ({ACCEPT:'平台受理',ASK_BUYER:'平台要求买家举证',ASK_MERCHANT:'平台要求商家说明',REPLY:'商家说明',
    EVIDENCE:'买家举证',UPHOLD:'支持买家诉求',DISMISS:'驳回诉求',MEDIATE:'双方调解',CLOSE:'平台结案'})[action] || action;
  },
  sendSupport: async function (p, mode, dispute) {
   if (this.busy || this.loading) return;
   const draft = this.support(p);
   const url = this.base() + '/' + encodeURIComponent(p.id);
   this.busy = true; this.error = '';
   try {
    if (mode === 'respond') {
     const note = draft.responses[dispute.id];
     await this.client().post(url + '/disputes/' + encodeURIComponent(dispute.id) + (this.merchant ? '/reply' : '/evidence'),
       {revision:dispute.revision, note:note});
     this.$delete(draft.responses,dispute.id);
    } else if (mode === 'complaint') {
     await this.client().post(url + '/disputes', {kind:'complaint', description:draft.complaint, evidence:draft.proof});
     draft.complaint = ''; draft.proof = '';
    } else if (this.merchant) await this.client().post(url + '/tracking?status=' + encodeURIComponent(draft.status));
    else {
     await this.client().post(url + '/disputes', {kind:draft.kind, description:draft.description, evidence:draft.evidence});
     draft.description = ''; draft.evidence = '';
    }
    await this.load();
    // Supplementary material does not change order totals. Keep the open thread and its scroll position.
    if (mode !== 'respond') this.$emit('changed');
   } catch (e) {
    this.error = e.response && e.response.data && e.response.data.msg || '提交失败，请检查包裹状态后重试';
   } finally { this.busy = false; }
  },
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
 template: `<section aria-label="店铺包裹" class="order-packages" :style="merchant ? 'padding:12px;overflow-wrap:anywhere' : null">
 <p v-if="loading" role="status">正在加载包裹…</p><p v-if="error" role="alert">{{error}} <button type="button" :disabled="loading || busy" @click="load">重新加载</button></p>
 <p v-if="!loading && !error && !packages.length">暂无包裹</p>
 <article v-for="p in packages" :key="p.id" class="order-package" :style="merchant ? 'border:1px solid #ddd;padding:12px;margin:8px 0' : null">
 <template v-if="merchant">
 <strong>包裹 {{p.id}}</strong><p>状态：{{statusLabel(p.status)}}</p>
 <p v-for="(item,index) in p.items" :key="index">{{item.name || item.itemName || '商品'}} × {{item.num}}</p>
 <p>实付 ￥{{amount(p.paidAmount)}} · 已退 ￥{{amount(p.refundedAmount)}}</p>
 <p>物流：{{p.logisticsCompany || '暂未发货'}} {{p.logisticsNumber || ''}}</p>
 <div v-if="merchant && p.status === 2"><label>物流公司 <input :disabled="busy" v-model="form(p).logisticsCompany"></label> <label>物流单号 <input :disabled="busy" v-model="form(p).logisticsNumber"></label></div>
 </template>
 <template v-else>
   <div class="order-package-head"><h3>包裹 {{p.id}}</h3><span>状态：{{statusLabel(p.status)}}</span></div>
   <ul class="order-package-items">
     <li v-for="(item,index) in p.items" :key="item.id || index">
       <order-product v-if="catalog" :item="item" :catalog="catalog"></order-product>
       <span v-else>{{item.name || item.itemName || '商品'}}</span>
       <span class="orders-line-quantity" v-if="item.num != null">× {{item.num}}</span>
       <button type="button" v-if="reviewState(item.id)==='AVAILABLE'" class="orders-button orders-review-action" @click="$emit('review', item.id)">评价商品</button>
       <span v-else-if="reviewState(item.id)==='REVIEWED'" class="review-state orders-review-action">已评价</span>
     </li>
   </ul>
   <dl class="order-package-facts">
     <div><dt>实付</dt><dd>¥{{amount(p.paidAmount)}}</dd></div>
     <div><dt>已退</dt><dd>¥{{amount(p.refundedAmount)}}</dd></div>
     <div class="order-package-logistics"><dt>物流</dt><dd>{{p.logisticsCompany || '暂无物流信息'}} <span v-if="p.logisticsNumber">{{p.logisticsNumber}}</span></dd></div>
   </dl>
 </template>
 <details v-if="p.events && p.events.length" class="order-package-logistics">
   <summary>物流与售后时间线</summary>
   <ol><li v-for="(event,index) in p.events" :key="index">{{eventLabel(event.action)}} · {{event.createdAt}}</li></ol>
 </details>
 <details v-for="d in p.disputes" :key="d.kind" style="overflow-wrap:anywhere">
   <summary>{{disputeName(d.kind)}}：{{phaseName(d)}}</summary>
   <p>{{d.description}}</p>
   <p v-if="!merchant && d.evidence">凭证说明 · {{d.evidence}}</p>
   <ol><li v-for="s in d.steps" :key="s.revision">{{stepName(s.action)}} · {{s.createdAt}}<br>{{s.note || '凭证仅平台可见'}}</li></ol>
   <p v-if="d.resolution && !(d.steps || []).length">处理结果 · {{d.resolution}}</p>
   <form v-if="d.id && d.status==='OPEN' && d.phase!=='DECIDED'" @submit.prevent="sendSupport(p,'respond',d)">
     <label>{{merchant?'商家说明':'补充证据（仅平台可见）'}}
       <textarea v-model.trim="support(p).responses[d.id]" maxlength="500" required></textarea>
     </label>
     <button type="submit" :disabled="busy || loading">{{merchant?'提交说明':'提交证据'}}</button>
   </form>
 </details>
 <details v-if="!merchant && ![1,9].includes(p.status) && !(p.disputes || []).some(d => d.kind==='complaint')">
   <summary>投诉商家</summary>
   <form @submit.prevent="sendSupport(p,'complaint')">
     <label>投诉内容与诉求（商家可见）<textarea v-model.trim="support(p).complaint" maxlength="500" required></textarea></label>
     <label>投诉凭证（仅平台可见）<input v-model.trim="support(p).proof" maxlength="500"></label>
     <button type="submit" :disabled="busy || loading">提交投诉</button>
   </form>
 </details>
 <details v-if="merchant ? [3,4,6,7,8].includes(p.status) : ![1,9].includes(p.status)">
   <summary>{{merchant ? '登记物流轨迹' : '提交物流或售后申诉'}}</summary>
   <form @submit.prevent="sendSupport(p)">
    <label v-if="merchant">物流状态
     <select v-model="support(p).status"><option v-for="s in ['transit','out-for-delivery','delivered','delivery-exception']" :key="s" :value="s">{{eventLabel(s)}}</option></select>
    </label>
    <template v-else>
     <label>类型 <select v-model="support(p).kind"><option value="delivery">物流异常</option><option value="aftersales">售后争议</option></select></label>
     <label>问题说明 <textarea v-model.trim="support(p).description" maxlength="500" required></textarea></label>
     <label>凭证说明 <input aria-label="凭证说明" v-model.trim="support(p).evidence" maxlength="500" placeholder="例如运单号或退货凭证编号"></label>
    </template>
    <button type="submit" :disabled="busy || loading">提交</button>
   </form>
 </details>
 <div v-if="actions(p).length" class="order-package-actions">
   <button v-for="a in actions(p)" :key="a[0]" :class="merchant ? null : 'orders-button'" type="button" :disabled="busy || loading" @click="act(p,a[0])" :style="merchant ? 'margin:6px;padding:8px' : null">{{a[1]}}</button>
 </div>
 <store-return-cases v-if="usesReturnCases(p) && [3,4,5,6,8].includes(p.status)"
   :order-id="orderId" :parcel="p" :merchant="merchant" @changed="returnCaseChanged"></store-return-cases>
 </article></section>`
});
})();
