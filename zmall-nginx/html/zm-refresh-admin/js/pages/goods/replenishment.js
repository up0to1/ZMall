Vue.component('goods-replenishment-page', {
    template: `
    <div>
      <div class="page-card">
        <div class="page-header" style="display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap;">
          <div><h3>补货与采购</h3><p style="color:#666666;">补货量由 ZMall 根据 SKU 销量、现货、在途采购和策略计算。</p></div>
          <div><el-button size="small" @click="openPolicy(null)">默认策略</el-button>
            <el-button size="small" type="primary" @click="openPurchase(null)">登记采购</el-button>
            <el-button size="small" @click="loadAll" :loading="loading">刷新</el-button></div>
        </div>
        <el-alert v-if="salesQuality !== 'complete'" title="销量事实未完整核验，补货建议已阻断。" type="warning" :closable="false" show-icon style="margin-bottom:14px;"></el-alert>
        <el-table :data="items" v-loading="loading" size="small" border stripe>
          <el-table-column prop="product_name" label="商品" min-width="150" show-overflow-tooltip></el-table-column>
          <el-table-column prop="sku_name" label="SKU" min-width="120" show-overflow-tooltip></el-table-column>
          <el-table-column prop="sku_id" label="SKU ID" width="100"></el-table-column>
          <el-table-column prop="stock_qty" label="现货" width="70"></el-table-column>
          <el-table-column prop="sales_30d_qty" label="近30天销量" width="100"></el-table-column>
          <el-table-column prop="in_transit_qty" label="在途" width="70"></el-table-column>
          <el-table-column label="建议补货" width="120">
            <template slot-scope="s"><strong>{{s.row.recommended_qty}}</strong><div v-if="s.row.blocked_reasons.length" style="color:#333333;font-size:12px;">{{s.row.blocked_reasons.join('、')}}</div></template>
          </el-table-column>
          <el-table-column label="策略" min-width="145">
            <template slot-scope="s"><span v-if="s.row.policy">安全 {{s.row.policy.safety_stock_qty}} · 提前 {{s.row.policy.lead_time_days}} 天 · 覆盖 {{s.row.policy.target_coverage_days}} 天</span><span v-else>未配置</span></template>
          </el-table-column>
          <el-table-column label="操作" width="145" fixed="right">
            <template slot-scope="s"><el-button type="text" size="small" @click="openPolicy(s.row)">SKU策略</el-button><el-button type="text" size="small" @click="openPurchase(s.row)">登记采购</el-button></template>
          </el-table-column>
        </el-table>
      </div>
      <div class="page-card">
        <div class="page-header"><h3>采购单与收货分配</h3></div>
        <el-table :data="purchases" v-loading="loading" size="small" border stripe>
          <el-table-column prop="purchase_id" label="采购单" min-width="180" show-overflow-tooltip></el-table-column>
          <el-table-column prop="sku_id" label="SKU" width="85"></el-table-column>
          <el-table-column prop="ordered_qty" label="采购量" width="80"></el-table-column>
          <el-table-column prop="received_qty" label="已收" width="70"></el-table-column>
          <el-table-column prop="remaining_qty" label="待处理" width="80"></el-table-column>
          <el-table-column prop="eta_at" label="预计到货" min-width="150"></el-table-column>
          <el-table-column prop="status" label="状态" width="135"></el-table-column>
          <el-table-column label="操作" width="150" fixed="right"><template slot-scope="s">
            <el-button v-if="s.row.remaining_qty>0 && s.row.status!=='CANCELLED'" type="text" size="small" @click="openAllocation(s.row)">分配收货</el-button>
            <el-button v-if="s.row.remaining_qty>0 && s.row.status!=='CANCELLED'" type="text" size="small" :loading="cancelingPurchaseId===s.row.purchase_id" :disabled="!!cancelingPurchaseId" @click="cancelPurchase(s.row)">取消余量</el-button>
          </template></el-table-column>
        </el-table>
        <p v-if="!purchases.length && !loading" style="text-align:center;color:#666666;padding:14px;">暂无采购单</p>
      </div>
      <el-dialog title="补货策略" :visible.sync="policyVisible" width="460px">
        <p>{{policyLabel}}</p><el-form label-width="125px">
          <el-form-item label="安全库存"><el-input-number v-model="policyForm.safetyStockQty" :min="0" :max="100000000"></el-input-number></el-form-item>
          <el-form-item label="提前期（天）"><el-input-number v-model="policyForm.leadTimeDays" :min="0" :max="3650"></el-input-number></el-form-item>
          <el-form-item label="目标覆盖（天）"><el-input-number v-model="policyForm.targetCoverageDays" :min="1" :max="3650"></el-input-number></el-form-item>
        </el-form><span slot="footer"><el-button @click="policyVisible=false">取消</el-button><el-button type="primary" :loading="saving" @click="savePolicy">保存版本</el-button></span>
      </el-dialog>
      <el-dialog title="登记采购" :visible.sync="purchaseVisible" width="460px">
        <el-form label-width="110px">
          <el-form-item label="商品 SKU"><el-select v-model="purchaseForm.skuId" filterable style="width:100%;"><el-option v-for="s in items" :key="s.sku_id" :label="s.product_name+' / '+s.sku_name+' / '+s.sku_id" :value="Number(s.sku_id)"></el-option></el-select></el-form-item>
          <el-form-item label="采购数量"><el-input-number v-model="purchaseForm.orderedQty" :min="1" :max="100000000"></el-input-number></el-form-item>
          <el-form-item label="预计到货"><el-date-picker v-model="purchaseForm.etaAt" type="datetime" value-format="yyyy-MM-dd'T'HH:mm:ss" format="yyyy-MM-dd HH:mm:ss" style="width:100%;"></el-date-picker></el-form-item>
        </el-form><span slot="footer"><el-button @click="purchaseVisible=false">取消</el-button><el-button type="primary" :loading="saving" @click="registerPurchase">登记采购单</el-button></span>
      </el-dialog>
      <el-dialog title="分配已入库收货" :visible.sync="allocationVisible" width="500px">
        <p style="color:#666666;">{{allocationPurchase && allocationPurchase.purchase_id}} · SKU {{allocationPurchase && allocationPurchase.sku_id}}</p>
        <el-form label-width="105px"><el-form-item label="收货明细"><el-select v-model="allocationForm.receiptLineId" filterable style="width:100%;" placeholder="选择同 SKU 的已入库明细">
          <el-option v-for="r in matchingReceipts" :key="r.receipt_line_id" :label="r.receipt_key+' / 剩余 '+(r.quantity-r.allocated_qty)" :value="r.receipt_line_id"></el-option>
        </el-select></el-form-item><el-form-item label="分配数量"><el-input-number v-model="allocationForm.quantity" :min="1" :max="allocationMax"></el-input-number></el-form-item></el-form>
        <span slot="footer"><el-button @click="allocationVisible=false">取消</el-button><el-button type="primary" :loading="saving" :disabled="!allocationForm.receiptLineId || allocationMax<1" @click="allocateReceipt">确认分配</el-button></span>
      </el-dialog>
    </div>`,
    data() { return { loading:false, loadRequestVersion:0, saving:false, cancelingPurchaseId:null, items:[], purchases:[], receipts:[], salesQuality:'unknown', defaultPolicy:null,
      policyVisible:false, policyLabel:'', policyForm:{}, purchaseVisible:false, purchaseForm:{},
      purchaseRequestKey:null, purchaseRequestFingerprint:null,
      allocationVisible:false, allocationPurchase:null, allocationForm:{} }; },
    computed: {
      matchingReceipts() { const sku=this.allocationPurchase && String(this.allocationPurchase.sku_id); return this.receipts.filter(r=>String(r.sku_id)===sku && Number(r.quantity)>Number(r.allocated_qty)); },
      allocationMax() { const r=this.matchingReceipts.find(x=>x.receipt_line_id===this.allocationForm.receiptLineId); return r ? Math.max(0,Math.min(Number(r.quantity)-Number(r.allocated_qty),Number(this.allocationPurchase.remaining_qty))) : 0; }
    },
    mounted() { this.loadAll(); },
    methods: {
      key(prefix) { const id=window.crypto&&window.crypto.randomUUID?window.crypto.randomUUID():Date.now()+'-'+Math.random().toString(16).slice(2); return prefix+':'+id; },
      async loadAll() { const requestVersion=++this.loadRequestVersion; this.loading=true; try {
        const [o,p,r]=await Promise.all([ZM.http.get('/items/admin/replenishment/overview'),ZM.http.get('/items/admin/replenishment/purchases'),ZM.http.get('/items/admin/replenishment/receipts')]);
        if(requestVersion!==this.loadRequestVersion)return;
        this.items=Array.isArray(o&&o.items)?o.items:[]; this.salesQuality=o&&o.sales_quality||'unknown'; this.defaultPolicy=o&&o.default_policy||null;
        this.purchases=Array.isArray(p&&p.items)?p.items:[]; this.receipts=Array.isArray(r&&r.items)?r.items:[];
      } catch(e) { if(requestVersion!==this.loadRequestVersion)return;
        this.items=[]; this.purchases=[]; this.receipts=[]; this.salesQuality='unknown'; this.defaultPolicy=null;
        this.$message.error(e.response&&e.response.status===403?'当前账号无权读取补货数据':'补货数据加载失败');
      } finally { if(requestVersion===this.loadRequestVersion)this.loading=false; } },
      openPolicy(row) { const p=row?row.policy:this.defaultPolicy; this.policyLabel=row?(row.product_name+' / '+row.sku_name):'默认策略（应用于未设置 SKU 策略的规格）';
        this.policyForm={skuScopeId:row?Number(row.sku_id):0,safetyStockQty:p&&p.safety_stock_qty!=null?Number(p.safety_stock_qty):0,
          leadTimeDays:p&&p.lead_time_days!=null?Number(p.lead_time_days):0,targetCoverageDays:p&&p.target_coverage_days!=null?Number(p.target_coverage_days):30,
          expectedRevision:p&&p.revision!=null&&(!row||Number(p.sku_scope_id)===Number(row.sku_id))?Number(p.revision):0}; this.policyVisible=true; },
      async savePolicy() { if(this.saving)return; this.saving=true; try {
        await ZM.http.put('/items/admin/replenishment/policies',this.policyForm,{headers:{'Idempotency-Key':this.key('policy')}});
        this.$message.success('策略已保存并生成新版本'); this.policyVisible=false; await this.loadAll();
      } catch(e) { this.$message.error(e.response&&e.response.status===409?'策略版本已变化，请刷新后重试':'策略保存失败'); } finally { this.saving=false; } },
      openPurchase(row) { this.purchaseForm={skuId:row?Number(row.sku_id):(this.items.length?Number(this.items[0].sku_id):null),
        orderedQty:row&&Number(row.recommended_qty)>0?Number(row.recommended_qty):1,etaAt:''}; this.purchaseVisible=true; },
      async registerPurchase() { if(this.saving)return;
        const payload={skuId:Number(this.purchaseForm.skuId),orderedQty:Number(this.purchaseForm.orderedQty),etaAt:this.purchaseForm.etaAt};
        if(!Number.isSafeInteger(payload.skuId)||payload.skuId<=0||!Number.isSafeInteger(payload.orderedQty)||payload.orderedQty<=0||!payload.etaAt){this.$message.warning('请选择 SKU，并填写有效采购数量和预计到货时间');return;}
        const fingerprint=JSON.stringify(payload);
        if(!this.purchaseRequestKey||this.purchaseRequestFingerprint!==fingerprint){this.purchaseRequestKey=this.key('purchase');this.purchaseRequestFingerprint=fingerprint;}
        const operationKey=this.purchaseRequestKey;
        this.saving=true; try { await ZM.http.post('/items/admin/replenishment/purchases',payload,{headers:{'Idempotency-Key':operationKey}});
          this.purchaseRequestKey=null; this.purchaseRequestFingerprint=null;
          this.$message.success('采购单已登记'); this.purchaseVisible=false; await this.loadAll();
        } catch(e) { this.$message.error(e.response&&e.response.status===409?'采购状态已变化，请刷新后重试':'采购登记失败'); } finally { this.saving=false; } },
      async cancelPurchase(row) { if(this.cancelingPurchaseId)return; this.cancelingPurchaseId=row.purchase_id; try { await this.$confirm('取消尚未收货的采购数量？已入库库存不会回滚。','取消采购余量',{type:'warning'});
        await ZM.http.post('/items/admin/replenishment/purchases/'+encodeURIComponent(row.purchase_id)+'/cancel',{expectedRevision:Number(row.revision)},
          {headers:{'Idempotency-Key':this.key('cancel')}}); this.$message.success('采购余量已取消'); await this.loadAll();
        } catch(e) { if(e!=='cancel'&&e!=='close')this.$message.error(e.response&&e.response.status===409?'采购单版本已变化，请刷新':'取消采购失败'); } finally { this.cancelingPurchaseId=null; } },
      openAllocation(row) { this.allocationPurchase=row; this.allocationForm={receiptLineId:'',quantity:1}; this.allocationVisible=true; },
      async allocateReceipt() { if(this.saving)return; if(!this.allocationForm.receiptLineId){this.$message.warning('请选择已入库收货明细');return;}
        this.saving=true; try { await ZM.http.post('/items/admin/replenishment/receipt-allocations',{
          purchaseId:this.allocationPurchase.purchase_id,purchaseLineId:this.allocationPurchase.purchase_line_id,receiptLineId:this.allocationForm.receiptLineId,
          quantity:this.allocationForm.quantity,expectedPurchaseRevision:Number(this.allocationPurchase.revision)
        },{headers:{'Idempotency-Key':this.key('allocation')}}); this.$message.success('收货已关联采购单'); this.allocationVisible=false; await this.loadAll();
        } catch(e) { this.$message.error(e.response&&e.response.status===409?'采购或收货状态已变化，请刷新':'收货分配失败'); } finally { this.saving=false; } }
    }
});
