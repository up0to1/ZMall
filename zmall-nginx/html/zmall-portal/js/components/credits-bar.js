/* ============================================================
 * CreditsBar 顶部余额展示组件（v3.1）
 *
 * 用法：
 *   <credits-bar :balance="creditsBalance"
 *                :expiring-soon="expiringSoon"
 *                :nearest-expiry="nearestExpiry"
 *                @recharge="showRechargeDialog = true">
 *   </credits-bar>
 *
 * 行为：
 *   - balance < 7：黄色高亮"余额不足，建议充值"
 *   - balance = 0：红色闪烁，强烈提示
 *   - expiringSoon > 0：橙色提示条"X credits 即将过期"
 * ============================================================ */
Vue.component('credits-bar', {
  props: {
    balance: { type: Number, default: 0 },
    expiringSoon: { type: Number, default: 0 },
    nearestExpiry: { type: String, default: '' },
    serviceAvailable: { type: Boolean, default: true },
    loading: { type: Boolean, default: false },
    error: { type: Boolean, default: false },
  },
  computed: {
    // M8 修复：优先用 serviceAvailable prop，兼容旧版 balance=-1 哨兵
    serviceUnavailable() { return !this.serviceAvailable || this.balance === -1; },
    displayBalance() { return this.serviceUnavailable ? 0 : this.balance; },
    balanceReady() { return !this.loading && !this.error && !this.serviceUnavailable; },
    balanceText() {
      if (this.loading) return '正在读取余额…';
      if (this.error) return '余额暂无法确认';
      return this.serviceUnavailable ? '余额：服务不可用' : ('余额：' + this.displayBalance + ' credits');
    },
    barClass() {
      if (this.loading || this.error) return '';
      if (this.serviceUnavailable) return 'low';
      if (this.balance === 0) return 'zero';
      if (this.balance < 7) return 'low';
      return '';
    },
    expiryText() {
      if (!this.expiringSoon || this.expiringSoon <= 0) return '';
      const dt = this.nearestExpiry ? new Date(this.nearestExpiry) : null;
      const dtStr = dt ? `${dt.getMonth() + 1}月${dt.getDate()}日` : '';
      return `${this.expiringSoon} credits 即将于 ${dtStr} 过期，请尽快使用`;
    },
  },
  template: `
    <div>
      <div class="expiring-tip" v-if="balanceReady && expiryText">{{ expiryText }}</div>
      <div class="credits-bar" :class="barClass" :aria-busy="loading ? 'true' : 'false'">
        <span class="credits-icon">💎</span>
        <span class="credits-text" role="status" aria-live="polite">{{ balanceText }}</span>
        <button v-if="error && !loading" type="button" class="btn-credits-retry" @click="$emit('retry')">重试读取余额</button>
        <button v-else-if="balanceReady" type="button" class="btn-recharge" @click="$emit('recharge')">充值</button>
        <span v-if="balanceReady" class="credits-tip">首充赠送 50 credits · 1 元 = 5 credits</span>
      </div>
    </div>
  `,
});
