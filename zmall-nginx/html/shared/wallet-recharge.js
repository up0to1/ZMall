(function (global) {
  'use strict';

  const PREFIX = 'zmall:wallet-recharge:';
  const AMBIGUOUS_CLIENT_ERRORS = new Set([408, 409, 425, 429]);

  function storageKey(userId) {
    const id = String(userId == null ? '' : userId);
    if (!/^[1-9]\d{0,19}$/.test(id)) throw new Error('充值账户无效');
    return PREFIX + id;
  }

  function read(userId) {
    const raw = global.localStorage.getItem(storageKey(userId));
    if (raw == null) return null;
    let attempt;
    try {
      attempt = JSON.parse(raw);
    } catch (_) {
      throw new Error('上次充值请求记录无法读取，请先核对钱包余额');
    }
    if (!attempt || !Number.isSafeInteger(attempt.amount) || attempt.amount <= 0
        || typeof attempt.key !== 'string' || !/^[A-Za-z0-9:_-]{1,80}$/.test(attempt.key)) {
      throw new Error('上次充值请求记录无效，请先核对钱包余额');
    }
    return attempt;
  }

  function createKey() {
    const random = global.crypto && typeof global.crypto.randomUUID === 'function'
      ? global.crypto.randomUUID()
      : Math.random().toString(36).slice(2, 14);
    return `wallet-${Date.now()}-${random}`;
  }

  function begin(userId, amount) {
    if (!Number.isSafeInteger(amount) || amount <= 0) throw new Error('充值金额无效');
    const pending = read(userId);
    if (pending) return pending;
    const attempt = { amount, key: createKey() };
    global.localStorage.setItem(storageKey(userId), JSON.stringify(attempt));
    return attempt;
  }

  function clear(userId, key) {
    const target = storageKey(userId);
    const pending = read(userId);
    if (pending && pending.key === key) global.localStorage.removeItem(target);
  }

  function releaseAfterDefinitiveFailure(userId, key, error) {
    const status = Number(error && error.response && error.response.status);
    if (Number.isInteger(status) && status >= 400 && status < 500
        && !AMBIGUOUS_CLIENT_ERRORS.has(status)) {
      clear(userId, key);
      return true;
    }
    return false;
  }

  global.ZMWalletRecharge = { begin, read, clear, releaseAfterDefinitiveFailure };
})(window);
