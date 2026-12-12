(function () {
  'use strict';

  function deletedSnapshot(item) {
    const name = item.name || item.itemName || '';
    return /】商品已删除\s*$/.test(name) || /\/items\/deleted\.jpg(?:[?#]|$)/i.test(item.image || '');
  }

  window.isDeletedOrderProduct = deletedSnapshot;

  Vue.component('order-product', {
    props: {
      item: { type: Object, required: true },
      catalog: { type: Object, required: true },
    },
    data() { return { failedImages: [] }; },
    computed: {
      name() { return this.item.name || this.item.itemName || '商品'; },
      product() { return this.catalog[this.item.itemId] || null; },
      deleted() {
        return deletedSnapshot(this.item) ||
          (this.item.itemId != null && this.catalog[this.item.itemId] === null);
      },
      detailUrl() {
        return this.product && !this.deleted ? '/item-detail.html?id=' + encodeURIComponent(this.item.itemId) : null;
      },
      image() {
        if (!this.detailUrl) return null;
        return [this.item.image, this.product.image].find(url => url && !this.failedImages.includes(url)) || null;
      },
    },
    template: `<div class="orders-line-product">
      <a v-if="detailUrl" class="orders-product-link" :href="detailUrl">
        <img v-if="image" :src="image" alt="" width="44" height="52" loading="lazy" @error="failedImages.push(image)">
        <span>{{name}}</span>
      </a>
      <span v-else class="orders-product-label">{{name}}<small v-if="deleted && !/商品已删除\\s*$/.test(name)">商品已删除</small></span>
    </div>`,
  });
})();
