const topApp = {
  template: `
  <header class="zm-header">
    <a class="zm-skip" href="#zm-main">跳到主要内容</a>
    <div class="zm-shell zm-header-main">
      <a href="/index.html" class="zm-brand" aria-label="ZMall 首页"><strong>ZMall</strong></a>
      <nav class="zm-main-nav" aria-label="主要导航">
        <a v-for="link in links" :key="link.href" :href="link.href" :aria-current="isCurrent(link) ? 'page' : null">{{link.label}}</a>
      </nav>
      <div class="zm-account">
        <a href="/cart.html" :aria-current="isCurrent(cartLink) ? 'page' : null">
          <svg class="zm-tool-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false"><path d="M3 4h2l2.3 11h11.4L21 7H6"/><circle cx="9" cy="20" r="1"/><circle cx="18" cy="20" r="1"/></svg>
          <span>购物车</span>
        </a>
        <details class="zm-more zm-user-menu">
          <summary :class="{'zm-nav-active': accountCurrent}">
            <svg class="zm-tool-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" focusable="false"><circle cx="12" cy="8" r="4"/><path d="M4 21v-2a8 8 0 0 1 16 0v2"/></svg>
            <span>个人中心</span>
          </summary>
          <nav class="zm-more-menu" aria-label="个人中心菜单">
            <div class="zm-menu-identity">
              <p v-if="user" class="zm-account-name" :title="user.username || '我的账户'">{{user.username || '我的账户'}}</p>
              <div v-else class="zm-menu-auth"><a href="/login.html" :aria-current="isCurrent({pages:['/login.html']}) ? 'page' : null">登录</a><a href="/register.html" :aria-current="isCurrent({pages:['/register.html']}) ? 'page' : null">创建账户</a></div>
            </div>
            <div v-for="group in accountGroups" :key="group.label" class="zm-menu-group" role="group" :aria-label="group.label">
              <p class="zm-menu-label" aria-hidden="true">{{group.label}}</p>
              <a v-for="link in group.links" :key="link.href" :href="link.href" :target="link.external ? '_blank' : null" :rel="link.external ? 'noopener' : null" :aria-current="isCurrent(link) ? 'page' : null">{{link.label}}</a>
            </div>
            <div v-if="user" class="zm-menu-signout"><button type="button" @click="util.logout()">退出登录</button></div>
          </nav>
        </details>
      </div>
    </div>
  </header>`,
  data() {
    return {
      user: null, util,
      links: [
        {href:'/index.html', label:'商城', pages:['/', '/index.html','/search.html','/item-detail.html']},
        {href:'/wardrobe.html', label:'我的衣橱', pages:['/wardrobe.html','/wardrobe-upload.html']},
        {href:'/outfit-agent.html', label:'AI搭配', pages:['/outfit-agent.html','/outfit-product.html','/outfit-history.html','/outfit-result.html']}
      ],
      cartLink: {href:'/cart.html', label:'购物车', pages:['/cart.html']},
      accountGroups: [
        {label:'账户与订单', links:[
          {href:'/profile.html', label:'进入个人中心', pages:['/profile.html','/login.html','/register.html']},
          {href:'/order.html', label:'我的订单', pages:['/order.html','/order-confirm.html','/pay.html','/paysuccess.html']},
          {href:'/coupon-center.html', label:'优惠券', pages:['/coupon-center.html']}
        ]},
        {label:'我的记录', links:[
          {href:'/browse-history.html', label:'浏览记录', pages:['/browse-history.html']},
          {href:'/follow-feed.html', label:'关注动态', pages:['/follow-feed.html']},
          {href:'/trash.html', label:'回收站', pages:['/trash.html']}
        ]},
        {label:'穿搭工具', links:[
          {href:'/wardrobe-upload.html', label:'上传衣物', pages:['/wardrobe-upload.html']},
          {href:'/outfit-history.html', label:'AI搭配历史', pages:['/outfit-history.html']}
        ]},
        {label:'其他服务', links:[
          {href:'/seckill-index.html', label:'限时活动', pages:['/seckill-index.html']},
          {href:'/zm-refresh-admin/login.html', label:'商家入口', pages:[], external:true}
        ]}
      ]
    };
  },
  mounted() { this.user = this.util.store.get("user-info"); },
  computed: { accountCurrent() { return !this.links.some(this.isCurrent) && this.accountGroups.some(group => group.links.some(this.isCurrent)); } },
  methods: { isCurrent(link) { return link.pages.indexOf(location.pathname) !== -1; } }
};
Vue.component("top", topApp);
