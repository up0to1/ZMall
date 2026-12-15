(function () {
'use strict';
const states = { PENDING_APPROVAL:'待商家审核', AWAITING_WAYBILL:'待填写回寄运单', AWAITING_RECEIPT:'待商家确认实收',
  PARTIALLY_RECEIVED:'已收部分商品，其余待收', COMPLETED:'本次回寄已处理', CANCELLED:'已撤回',
  REJECTED:'未通过审核', NEEDS_REVIEW:'待平台核对' };
const editable = ['AWAITING_WAYBILL', 'AWAITING_RECEIPT'];
const canReceive = ['AWAITING_RECEIPT', 'PARTIALLY_RECEIVED'];
const withdrawable = ['PENDING_APPROVAL', 'AWAITING_WAYBILL', 'AWAITING_RECEIPT', 'NEEDS_REVIEW'];

Vue.component('store-return-cases', {
 props: { orderId: { type: [String, Number], required: true }, parcel: { type: Object, required: true }, merchant: Boolean },
 data() {
   return { expanded:false, loading:false, busy:false, overview:null, batches:null, truncated:false, draft:null,
     buyerRefunds:null, buyerRefundsTruncated:false,
     quantities:{}, reason:'', carrier:'', tracking:'', error:'', notice:'', attempt:null, checked:null, generation:0,
     explaining:null, explanation:'' };
 },
 beforeDestroy() { this.generation++; },
 methods: {
   client() { return this.merchant ? ZM.http : axios; },
   base() { return '/orders/merchant/' + encodeURIComponent(this.orderId) + '/packages/' + encodeURIComponent(this.parcel.id) + '/returns'; },
   buyer(command, query = '') { return this.client().post('/orders/returns' + query, Object.assign({ order_id:String(this.orderId),
     package_id:String(this.parcel.id) }, command)); },
   slot() { return 'zmall:return-receipt:' + this.orderId + ':' + this.parcel.id; },
   randomKey() { return Array.from(crypto.getRandomValues(new Uint8Array(16)), value => value.toString(16).padStart(2, '0')).join(''); },
   getAttempt() {
     try {
       const value = JSON.parse(sessionStorage.getItem(this.slot()));
       return value && typeof value.caseId === 'string' && /^[1-9][0-9]{0,18}$/.test(value.caseId)
         && typeof value.requestKey === 'string' && /^[A-Za-z0-9_.-]{8,80}$/.test(value.requestKey)
         ? { caseId:value.caseId, requestKey:value.requestKey } : null;
     } catch (_) { return null; }
   },
   clearAttempt() {
     try { sessionStorage.removeItem(this.slot()); } catch (_) {}
     this.attempt = null;
   },
   async toggle() {
     this.expanded = !this.expanded;
     if (!this.expanded) return;
     if (this.merchant && !this.attempt) this.attempt = this.getAttempt();
     await this.load();
   },
   async older(cases) {
     if (this.loading || this.busy || this.draft || this.explaining) return;
     const rows = cases ? this.overview?.return_cases : this.merchant ? this.batches : this.buyerRefunds;
     const id = cases ? 'case_id' : 'receipt_id';
     if (!rows?.length) return;
     const before = rows[rows.length - 1][id];
     const query = '?before=' + encodeURIComponent(before);
     const generation = ++this.generation;
     this.busy = true; this.error = '';
     try {
       const data = this.merchant ? await this.client().get(this.base() + (cases ? '' : '/receipts') + query)
         : await this.buyer({action:cases ? 'list' : 'refunds'}, query);
       if (generation !== this.generation) return;
       const next = data?.[cases ? 'return_cases' : this.merchant ? 'receipt_batches' : 'refund_batches'];
       if (!Array.isArray(next) || typeof data.truncated !== 'boolean' || (!next.length && data.truncated)
           || (!this.merchant && !cases && (data.order_id !== String(this.orderId) || data.package_id !== String(this.parcel.id)))) {
         throw new Error('invalid_history');
       }
       let cursor = before;
       for (const row of next) {
         const value = row[id];
         if (typeof value !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value)
             || value.length > cursor.length || (value.length === cursor.length && value >= cursor)) throw new Error('invalid_cursor');
         cursor = value;
       }
       rows.push(...next);
       if (cases) this.overview.truncated = data.truncated;
       else if (this.merchant) this.truncated = data.truncated;
       else this.buyerRefundsTruncated = data.truncated;
     } catch (_) {
       if (generation === this.generation) this.error = '暂时无法加载更早记录，请重试。';
     } finally { this.busy = false; }
   },
   async load() {
     const generation = ++this.generation;
     this.loading = true; this.error = '';
     const snapshot = this.merchant
       ? [this.client().get(this.base()), this.client().get(this.base() + '/receipts')]
       : [this.buyer({ action:'list' }), this.buyer({ action:'refunds' })];
     const [overview, batches] = await Promise.allSettled(snapshot);
     if (generation !== this.generation) return;
     this.overview = overview.status === 'fulfilled' && Array.isArray(overview.value?.return_cases)
       && Array.isArray(overview.value.available_lines) ? overview.value : null;
     if (this.merchant) {
       this.batches = batches.status === 'fulfilled' && Array.isArray(batches.value?.receipt_batches)
         ? batches.value.receipt_batches : null;
       this.truncated = !!(this.batches && batches.value.truncated);
     } else {
       const history = batches.status === 'fulfilled' ? batches.value : null;
       this.buyerRefunds = history?.order_id === String(this.orderId) && history.package_id === String(this.parcel.id)
         && Array.isArray(history.refund_batches) ? history.refund_batches : null;
       this.buyerRefundsTruncated = !!(this.buyerRefunds && history.truncated);
     }
     if (!this.overview || this.merchant && !this.batches) this.error = '部分售后状态暂不可用，请刷新核对。';
     if (this.attempt && this.batches && this.batches.some(row => row.case_id === this.attempt.caseId
         && row.request_key === this.attempt.requestKey && row.status === 'SETTLED')) this.clearAttempt();
     this.loading = false;
   },
   label(value) { return states[value] || '待核对'; },
   lineLabel(id) { return (this.parcel.items || []).find(item => String(item.id) === String(id))?.name || '订单商品 ' + id; },
   canEdit(value) { return editable.includes(value); },
   canWithdraw(value) { return withdrawable.includes(value); },
   canStartReceipt(row) {
     return this.merchant && !this.loading && !this.busy && !this.draft && !this.attempt && !this.explaining && this.overview &&
       this.batches && this.batches.every(batch => batch.status === 'SETTLED') && canReceive.includes(row.status);
   },
   startOpen() {
     if (this.merchant || this.busy || this.loading || !this.overview?.can_open) return;
     this.quantities = {}; this.reason = ''; this.draft = { kind:'open', key:this.randomKey() };
   },
   startWaybill(row) {
     if (this.merchant || this.busy || this.loading || !this.canEdit(row.status)) return;
     this.carrier = row.carrier || ''; this.tracking = row.tracking_number || ''; this.draft = { kind:'waybill', row };
   },
   startWithdraw(row) {
     if (!this.merchant && !this.busy && !this.loading && this.canWithdraw(row.status)) this.draft = { kind:'withdraw', row };
   },
   startDecision(row, accept) {
     if (this.merchant && !this.busy && !this.loading && row.status === 'PENDING_APPROVAL') this.draft = { kind:'decision', row, accept };
   },
   startReceipt(row) {
     if (!this.canStartReceipt(row)) return;
     this.quantities = {}; this.draft = { kind:'receipt', row };
   },
   startExplanation(batch) {
     if (!this.merchant || this.loading || this.busy || this.draft || batch.status !== 'SETTLED'
         || batch.inventory_review_status !== 'AWAITING_EXPLANATION') return;
     this.explaining = batch.receipt_id; this.explanation = ''; this.error = ''; this.notice = '';
   },
   async explain(batch) {
     if (!this.merchant || this.loading || this.busy || this.explaining !== batch.receipt_id || !this.explanation.trim()
         || batch.status !== 'SETTLED' || batch.inventory_review_status !== 'AWAITING_EXPLANATION') return;
     this.busy = true; this.error = ''; this.notice = '';
     try {
       const result = await this.client().post(this.base() + '/inventory-explanation',
         { receipt_id:batch.receipt_id, note:this.explanation.trim() });
       if (result?.recorded !== true) throw new Error('review_unconfirmed');
       this.notice = '说明已记录，不会再次退款或变更库存。';
       this.explaining = null; this.explanation = '';
       await this.load();
     } catch (_) {
       this.explaining = null;
       this.error = '提交结果未确认，请刷新回寄状态核对。';
     } finally { this.busy = false; }
   },
   lineOptions() {
     if (!this.draft) return [];
     if (this.draft.kind === 'open') return this.overview?.available_lines || [];
     if (this.draft.kind !== 'receipt') return [];
     return this.draft.row.lines.map(line => ({ order_detail_id:line.order_detail_id,
       title:this.lineLabel(line.order_detail_id), available_quantity:line.requested_quantity-line.received_quantity }))
       .filter(line => line.available_quantity > 0);
   },
   chosenLines() {
     const counts = this.lineOptions().map(line => ({ order_detail_id:line.order_detail_id,
       quantity:Number(this.quantities[line.order_detail_id] || 0), limit:line.available_quantity }));
     if (counts.some(line => !Number.isSafeInteger(line.quantity) || line.quantity < 0 || line.quantity > line.limit)) return [];
     return counts.filter(line => line.quantity > 0).map(line => ({ order_detail_id:line.order_detail_id, quantity:line.quantity }));
   },
   async submit() {
     if (!this.draft || this.busy || this.loading || !this.overview) return;
     const draft = this.draft;
     const target = draft.row ? { case_id:draft.row.case_id, version:draft.row.version } : {};
     let payload = Object.assign({ approved:true }, target);
     let run;
     if (draft.kind === 'receipt') {
       if (this.attempt || !this.batches || this.batches.some(row => row.status !== 'SETTLED')) return;
       const lines = this.chosenLines();
       if (!lines.length) { this.error = '请选择实际收到的商品和数量。'; return; }
       const attempt = { caseId:target.case_id, requestKey:this.randomKey() };
       try { sessionStorage.setItem(this.slot(), JSON.stringify(attempt)); }
       catch (_) { this.error = '无法保留本次实收批次，未提交。'; return; }
       this.attempt = attempt;
       payload = Object.assign(payload, { request_key:attempt.requestKey, lines });
       run = () => this.client().post(this.base() + '/receipt', payload);
     } else if (draft.kind === 'decision') {
       payload.accept = draft.accept;
       run = () => this.client().post(this.base() + '/decision', payload);
     } else {
       payload.action = draft.kind;
       if (draft.kind === 'open') {
         const lines = this.chosenLines();
         if (!this.reason.trim() || !lines.length) { this.error = '请填原因，并选择至少一件可退商品。'; return; }
         Object.assign(payload, { request_key:draft.key, reason:this.reason.trim(), lines });
       } else if (draft.kind === 'waybill') {
         if (!this.carrier.trim() || !this.tracking.trim()) { this.error = '请填写承运商和回寄运单号。'; return; }
         Object.assign(payload, { carrier:this.carrier.trim(), tracking_number:this.tracking.trim() });
       }
       run = () => this.buyer(payload);
     }
     this.busy = true; this.error = ''; this.notice = '';
     try {
       const result = await run();
       if (draft.kind === 'receipt') {
         if (!result.receipt) throw new Error('receipt_missing');
         this.checked = result.receipt;
         if (result.receipt.status === 'SETTLED') this.clearAttempt();
         this.notice = this.receiptLabel(result.receipt.status);
       } else {
         if (!result.return_case) throw new Error('return_case_missing');
         this.notice = '售后状态已更新。';
       }
       this.draft = null;
       await this.load();
       this.$emit('changed');
     } catch (_) {
       if (draft.kind === 'receipt') this.draft = null;
       this.error = draft.kind === 'receipt' ? '实收结果未确认，请核对原批次，不要再提交。' : '操作结果未确认，请刷新售后状态。';
     } finally { this.busy = false; }
   },
   async queryAttempt() {
     if (!this.attempt || this.busy) return;
     const attempt = this.attempt;
     this.busy = true; this.error = '';
     try {
       const result = await this.client().get(this.base() + '/' + encodeURIComponent(attempt.caseId)
         + '/receipt?request_key=' + encodeURIComponent(attempt.requestKey));
       if (!result.receipt) throw new Error('receipt_missing');
       this.checked = result.receipt;
       this.notice = this.receiptLabel(result.receipt.status);
       if (result.receipt.status === 'SETTLED') this.clearAttempt();
       await this.load();
     } catch (_) { this.error = '未能核对原批次。请保留该批次并联系平台，不要再提交。'; }
     finally { this.busy = false; }
   },
   receiptLabel(state) {
     return ({ SETTLED:'退款已确认', PENDING:'退款待核对', ROLLED_BACK:'本次退款未完成，请交由平台核对' })[state] || '退款待核对';
   },
   inventoryLabel(state) {
     return ({ WAITING:'库存待核验', QUEUED:'库存待回补', RESTORED:'库存已回补',
       NEEDS_REVIEW:'库存凭证待人工核对', CLOSED_NO_RESTOCK:'凭证缺失，不回补' })[state] || '库存待核验';
   },
   amount(value) { return '¥' + (value / 100).toFixed(2); },
 },
 template: `<section class="order-package-returns" aria-label="回寄售后">
  <button type="button" class="orders-button" :aria-expanded="expanded" @click="toggle">回寄售后</button>
  <div v-if="expanded" style="padding:8px 0">
   <p v-if="loading" role="status">正在读取回寄记录…</p>
   <p v-if="error" role="alert">{{error}}</p><p v-if="notice" role="status">{{notice}}</p>
   <template v-if="overview">
    <p v-if="!overview.return_cases.length">此包裹暂无回寄记录。</p>
    <div v-for="row in overview.return_cases" :key="row.case_id" style="border-top:1px solid #ddd;padding:8px 0">
     <strong>{{label(row.status)}}</strong> <small>售后单 {{row.case_id}}</small>
     <p>原因：{{row.reason}}</p>
     <p v-if="row.status==='NEEDS_REVIEW'">支付或商品分摊凭证待平台核实，暂不需要寄回商品。</p>
     <p v-if="row.closure_note">平台结案说明：{{row.closure_note}}</p>
     <p v-for="line in row.lines" :key="line.order_detail_id">{{lineLabel(line.order_detail_id)}}：申请 {{line.requested_quantity}} 件，已收 {{line.received_quantity}} 件</p>
     <p v-if="row.carrier">回寄：{{row.carrier}} {{row.tracking_number}}</p>
     <return-freight v-if="row.carrier" :order-id="orderId" :parcel="parcel" :merchant="merchant" :row="row"></return-freight>
     <template v-if="!draft && !explaining && !busy && !loading">
      <template v-if="merchant && row.status==='PENDING_APPROVAL'">
       <button type="button" @click="startDecision(row,true)">同意回寄</button> <button type="button" @click="startDecision(row,false)">拒绝回寄</button>
      </template>
      <button v-if="canStartReceipt(row)" type="button" @click="startReceipt(row)">登记本批实收</button>
      <button v-if="!merchant && canEdit(row.status)" type="button" @click="startWaybill(row)">{{row.carrier ? '修改运单' : '填写运单'}}</button>
      <button v-if="!merchant && canWithdraw(row.status)" type="button" @click="startWithdraw(row)">撤回回寄申请</button>
     </template>
    </div>
    <button v-if="overview.truncated" type="button" :disabled="loading || busy || !!draft || !!explaining" @click="older(true)">加载更早回寄记录</button>
    <button v-if="!merchant && overview.can_open && !draft" type="button" :disabled="loading || busy" @click="startOpen">申请回寄退货</button>
   </template>
   <div v-if="merchant && batches && batches.length">
    <strong>实收批次</strong>
    <div v-for="batch in batches" :key="batch.receipt_id">
     <p>批次 {{batch.receipt_id}}：{{receiptLabel(batch.status)}}
      <span v-if="batch.refunded_minor != null"> {{amount(batch.refunded_minor)}}；{{inventoryLabel(batch.inventory_status)}}</span>
     </p>
     <p v-if="batch.inventory_review_status==='AWAITING_PLATFORM'">待平台管理员结案</p>
     <p v-if="batch.inventory_explanation">商家说明：{{batch.inventory_explanation}}</p>
     <p v-if="batch.inventory_closure_note">结案说明：{{batch.inventory_closure_note}}</p>
     <button v-if="batch.inventory_review_status==='AWAITING_EXPLANATION' && !explaining && !draft"
         type="button" :disabled="busy || loading" @click="startExplanation(batch)">提交凭证缺失说明</button>
     <form v-if="explaining===batch.receipt_id && batch.inventory_review_status==='AWAITING_EXPLANATION'" @submit.prevent="explain(batch)">
      <fieldset :disabled="busy || loading">
       <label>凭证缺失说明 <textarea v-model.trim="explanation" maxlength="500" required></textarea></label>
       <p>只提交说明，不会再次退款或变更库存。请勿填写买家隐私信息。</p>
       <button type="submit" :disabled="!explanation">提交平台核对</button>
       <button type="button" @click="explaining=null">暂不提交</button>
      </fieldset>
     </form>
    </div>
    <button v-if="truncated" type="button" :disabled="loading || busy || !!draft || !!explaining" @click="older(false)">加载更早实收批次</button>
   </div>
   <section v-if="!merchant && !loading" aria-label="分批退款明细">
    <strong>分批退款明细</strong>
    <p v-if="buyerRefunds===null" role="status">退款明细暂不可用，请刷新核对。</p>
    <p v-else-if="!buyerRefunds.length">暂无分批退款记录。</p>
    <ul v-else>
     <li v-for="batch in buyerRefunds" :key="batch.receipt_id">
      批次 {{batch.receipt_id}}：{{receiptLabel(batch.status)}}
      <span v-if="batch.status==='SETTLED' && Number.isSafeInteger(batch.refunded_minor) && batch.refunded_minor>=0">
       {{amount(batch.refunded_minor)}}
      </span>
     </li>
    </ul>
    <button v-if="buyerRefundsTruncated" type="button" :disabled="loading || busy || !!draft" @click="older(false)">加载更早退款批次</button>
   </section>
   <p v-if="checked && checked.status!=='SETTLED'">原实收批次 {{checked.receipt_id}}：{{receiptLabel(checked.status)}}</p>
   <button v-if="merchant && attempt" type="button" :disabled="busy || loading" @click="queryAttempt">查询原实收批次</button>
   <form v-if="draft" @submit.prevent="submit">
    <fieldset :disabled="busy || loading">
     <template v-if="draft.kind==='open' || draft.kind==='receipt'">
      <div v-for="line in lineOptions()" :key="line.order_detail_id">
       <label>{{line.title}}（最多 {{line.available_quantity}} 件）
        <input v-model="quantities[line.order_detail_id]" type="number" min="0" :max="line.available_quantity" step="1">
       </label>
      </div>
      <label v-if="draft.kind==='open'">退货原因 <textarea v-model.trim="reason" maxlength="500" required></textarea></label>
      <p>{{draft.kind==='receipt' ? '仅登记本批实收数量。ZMall 按实收核算退款，库存另行核验。' : '经商家核实实收后，ZMall 才办理退款。'}}</p>
     </template>
     <template v-if="draft.kind==='waybill'">
      <label>承运商 <input v-model.trim="carrier" maxlength="100" required></label>
      <label>回寄运单号 <input v-model.trim="tracking" maxlength="80" required></label>
     </template>
     <p v-if="!merchant && (draft.kind==='open' || draft.kind==='waybill')">回寄运费须申报并确认，全部实收后按确认金额退至余额。</p>
     <p v-if="draft.kind==='decision'">{{draft.accept ? '同意后买家可填写回寄运单，此步不会退款。' : '确认拒绝这张回寄售后单？'}}</p>
     <p v-if="draft.kind==='withdraw'">确认撤回后，此回寄申请将停止处理。</p>
     <button type="submit">{{draft.kind==='receipt' ? '确认实收并处理退款' : '确认提交'}}</button>
     <button type="button" @click="draft=null">暂不提交</button>
    </fieldset>
   </form>
   <button type="button" :disabled="loading || busy" @click="load">刷新回寄状态</button>
  </div>
 </section>`
});
})();
