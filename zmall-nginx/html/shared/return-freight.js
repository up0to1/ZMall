(function () {
  'use strict';
  const labels = {
    REQUESTED: '待店主确认', APPROVED: '已确认，全部实收并核验后自动转账',
    INSUFFICIENT: '商家余额不足，补足后自动重试', PAID: '已转入买家余额', DECLINED: '商家已拒绝，可重新申报或提交申诉'
  };
  Vue.component('return-freight', {
    props: { orderId: [String, Number], parcel: Object, merchant: Boolean, row: Object },
    data() {
      return { info: null, busy: false, input: '', error: '', confirming: false };
    },
    computed: {
      path() {
        return '/orders/' + (this.merchant ? 'merchant/' : '') + this.orderId + '/packages/'
          + this.parcel.id + '/returns/' + this.row.case_id + '/freight';
      },
      active() {
        return ['AWAITING_RECEIPT', 'PARTIALLY_RECEIVED', 'COMPLETED'].includes(this.row.status);
      },
      text() { return this.info ? labels[this.info.state] : ''; },
      total() { return this.info ? (this.info.amountMinor / 100).toFixed(2) : ''; }
    },
    watch: {
      'row.version': function () { this.load(); }
    },
    mounted() { this.load(); },
    methods: {
      async load() {
        if (!this.active) return;
        this.info = null;
        this.confirming = false;
        await this.send(null);
      },
      claim() {
        if (!/^(0|[1-9]\d{0,7})(\.\d{1,2})?$/.test(this.input)) {
          this.error = '请按元填写运费，最多两位小数';
          return;
        }
        const amountMinor = Math.round(Number(this.input) * 100);
        if (amountMinor <= 0 || amountMinor > 2147483647) {
          this.error = '请核对运费金额';
          return;
        }
        this.send({ amountMinor });
      },
      async send(form) {
        if (this.busy) return;
        const version = this.row.version;
        const path = this.path;
        this.busy = true;
        this.error = '';
        try {
          const api = this.merchant ? ZM.http : axios;
          const result = form ? await api.post(path, { ...form, version }) : await api.get(path);
          if (!result || !(result.state === 'NONE' || (Object.hasOwn(labels, result.state)
              && Number.isSafeInteger(result.amountMinor) && result.amountMinor > 0))) throw new Error();
          this.info = result;
          this.confirming = false;
        } catch (_) {
          this.info = null;
          this.error = '运费状态待核对，请刷新后再操作';
        } finally {
          this.busy = false;
          if (version !== this.row.version || path !== this.path) this.load();
        }
      }
    },
    template: `<section v-if="active" aria-label="回寄运费">
      <p v-if="error" role="alert">{{error}}</p>
      <p v-if="info && info.state!=='NONE'">回寄运费 ¥{{total}} · {{text}}</p>
      <form v-if="info && !merchant && ['NONE','DECLINED'].includes(info.state)" @submit.prevent="claim">
        <label>回寄运费（元） <input v-model.trim="input" inputmode="decimal" placeholder="按实际支付填写" required></label>
        <button type="submit" :disabled="busy">申报运费</button>
      </form>
      <template v-if="merchant && info && info.state==='REQUESTED'">
        <button v-if="!confirming" type="button" :disabled="busy" @click="confirming=true">核对运费</button>
        <div v-else>
          <p>确认后，本单全部实收并核验通过时，将自动从你的商家余额向买家支付 ¥{{total}}。</p>
          <button type="button" :disabled="busy" @click="send({accept:true,amountMinor:info.amountMinor})">确认承担 ¥{{total}}</button>
          <button type="button" :disabled="busy" @click="send({accept:false,amountMinor:info.amountMinor})">拒绝承担</button>
          <button type="button" :disabled="busy" @click="confirming=false">取消</button>
        </div>
      </template>
      <button v-if="error || (info && !['NONE','PAID'].includes(info.state))" type="button" :disabled="busy" @click="load">刷新运费</button>
    </section>`
  });
})();
