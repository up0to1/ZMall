(function () {
  const token = sessionStorage.getItem('zmall-platform-token');
  if (!token) { location.replace('login.html'); return; }
  const api = axios.create({baseURL: '/api/orders/admin/support',
    headers: {authorization: 'Bearer ' + token}, timeout: 15000});
  new Vue({
    el: '#app',
    data: {orderId: '', page: 1, busy: false, error: '', disputes: [], events: []},
    mounted() { this.load(); },
    methods: {
      roleLabel(role) {
        return ({BUYER: '买家', MERCHANT: '商家', PLATFORM: '平台'})[role] || role;
      },
      actionLabel(action) {
        return ({ship: '发货', confirm: '确认收货', transit: '运输中', 'out-for-delivery': '派送中',
          delivered: '签收', 'delivery-exception': '物流异常', return: '申请退货', 'cancel-return': '撤销退货',
          'approve-return': '通过退货', 'reject-return': '拒绝退货', refund: '退款',
          'dispute-open': '提交申诉', 'dispute-close': '处理申诉'})[action] || action;
      },
      fail(error) {
        const response = error.response;
        this.error = response && [401, 403].includes(response.status)
          ? '需要有效的平台管理员会话，请重新登录。'
          : (response && response.data && response.data.msg) || '请求失败，请稍后重试。';
      },
      async load() {
        if (this.busy) return;
        this.busy = true;
        this.error = '';
        try {
          const {data} = await api.get('', {params: {page: this.page, orderId: this.orderId || undefined}});
          this.disputes = data.disputes.map(dispute => ({...dispute, draft: ''}));
          this.events = data.events;
        } catch (error) {
          this.disputes = [];
          this.events = [];
          this.fail(error);
        } finally { this.busy = false; }
      },
      async resolve(dispute) {
        if (this.busy) return;
        this.busy = true;
        this.error = '';
        try {
          await api.put('/' + encodeURIComponent(dispute.id), {resolution: dispute.draft});
        } catch (error) {
          this.fail(error);
          return;
        } finally { this.busy = false; }
        await this.load();
      }
    }
  });
})();
