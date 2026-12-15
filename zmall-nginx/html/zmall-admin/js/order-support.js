(function () {
  const token = sessionStorage.getItem('zmall-platform-token');
  if (!token) { location.replace('login.html'); return; }
  const api = axios.create({baseURL: '/api/orders/admin/support',
    headers: {authorization: 'Bearer ' + token}, timeout: 15000});
  const inventory = axios.create({baseURL: '/api/orders/admin/return-inventory-reviews',
    headers: {authorization: 'Bearer ' + token}, timeout: 15000});
  const payments = axios.create({baseURL: '/api/orders/admin/return-payment-reviews',
    headers: {authorization: 'Bearer ' + token}, timeout: 20000});
  new Vue({
    el: '#app',
    data: {orderId: '', page: 1, busy: false, error: '', disputes: [], events: [],
      paymentsVisible: false, paymentsResolved: false, paymentCursors: ['0'], payments: [],
      paymentHasMore: false, paymentBusy: false, paymentNotice: '', paymentError: '',
      reviewsVisible: false, reviewsClosed: false, reviewCursors: ['0'], reviews: [],
      reviewHasMore: false, reviewBusy: false, reviewError: '', reviewNotice: ''},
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
      },
      async togglePayments() {
        this.paymentsVisible = !this.paymentsVisible;
        if (this.paymentsVisible) await this.loadPayments(this.paymentsResolved, this.paymentCursors);
      },
      async loadPayments(resolved, cursors, notice = '') {
        if (this.paymentBusy) return;
        this.paymentBusy = true;
        this.paymentError = '';
        this.paymentNotice = notice;
        try {
          const {data} = await payments.get('', {params: {after: cursors[cursors.length - 1], resolved}});
          this.payments = data.reviews.map(row => ({...row, draft: '', choice: ''}));
          this.paymentHasMore = data.has_more === true && this.payments.length > 0;
          this.paymentCursors = cursors;
          this.paymentsResolved = resolved;
        } catch (error) {
          this.payments = [];
          this.paymentHasMore = false;
          this.paymentError = [401, 403].includes(error.response?.status)
            ? '需要有效的平台管理员会话，请重新登录。' : '支付核实记录暂不可用，请刷新。';
        } finally { this.paymentBusy = false; }
      },
      async resolvePayment(row) {
        if (this.paymentBusy || this.paymentError || this.paymentsResolved || !row.draft.trim()
            || !['RESUME', 'CLOSE'].includes(row.choice)) return;
        this.paymentBusy = true;
        this.paymentNotice = '';
        try {
          const {data} = await payments.post('/' + encodeURIComponent(row.case_id) + '/resolve',
            {approved: true, decision: row.choice, note: row.draft.trim(), version: row.version});
          if (data?.recorded !== true) throw new Error('review_unconfirmed');
        } catch (error) {
          if (error.response?.data?.reason_code === 'RETURN_PAYMENT_UNVERIFIED') {
            this.paymentNotice = '支付或商品分摊凭证仍不足，申请保留在待核实列表。';
          } else this.paymentError = '处理结果未确认，请刷新核对待核实和处理记录。';
          return;
        } finally { this.paymentBusy = false; }
        await this.loadPayments(false, ['0'], row.choice === 'RESUME' ? '已交商家审核。' : '已结案，未退款。');
      },
      async toggleReviews() {
        this.reviewsVisible = !this.reviewsVisible;
        if (this.reviewsVisible) await this.loadReviews();
      },
      async reviewView(closed) {
        if (this.reviewBusy || this.reviewsClosed === closed) return;
        this.reviewsClosed = closed;
        this.reviewCursors = ['0'];
        this.reviewNotice = '';
        await this.loadReviews();
      },
      async reviewPage(next) {
        if (this.reviewBusy) return;
        if (next && this.reviewHasMore && this.reviews.length) {
          this.reviewCursors.push(this.reviews[this.reviews.length - 1].receipt_id);
        } else if (!next && this.reviewCursors.length > 1) {
          this.reviewCursors.pop();
        } else return;
        await this.loadReviews();
      },
      async loadReviews() {
        if (this.reviewBusy) return;
        this.reviewBusy = true;
        this.reviewError = '';
        try {
          const {data} = await inventory.get('', {params: {after: this.reviewCursors[this.reviewCursors.length - 1],
            closed: this.reviewsClosed}});
          this.reviews = data.reviews.map(row => ({...row, draft: ''}));
          this.reviewHasMore = data.has_more === true;
        } catch (error) {
          this.reviews = [];
          this.reviewHasMore = false;
          this.reviewError = [401, 403].includes(error.response?.status)
            ? '需要有效的平台管理员会话，请重新登录。' : '库存核对记录暂不可用，请刷新。';
        } finally { this.reviewBusy = false; }
      },
      async closeReview(row) {
        if (this.reviewBusy || this.reviewError || this.reviewsClosed || !row.draft.trim()) return;
        this.reviewBusy = true;
        this.reviewNotice = '';
        try {
          const {data} = await inventory.post('/' + encodeURIComponent(row.receipt_id) + '/close',
            {approved: true, note: row.draft.trim()});
          if (data?.recorded !== true) throw new Error('review_unconfirmed');
          this.reviewNotice = '已结案，未变更库存或退款记录。';
          this.reviewCursors = ['0'];
        } catch (_) {
          this.reviewError = '结案结果未确认，请刷新核对待结案和已结案记录。';
          return;
        } finally { this.reviewBusy = false; }
        await this.loadReviews();
      }
    }
  });
})();
