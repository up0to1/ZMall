/* Progressive UI enhancements only: no API, auth, storage, or business state changes. */
(function () {
  'use strict';
  var activeDialog = null;
  var dialogOpeners = new WeakMap();
  function closeHeaderMenus() {
    document.querySelectorAll('.zm-header .zm-more[open]').forEach(function (menu) {
      menu.removeAttribute('open');
    });
  }
  document.addEventListener('click', function (event) {
    if (activeDialog) return;
    document.querySelectorAll('.zm-header .zm-more[open]').forEach(function (menu) {
      if (!menu.contains(event.target)) menu.removeAttribute('open');
    });
  });
  function visible(node) { return !!(node && node.getClientRects().length && getComputedStyle(node).visibility !== 'hidden'); }
  function focusable(dialog) {
    return Array.from(dialog.querySelectorAll('a[href], button:not(:disabled), input:not(:disabled):not([type=hidden]), select:not(:disabled), textarea:not(:disabled), [tabindex]:not([tabindex="-1"])')).filter(function (node) { return visible(node) && node.getAttribute('aria-disabled') !== 'true'; });
  }
  function closeDialog(dialog) {
    var buttons = Array.from(dialog.querySelectorAll('button, a, [role=button]'));
    var close = buttons.find(function (node) { return visible(node) && (node.matches('.modal-close, .btn-cancel, .zm-preview-close') || /^(关闭|取消|返回)$/.test(node.textContent.trim())); });
    if (close) close.click();
    else dialog.click();
  }
  function updateDialogFocus() {
    var dialogs = Array.from(document.querySelectorAll('.modal-mask, .addr-modal-mask, .result-mask')).filter(visible);
    var next = dialogs.length ? dialogs[dialogs.length - 1] : null;
    if (next === activeDialog) return;
    var previous = activeDialog;
    activeDialog = next;
    if (next) {
      if (!dialogOpeners.has(next)) dialogOpeners.set(next, document.activeElement);
      var target = focusable(next)[0] || next.querySelector('[role=dialog]') || next;
      if (!target.hasAttribute('tabindex') && target === next) target.setAttribute('tabindex', '-1');
      target.focus({preventScroll: true});
    } else if (previous) {
      var opener = dialogOpeners.get(previous);
      if (opener && opener.isConnected && visible(opener)) opener.focus({preventScroll: true});
    }
  }
  document.addEventListener('keydown', function (event) {
    if (event.key === 'Escape' && !activeDialog) {
      var menu = document.querySelector('.zm-header .zm-more[open]');
      if (menu) { menu.removeAttribute('open'); menu.querySelector('summary').focus(); event.preventDefault(); }
      return;
    }
    if (!activeDialog) return;
    if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); closeDialog(activeDialog); return; }
    if (event.key !== 'Tab') return;
    var targets = focusable(activeDialog);
    if (!targets.length) { event.preventDefault(); return; }
    var first = targets[0], last = targets[targets.length - 1];
    if (event.shiftKey && (document.activeElement === first || !activeDialog.contains(document.activeElement))) { event.preventDefault(); last.focus(); }
    else if (!event.shiftKey && (document.activeElement === last || !activeDialog.contains(document.activeElement))) { event.preventDefault(); first.focus(); }
  }, true);
  document.addEventListener('focusin', function (event) {
    if (!activeDialog && !event.target.closest('.zm-header')) closeHeaderMenus();
    if (activeDialog && !activeDialog.contains(event.target)) {
      var target = focusable(activeDialog)[0] || activeDialog;
      target.focus({preventScroll: true});
    }
  });
  function enhance() {
    var main = document.getElementById('zm-main');
    if (!main) {
      main = document.querySelector('.ai-container, .detail-container, .cart.py-container, .zm-search-page, .profile-page, .order-page, .coupon-center, .follow-page, .history-container, .trash-page, .seckill-page, .loginArea, .orderInfo, .checkout, .pay-main');
      if (main) { main.id = 'zm-main'; main.setAttribute('tabindex', '-1'); main.setAttribute('role', 'main'); }
    }
    if (!document.querySelector('.zm-footer')) {
      var footer = document.createElement('footer');
      footer.className = 'zm-footer';
      footer.innerHTML = '<div class="zm-shell zm-footer-inner"><p>服装与日常穿搭</p></div>';
      document.body.appendChild(footer);
    }
    document.querySelectorAll('.chip, .photo-option, .wardrobe-tab, .tabs .tab, .outfit-tab, .collapse-header, .photo-uploader, .picker-item, .model-card, .profile-card, .filter-item, .buy-btn, .carousel-thumbs .thumb, img[style*="zoom-in"]').forEach(function (node) {
      if (/^(BUTTON|A|INPUT|LABEL)$/.test(node.tagName)) return;
      if (node.querySelector('a[href], button, input, select, textarea, [tabindex]')) {
        if (node.hasAttribute('data-zm-keyboard')) { node.removeAttribute('tabindex'); node.removeAttribute('role'); node.removeAttribute('aria-pressed'); }
        return;
      }
      if (!node.hasAttribute('data-zm-keyboard')) {
        node.setAttribute('data-zm-keyboard', 'true');
        node.setAttribute('tabindex', '0');
        node.setAttribute('role', 'button');
        node.addEventListener('keydown', function (event) {
          if (event.target !== node || (event.key !== 'Enter' && event.key !== ' ')) return;
          if (node.classList.contains('disabled') || node.getAttribute('aria-disabled') === 'true') return;
          event.preventDefault(); node.click();
        });
      }
      if (node.matches('.chip, .photo-option, .wardrobe-tab, .tabs .tab, .outfit-tab, .model-card, .profile-card, .picker-item, .thumb')) {
        node.setAttribute('aria-pressed', node.classList.contains('active') || node.classList.contains('selected') ? 'true' : 'false');
      }
      if (node.matches('.collapse-header')) node.setAttribute('aria-expanded', node.classList.contains('expanded') ? 'true' : 'false');
    });
    document.querySelectorAll('input:not([type=hidden]), select, textarea').forEach(function (input) {
      if (input.hasAttribute('aria-label') || input.hasAttribute('aria-labelledby')) return;
      if (input.id && document.querySelector('label[for="' + input.id + '"]')) return;
      var group = input.closest('.form-group, .input-prepend, .detail-spec');
      var label = group && group.querySelector('.form-label, label');
      var name = label ? label.textContent.trim() : (input.getAttribute('placeholder') || input.getAttribute('title'));
      if (name) input.setAttribute('aria-label', name);
    });
    document.querySelectorAll('.modal-mask, .addr-modal-mask, .result-mask').forEach(function (node) {
      var box = node.querySelector('.modal-box, .addr-modal, .result-box') || node;
      box.setAttribute('role', 'dialog'); box.setAttribute('aria-modal', 'true'); box.setAttribute('tabindex', '-1');
      var title = box.querySelector('h3, h2');
      box.setAttribute('aria-label', title ? title.textContent.trim() : (box.querySelector('img') ? '图片预览' : '对话框'));
      if (box === node && node.querySelector('img') && !node.querySelector('.zm-preview-close')) {
        var close = document.createElement('button'); close.type = 'button'; close.className = 'zm-preview-close'; close.textContent = '关闭预览';
        close.addEventListener('click', function (event) { event.stopPropagation(); node.click(); }); node.appendChild(close);
      }
    });
    updateDialogFocus();
  }
  var pending = false;
  function schedule() {
    if (pending) return;
    pending = true;
    requestAnimationFrame(function () { pending = false; enhance(); });
  }
  function start() {
    enhance();
    new MutationObserver(schedule).observe(document.body, {childList: true, subtree: true, attributes: true, attributeFilter: ['class']});
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
