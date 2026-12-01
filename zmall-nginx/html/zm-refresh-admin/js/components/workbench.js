// Presentation-only observation. Keep common.js, request config and promise rejection intact.
const pagedWorkbenchLists = {
    '/comments/admin/page':'评价列表', '/shop/fans/page':'粉丝列表', '/shop/feed/page':'推送列表',
    '/orders/merchant/page':'订单列表', '/coupons/admin/page':'优惠券列表',
};
const ZMA = {
    current: null,
    // Grayscale chart system: shade separates series, line type/symbol separates trend lines.
    chartPalette: ['#171717', '#5A5A5A', '#8A8A8A', '#B0B0B0', '#D0D0D0', '#E5E5E5'],
    chartArea(hex) { return new echarts.graphic.LinearGradient(0, 0, 0, 1, [{ offset: 0, color: hex + '4D' }, { offset: 1, color: hex + '0A' }]); },    // Pure response-shape check: zero is data; absent/non-numeric metrics are unknown.
    hasCompleteData(url, result) {
        const required = {
            '/merchant/dashboard/today':['todayOrders','todaySales','todayNewFans','totalItems'],
            '/orders/merchant/stats':['todayNew','pendingShip','shipped','refunding'],
            '/coupons/admin/stats':['totalIssued','totalReceived','totalUsed','receiveRate','useRate'],
            '/comments/admin/stats':['totalComments','todayNew','avgRating','pendingReply'],
            '/shop/fans/stats':['totalFans','todayNew','weekNew'],
            '/orders/merchant/profit-stats':['orderCount','totalSales','totalCost','totalShippingFee','totalDiscount','grossProfit','netProfit','profitMargin'],
            '/merchant/dashboard/ai-overview':['taskTotal','taskToday','successCount','failedCount','processingCount','pendingCount','successRate','avgCostMs','publishedCount','publishRate','avgRating','ratingCount','rejectCount','rejectRate','poolCount'],
            '/credits/balance/':['balance','walletBalance']
        };
        const rows = {
            '/merchant/dashboard/sales':['sales','orders'],
            '/orders/merchant/profit-trend':['sales','cost','shippingFee','netProfit'],
            '/merchant/dashboard/ai-trend':['total','success','failed','avgCostMs']
        };
        if (url === '/merchant/dashboard/seckill') {
            return Array.isArray(result) && result.every(row => row && typeof row.itemName === 'string'
                && ['totalStock', 'soldCount', 'sellOutRate'].every(field =>
                    row[field] == null || (Number.isFinite(row[field]) && row[field] >= 0)));
        }
        if (url === '/items/admin/stats/category-distribution') {
            return Array.isArray(result) && result.every(row => row && typeof row.name === 'string'
                && row.name.trim() && Number.isSafeInteger(row.itemCount) && row.itemCount > 0);
        }
        if (url === '/merchant/dashboard/ai-rating-dist') {
            return Array.isArray(result) && result.every(row => row && Number.isInteger(row.star)
                && row.star >= 1 && row.star <= 5 && Number.isSafeInteger(row.count) && row.count >= 0);
        }
        if (pagedWorkbenchLists[url]) {
            return result != null && Array.isArray(result.list)
                && Number.isSafeInteger(result.total) && result.total >= 0;
        }
        if (rows[url]) return Array.isArray(result) && result.every(row => row && rows[url].every(field => Number.isFinite(row[field])));
        const fields = required[url] || (url.indexOf('/credits/balance/') === 0 ? required['/credits/balance/'] : []);
        return result != null && fields.every(field => Number.isFinite(result[field]));
    },
    chart(dom, dataAvailable, emptyMessage) {
        if (!dom) return null;
        let root = dom;
        while (root && !root.__vue__) root = root.parentElement;
        const owner = root && root.__vue__;
        const failed = owner && Object.values(owner.zmaRequests || {}).some(r => r.status === 'error');
        if (!window.echarts || !dataAvailable) {
            dom.classList.add('zma-chart-placeholder');
            const previous = window.echarts && window.echarts.getInstanceByDom(dom);
            if (previous) previous.dispose();
            dom.textContent = !window.echarts ? '图表依赖不可用，请检查网络后重试加载。' : failed ? '数据加载失败，请使用上方重试。' : emptyMessage || '暂无可绘制的真实数据。';
            const retry = document.createElement('button');
            retry.type = 'button';
            retry.className = 'el-button el-button--default';
            retry.textContent = '重新加载图表';
            retry.addEventListener('click', () => window.location.reload());
            dom.appendChild(retry);
            return null;
        }
        dom.classList.remove('zma-chart-placeholder');
        const previous = window.echarts.getInstanceByDom(dom);
        if (previous) return previous;
        dom.textContent = '';
        return window.echarts.init(dom, 'zm-gray');
    }
};
if (window.echarts && !window.echarts.__zmGrayTheme) {
    window.echarts.__zmGrayTheme = true;
    const axis = {
        axisLine: { lineStyle: { color: '#858585' } },
        axisTick: { lineStyle: { color: '#858585' } },
        axisLabel: { color: '#666666' },
        splitLine: { lineStyle: { color: '#E5E5E5' } },
        splitArea: { show: false }
    };
    window.echarts.registerTheme('zm-gray', {
        color: ZMA.chartPalette,
        backgroundColor: 'transparent',
        textStyle: { color: '#333333', fontFamily: '"Microsoft YaHei","PingFang SC",system-ui,sans-serif' },
        title: { textStyle: { color: '#171717' }, subtextStyle: { color: '#666666' } },
        legend: { textStyle: { color: '#333333' } },
        tooltip: { backgroundColor: '#FFFFFF', borderColor: '#E5E5E5', textStyle: { color: '#333333' } },
        axisPointer: { lineStyle: { color: '#858585' }, crossStyle: { color: '#858585' } },
        categoryAxis: axis,
        valueAxis: axis,
        timeAxis: axis,
        logAxis: axis
    });
}
Vue.component('zma-request-state', {
    props: ['requests'],
    computed: {
        groups() {
            const groups = {};
            Object.keys(this.requests || {}).forEach(key => {
                const request = this.requests[key];
                if (request.status === 'ready') return;
                const method = request.method || key.split(':')[0];
                if (!groups[method]) groups[method] = { method, retry:request.retry, entries:[], error:false, retryable:false };
                const group = groups[method];
                group.entries.push(request.label + '：' + (request.status === 'loading' ? '正在加载…' : request.message));
                group.error = group.error || request.status === 'error';
                group.retryable = group.retryable || request.status !== 'loading';
            });
            return Object.values(groups);
        }
    },
    template: `<div class="zma-request-state" aria-live="polite">
        <div v-for="group in groups" :key="group.method" class="zma-request-row" :class="{'is-error':group.error}">
            <span>{{group.entries.join('；')}}</span>
            <el-button v-if="group.retryable" size="small" @click="group.retry()">重试加载</el-button>
        </div>
    </div>`
});
function normalizeAnalyticsValues(url, result) {
    // Java Long values arrive as strings. Preserve unknown and unsafe amounts as invalid.
    function normalize(row, fields) {
        if (!row || typeof row !== 'object') return row;
        const output = { ...row };
        fields.forEach(field => {
            const value = row[field];
            if (typeof value === 'string' && /^-?\d+$/.test(value)) {
                const number = Number(value);
                if (Number.isSafeInteger(number)) output[field] = number;
            }
        });
        return output;
    }
    if (url === '/orders/merchant/profit-stats') {
        return normalize(result, ['totalSales', 'totalCost', 'totalShippingFee', 'totalDiscount', 'grossProfit', 'netProfit']);
    }
    if (url === '/merchant/dashboard/today') {
        return normalize(result, ['todayOrders', 'todaySales', 'todayNewFans', 'totalItems']);
    }
    if (url === '/orders/merchant/stats') {
        return normalize(result, ['todayNew', 'pendingShip', 'shipped', 'refunding', 'todaySales']);
    }
    if (url === '/shop/fans/stats') {
        return normalize(result, ['totalFans', 'todayNew', 'weekNew', 'recentPaidFans']);
    }
    if (url === '/comments/admin/stats') {
        return normalize(result, ['totalComments', 'todayNew', 'pendingReply']);
    }
    if (pagedWorkbenchLists[url]) {
        return normalize(result, ['total']);
    }
    if (url === '/merchant/dashboard/sales' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['sales', 'orders']));
    }
    if (url === '/merchant/dashboard/seckill' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['soldCount']));
    }
    if (url === '/items/admin/stats/category-distribution' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['itemCount']));
    }
    if (url === '/merchant/dashboard/ai-overview') {
        return normalize(result, ['taskTotal', 'taskToday', 'successCount', 'failedCount', 'processingCount',
            'pendingCount', 'avgCostMs', 'publishedCount', 'ratingCount', 'rejectCount', 'poolCount']);
    }
    if (url === '/merchant/dashboard/ai-trend' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['total', 'success', 'failed', 'avgCostMs']));
    }
    if (url === '/merchant/dashboard/ai-rating-dist' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['count']));
    }
    if (url === '/orders/merchant/profit-trend' && Array.isArray(result)) {
        return result.map(row => normalize(row, ['sales', 'cost', 'shippingFee', 'netProfit']));
    }
    return result;
}
const zmaGet = ZM.http.get;
ZM.http.get = function(url, config) {
    const context = ZMA.current;
    const promise = zmaGet.call(this, url, config);
    if (!context) return promise;
    const owner = context.owner;
    const key = context.method + ':' + url;
    const resources = {
        '/merchant/dashboard/today':'今日概览', '/merchant/dashboard/sales':'销售趋势',
        '/categories':'商品分类', '/items/admin/stats/category-distribution':'商品类别分布',
        '/merchant/dashboard/top-items':'热销商品',
        '/orders/merchant/stats':'订单统计', '/merchant/dashboard/seckill':'秒杀活动',
        '/coupons/admin/stats':'优惠券统计', '/comments/admin/stats':'评价统计',
        '/shop/fans/stats':'粉丝统计', '/merchant/dashboard/ai-overview':'AI概览',
        ...pagedWorkbenchLists,
        '/merchant/dashboard/ai-rating-dist':'评分分布', '/merchant/dashboard/ai-trend':'AI趋势',
        '/orders/merchant/profit-stats':'利润概览', '/orders/merchant/profit-trend':'利润趋势'
    };
    const request = { method:context.method, status:'loading', label:resources[url] || context.label, message:'', retry:context.retry };
    owner.$set(owner.zmaRequests, key, request);
    return promise.then(response => {
        const result = normalizeAnalyticsValues(url, response);
        if (owner.zmaRequests[key] === request) {
            const unknown = !ZMA.hasCompleteData(url, result);
            request.status = unknown ? 'unknown' : 'ready';
            request.message = unknown ? '响应未提供完整数据，当前值未知' : '';
        }
        return result;
    }, error => {
        if (owner.zmaRequests[key] === request) {
            request.status = 'error';
            request.message = error && error.response && error.response.status === 403 ? '当前账号没有访问权限' : error && error.message === 'UNAUTHORIZED' ? '登录已过期，请重新登录' : '加载失败，当前数据不可用';
        }
        return Promise.reject(error);
    });
};
ZMA.pagedList = function(url, filters) {
    return {
        data() {
            return {
                rows: [], loading: false, total: 0, currentPage: 1, pageSize: 10,
                searchValue: '', appliedFilters: {}, listRequestVersion: 0,
            };
        },
        computed: {
            listReady() { return this.zmaReady('loadPage', url); }
        },
        methods: {
            applySearch() {
                this.appliedFilters = typeof filters === 'function' ? filters(this)
                    : { [filters]: this.searchValue.trim() || undefined };
                this.currentPage = 1;
                return this.loadPage();
            },
            resetSearch() {
                this.searchValue = '';
                return this.applySearch();
            },
            changePage(page) {
                if (page === this.currentPage) return;
                this.currentPage = page;
                return this.loadPage();
            },
            async loadPage() {
                const version = ++this.listRequestVersion;
                const page = this.currentPage;
                this.loading = true;
                this.rows = [];
                try {
                    const params = { page, size: this.pageSize, ...this.appliedFilters };
                    const result = await ZM.http.get(url, { params });
                    if (version !== this.listRequestVersion || !ZMA.hasCompleteData(url, result)) return;
                    const lastPage = Math.max(1, Math.ceil(result.total / this.pageSize));
                    this.total = result.total;
                    if (page > lastPage) {
                        this.currentPage = lastPage;
                        return this.loadPage();
                    }
                    this.rows = result.list;
                    return result;
                } catch {
                    // The workbench request state displays the error and retries the active page.
                    if (version === this.listRequestVersion) this.total = 0;
                } finally {
                    if (version === this.listRequestVersion) this.loading = false;
                }
            }
        }
    };
};
Vue.mixin({
    data() { return { zmaRequests: {} }; },
    methods: {
        zmaReady(method, url) { return this.zmaRequests[method + ':' + url] && this.zmaRequests[method + ':' + url].status === 'ready'; }
    },
    computed: {
        zmaCreditsKnown() { return Number.isFinite(this.creditsBalance) && Number.isFinite(this.walletBalance) && !Object.keys(this.zmaRequests).some(k => k.indexOf('loadCredits:') === 0 && this.zmaRequests[k].status !== 'ready'); },
        zmaUnknown() { return Object.values(this.zmaRequests).some(r => r.status !== 'ready'); },
        zmaEmptyText() {
            const values = Object.values(this.zmaRequests);
            if (values.some(r => r.status === 'loading')) return '正在加载数据…';
            if (values.some(r => r.status === 'error')) return '数据加载失败，请使用上方重试';
            if (values.some(r => r.status === 'unknown')) return '响应未提供数据';
            return '暂无符合条件的记录';
        }
    },
    mounted() {
        if (!/-page$/.test(this.$options._componentTag || '')) return;
        this.zmaResizeCharts = () => {
            if (!window.echarts || !this.$el.querySelectorAll) return;
            this.$el.querySelectorAll('[id$="Chart"], #aiTrendChart, #aiStatusPie, #aiRatingBar').forEach(dom => { const chart = window.echarts.getInstanceByDom(dom); if (chart && !chart.isDisposed()) chart.resize(); });
        };
        window.addEventListener('resize', this.zmaResizeCharts);
        this.$el.querySelectorAll('[id$="Chart"], #aiStatusPie, #aiRatingBar').forEach(dom => { if (!window.echarts) ZMA.chart(dom, false); else { dom.classList.add('zma-chart-placeholder'); dom.textContent = '正在加载图表数据…'; } });
    },
    beforeDestroy() {
        if (!this.zmaResizeCharts) return;
        window.removeEventListener('resize', this.zmaResizeCharts);
        if (window.echarts && this.$el.querySelectorAll) this.$el.querySelectorAll('[id$="Chart"], #aiStatusPie, #aiRatingBar').forEach(dom => { const chart = window.echarts.getInstanceByDom(dom); if (chart && !chart.isDisposed()) chart.dispose(); });
    },
    beforeCreate() {
        if (!/-page$/.test(this.$options._componentTag || '')) return;
        const methods = Object.assign({}, this.$options.methods);
        const labels = { loadList:'列表', loadStats:'统计', loadDashboard:'运营概览', loadCredits:'余额与积分', loadProfile:'商家资料', loadStock:'商品库存', loadLowStock:'低库存预警', loadCategories:'商品分类', loadComments:'评价', loadFans:'粉丝', loadFeeds:'推送', loadOverview:'AI统计', loadTrend:'统计趋势', loadModels:'模特素材', loadItems:'商品选择', loadAllItems:'可选商品', loadShipAddresses:'发货地址', loadSalesTrend:'销售趋势', loadTopItems:'热销商品' };
        Object.keys(methods).filter(name => /^load[A-Z]/.test(name)).forEach(name => {
            const original = methods[name];
            methods[name] = function(...args) {
                const previous = ZMA.current;
                ZMA.current = { owner:this, method:name, label:labels[name] || '数据', retry:() => this[name](...args) };
                try { return original.apply(this, args); }
                finally { ZMA.current = previous; }
            };
        });
        this.$options.methods = methods;
    }
});
