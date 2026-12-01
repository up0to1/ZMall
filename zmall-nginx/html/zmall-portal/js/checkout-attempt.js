(function (root, factory) {
  'use strict';
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.CheckoutAttempt = api;
}(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  'use strict';
  function decodeResponse(raw) {
    if (typeof raw !== 'string') return raw;
    const text = raw.trim();
    // Preserve a Java Long before Axios/JSON turns it into an imprecise JS number.
    return /^[1-9][0-9]*$/.test(text) ? text : JSON.parse(text);
  }
  function canonical(value) {
    if (Array.isArray(value)) return value.map(canonical);
    if (value && typeof value === 'object') {
      const result = {};
      Object.keys(value).sort().forEach(key => {
        if (value[key] !== undefined) result[key] = canonical(value[key]);
      });
      return result;
    }
    return value;
  }
  function create(options) {
    const user = String(options.userId || '');
    if (!/^[1-9][0-9]*$/.test(user)) throw new Error('请先登录，再提交订单');
    const slot = 'zmall.checkout-attempt.v1:' + user;
    let inFlight = null;
    function read() {
      const raw = options.storage.getItem(slot);
      if (!raw) return null;
      let saved;
      try { saved = JSON.parse(raw); } catch (_) { throw new Error('上一笔订单记录损坏，请先核对订单列表，不要重复下单'); }
      if (!saved || saved.user !== user || !/^checkout-[a-f0-9]{32}$/.test(saved.key)
          || typeof saved.body !== 'string' || !saved.payload || !Array.isArray(saved.payload.details)
          || JSON.stringify(canonical(saved.payload)) !== saved.body
          || (saved.orderId !== null && !/^[1-9][0-9]*$/.test(saved.orderId))) {
        throw new Error('上一笔订单记录不完整，请先核对订单列表');
      }
      return saved;
    }
    function write(saved) {
      options.storage.setItem(slot, JSON.stringify(saved));
      // A blocked storage write must not be followed by an unrepeatable network request.
      const check = read();
      if (!check || check.key !== saved.key || check.orderId !== saved.orderId) throw new Error('无法保存下单记录，请检查浏览器存储权限');
    }
    function prepare(form) {
      const payload = canonical(JSON.parse(JSON.stringify(form)));
      const body = JSON.stringify(payload);
      let saved = read();
      if (saved) {
        if (saved.body !== body) throw new Error('请先确认上一笔订单；可重试原提交，确认成功后再选择重新购买');
        return saved;
      }
      const bytes = new Uint8Array(16);
      if (!options.crypto || typeof options.crypto.getRandomValues !== 'function') throw new Error('浏览器不支持安全请求键，无法提交订单');
      options.crypto.getRandomValues(bytes);
      saved = {user, key:'checkout-' + Array.from(bytes, byte => byte.toString(16).padStart(2,'0')).join(''), body, payload, orderId:null, sent:false};
      write(saved);
      return saved;
    }
    async function send(saved) {
      if (saved.orderId) return saved.orderId;
      if (inFlight) return inFlight;
      // Persist BEFORE transport: a reload/crash during a request must count as an ambiguous prior send.
      // Old records without this field are conservatively treated as already sent.
      const previouslySent = saved.sent !== false;
      saved.sent = true; write(saved);
      inFlight = (async function () {
        try {
          // Yield before invoking transport so a synchronous throw cannot leave a stale inFlight promise.
          const response = await Promise.resolve().then(() => options.post(JSON.parse(saved.body), saved.key));
          const id = typeof response === 'number' && Number.isSafeInteger(response) ? String(response) : response;
          if (typeof id !== 'string' || !/^[1-9][0-9]*$/.test(id)) throw new Error('订单结果未确认，请用原请求重试');
          const current = read();
          if (!current || current.key !== saved.key) throw new Error('下单记录发生变化，请核对订单列表');
          saved.orderId = id; write(saved);
          return id;
        } catch (error) {
          // This code only means validation before any creation. All ambiguous outcomes retain the key.
          if (!previouslySent && error.response && error.response.status === 400 && error.response.data
              && error.response.data.errorCode === 'CHECKOUT_INVALID') options.storage.removeItem(slot);
          throw error;
        } finally { inFlight = null; }
      }());
      return inFlight;
    }
    return {
      current:read,
      submit:async function (form) { return send(prepare(form)); },
      retry:async function () { const saved=read(); if (!saved) throw new Error('没有待确认订单'); return send(saved); },
      beginNew:function () {
        const saved=read();
        if (inFlight || (saved && !saved.orderId)) throw new Error('请先确认上一笔订单，不要重复创建');
        options.storage.removeItem(slot);
      }
    };
  }
  return {create,decodeResponse};
}));
