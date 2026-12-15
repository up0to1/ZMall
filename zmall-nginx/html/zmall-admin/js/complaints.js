(function () {
  'use strict';
  const token = sessionStorage.getItem('zmall-platform-token');
  if (!token) { location.replace('login.html'); return; }
  const api = axios.create({baseURL:'/api/orders/admin', headers:{authorization:'Bearer ' + token}, timeout:15000});
  new Vue({
    el:'#app',
    data:{
      audit:false, busy:false, error:'', page:1, rows:[], hasMore:false, query:{},
      filters:{orderId:'', merchantId:'', actorId:'', source:'', phase:'', kind:''},
      kinds:{complaint:'商家投诉', aftersales:'售后争议', delivery:'物流申诉'},
      phases:{OPEN:'待受理', REVIEW:'处理中', WAIT_BUYER:'待买家举证', WAIT_MERCHANT:'待商家说明', DECIDED:'待结案', CLOSED:'已结案'},
      sources:{PACKAGE:'包裹履约', COMPLAINT:'投诉与争议', RETURN_INVENTORY:'退货库存核对', RETURN_REVIEW:'售后支付核实',
        GOVERNANCE:'商家治理', SUPPLY:'采购补货', AGENT:'商家助手'},
      actions:{
        ACCEPT:'受理', ASK_BUYER:'要求买家举证', ASK_MERCHANT:'要求商家说明', EVIDENCE:'买家举证', REPLY:'商家说明',
        UPHOLD:'支持买家诉求', DISMISS:'驳回诉求', MEDIATE:'调解达成一致', CLOSE:'结案', RESUME:'恢复售后',
        SUBMIT:'申请入驻', WITHDRAW:'撤回申请', REJECT:'驳回申请', APPROVING:'开始审核', APPROVE:'通过审核',
        ACTIVE:'恢复经营', FROZEN:'冻结经营', DELETE_CHECK:'删除核验', DELETE:'删除店铺', DELETE_REFUSED:'拒绝删除', EDIT:'编辑店铺',
        POLICY_SET:'设置补货策略', PURCHASE_REGISTER:'登记采购', PURCHASE_CANCEL:'取消采购', RECEIPT_ALLOCATE:'分配入库',
        EXPLANATION:'提交库存说明', NO_RESTOCK:'确认不回补', 'purchase.register':'登记采购','purchase.cancel':'取消采购',
        'receipt.allocate':'分配入库','inventory.receive':'收货入库','inventory.adjust':'调整库存',
        ship:'发货',confirm:'确认收货',transit:'运输中','out-for-delivery':'派送中',delivered:'签收','delivery-exception':'物流异常',
        return:'申请退货','cancel-return':'撤销退货','approve-return':'通过退货','reject-return':'拒绝退货',refund:'退款',
        'dispute-open':'发起申诉或投诉','dispute-close':'申诉或投诉结案'
      },
      labels:{PENDING:'待处理',SUCCEEDED:'成功',REJECTED:'已拒绝',PENDING_APPROVAL:'待审核',AWAITING_WAYBILL:'待填写运单',
        AWAITING_RECEIPT:'待收货',PARTIALLY_RECEIVED:'部分收货',COMPLETED:'已完成',CANCELLED:'已撤销',NEEDS_REVIEW:'待核实'}
    },
    mounted() { this.search(); },
    methods:{
      money(value) { return (value/100).toFixed(2); },
      choices(phase) {
        if (phase==='OPEN') return ['ACCEPT'];
        if (phase==='DECIDED') return ['CLOSE'];
        return ['ASK_BUYER','ASK_MERCHANT','UPHOLD','DISMISS','MEDIATE'];
      },
      switchView(audit) {
        if (this.busy || audit===this.audit) return;
        this.audit=audit;
        this.rows=[];
        this.search();
      },
      search() {
        if (this.busy) return;
        const keys=['orderId','merchantId'].concat(this.audit ? ['actorId','source'] : ['phase','kind']);
        this.query={};
        for (const key of keys) if (this.filters[key]) this.query[key]=this.filters[key];
        this.load(1);
      },
      fail(error) {
        this.error=[401,403].includes(error.response?.status) ? '需要有效的平台管理员会话，请重新登录。'
          : error.response?.data?.msg || '请求结果未确认，请刷新后核对。';
      },
      async load(page) {
        if (this.busy) return;
        this.busy=true;
        this.error='';
        this.page=page;
        try {
          const {data}=await api.get(this.audit ? '/operation-audit' : '/complaints',{params:{...this.query,page}});
          this.rows=this.audit ? data.rows : data.rows.map(row => ({...row,action:this.choices(row.phase)[0],note:''}));
          this.hasMore=data.hasMore;
        } catch (error) {
          this.rows=[];
          this.hasMore=false;
          this.fail(error);
        } finally { this.busy=false; }
      },
      async act(row) {
        if (this.busy || !row.note || this.error) return;
        this.busy=true;
        try {
          await api.post('/complaints/' + encodeURIComponent(row.id) + '/actions',
            {action:row.action,note:row.note,revision:row.revision});
        } catch (error) {
          this.fail(error);
          return;
        } finally { this.busy=false; }
        await this.load(this.page);
      }
    }
  });
})();
