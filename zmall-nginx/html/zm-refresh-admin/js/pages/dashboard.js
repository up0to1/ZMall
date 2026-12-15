// 仪表盘页面组件
Vue.component('dashboard-page', {
    template: `
    <div class="dashboard-container">
        <div class="page-header"><h1>运营概览</h1><el-button @click="loadDashboard">刷新数据</el-button></div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
        <!-- 统计卡片 -->
        <div v-if="!zmaUnknown" class="stat-cards">
            <div class="stat-card">
                <div class="stat-icon red"><i class="el-icon-s-order"></i></div>
                <div class="stat-info">
                    <div class="stat-label">今日订单</div>
                    <div class="stat-value">{{stats.todayOrders}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon blue"><i class="el-icon-coin"></i></div>
                <div class="stat-info">
                    <div class="stat-label">今日销售额</div>
                    <div class="stat-value">&yen;{{stats.todaySales}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon green"><i class="el-icon-user"></i></div>
                <div class="stat-info">
                    <div class="stat-label">今日新增粉丝</div>
                    <div class="stat-value">{{stats.todayNewFans}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon orange"><i class="el-icon-goods"></i></div>
                <div class="stat-info">
                    <div class="stat-label">在售商品</div>
                    <div class="stat-value">{{stats.totalItems}}</div>
                </div>
            </div>
        </div>

        <!-- 图表区域 -->
        <section class="chart-card" aria-labelledby="merchant-insights">
            <div id="merchant-insights" class="chart-title">近 30 天经营指标</div>
            <p v-if="insightsError" role="status">{{insightsError}}</p>
            <template v-if="insights">
                <div class="shop-conversion">
                    <div>
                        <h3>浏览至支付转化漏斗</h3>
                        <ol v-if="funnelSteps.length" class="shop-funnel">
                            <li v-for="step in funnelSteps" :key="step.label">
                                <span>{{step.label}} <b>{{step.count}} 人</b></span>
                                <span v-if="step.rate">上一步转化 {{step.rate}}</span>
                                <div aria-hidden="true"><i :style="{width:step.width}"></i></div>
                            </li>
                        </ol>
                        <p v-else>漏斗数据暂不可用</p>
                        <p v-if="funnelSteps.length"><strong>浏览至支付 {{rate(insights.funnel.payingBuyers, insights.funnel.viewers)}}</strong></p>
                        <p>按登录买家去重，统计同一普通商品依次浏览、加购、下单、支付的人数。直接购买不计入此路径。</p>
                    </div>
                    <div>
                        <h3>实物退货率 {{rate(insights.returnedUnits, insights.paidUnits)}}</h3>
                        <p v-if="validCount(insights.paidUnits) && validCount(insights.returnedUnits)">已实收退货 {{insights.returnedUnits}} 件 / 已支付 {{insights.paidUnits}} 件</p>
                        <p>按近 30 天付款的本店普通商品包裹统计，分批退回按实收件数累计，仅退款不计入退货件数。</p>
                        <p>复购率 {{rate(insights.repeatBuyers, insights.buyers)}} · 退款订单率 {{rate(insights.refundedOrders, insights.paidOrders)}} · SKU 动销率 {{rate(insights.sellingSkus, insights.activeSkus)}}</p>
                        <p>动销按已付款、未整包退款的 SKU 计算。退款订单率按已付款的本店包裹计算。</p>
                    </div>
                </div>
                <ol v-if="insights.skuSales.length"><li v-for="sku in insights.skuSales" :key="sku.skuId">{{sku.label}} · 销量 {{sku.quantity}}</li></ol>
                <p v-else>暂无 SKU 销量。</p>
            </template>
        </section>
        <div class="chart-row">
            <div class="chart-card">
                <div class="chart-title">销售趋势（近7天）</div>
                <div id="salesChart" style="height:350px;"></div>
            </div>
            <div class="chart-card">
                <div class="chart-title">商品类别分布（在售和已下架）</div>
                <div id="categoryChart" style="height:350px;"></div>
            </div>
        </div>

        <div class="chart-row">
            <div class="chart-card">
                <div class="chart-title">今日订单状态分布</div>
                <div id="orderStatusChart" style="height:350px;"></div>
            </div>
            <div class="chart-card">
                <div class="chart-title">热销商品 TOP5</div>
                <div id="topItemsChart" style="height:350px;"></div>
            </div>
        </div>

        <!-- 秒杀活动数据 -->
        <div class="chart-row" v-if="zmaReady('loadDashboard', '/merchant/dashboard/seckill')">
            <div class="chart-card" style="flex:1;">
                <div class="chart-title">秒杀活动数据</div>
                <el-table empty-text="暂无秒杀活动" :data="seckillStats" size="small" style="width:100%;">
                    <el-table-column prop="itemName" label="商品名称" min-width="160" show-overflow-tooltip></el-table-column>
                    <el-table-column prop="totalStock" label="活动库存" width="100" align="center">
                        <template slot-scope="scope">{{scope.row.totalStock == null ? '未知' : scope.row.totalStock}}</template>
                    </el-table-column>
                    <el-table-column prop="soldCount" label="已售数量" width="100" align="center">
                        <template slot-scope="scope">
                            <span style="color:#171717;font-weight:bold;">{{scope.row.soldCount == null ? '未知' : scope.row.soldCount}}</span>
                        </template>
                    </el-table-column>
                    <el-table-column label="售罄率" width="180" align="center">
                        <template slot-scope="scope">
                            <template v-if="scope.row.sellOutRate != null">
                                <el-progress :percentage="Math.min(100, scope.row.sellOutRate)" :show-text="false" :stroke-width="10" color="#171717"></el-progress>
                                <span>{{scope.row.sellOutRate}}%</span>
                            </template>
                            <span v-else>未知</span>
                        </template>
                    </el-table-column>
                </el-table>
            </div>
        </div>
    </div>
    `,
    data() {
        return {
            dashboardRequestVersion: 0,
            stats: {
                todayOrders: 0,
                todaySales: '0.00',
                todayNewFans: 0,
                totalItems: 0
            },
            seckillStats: [],
            insights: null,
            insightsError: '',
        };
    },
    mounted() {
        this.loadDashboard();
    },
    computed: {
        funnelSteps() {
            const data = this.insights && this.insights.funnel;
            if (!data) return [];
            const counts = [data.viewers, data.cartBuyers, data.orderingBuyers, data.payingBuyers];
            if (!counts.every((n, i) => this.validCount(n) && (!i || Number(n) <= Number(counts[i - 1])))) return [];
            return ['浏览', '加购', '下单', '支付'].map((label, i) => ({
                label, count: counts[i], rate: i ? this.rate(counts[i], counts[i - 1]) : '',
                width: (Number(counts[0]) ? 100 * counts[i] / counts[0] : 0) + '%'
            }));
        }
    },
    methods: {
        validCount(n) { return /^\d+$/.test(String(n)) && Number.isSafeInteger(Number(n)); },
        rate(numerator, denominator) {
            return this.validCount(numerator) && this.validCount(denominator) && Number(denominator) > 0
                ? (100 * numerator / denominator).toFixed(1) + '%' : '暂无数据';
        },
        loadDashboard() {
            const requestVersion = ++this.dashboardRequestVersion;
            const isCurrentRequest = () => requestVersion === this.dashboardRequestVersion;
            this.insightsError = '';
            ZM.http.get('/orders/merchant/insights').then(data => {
                if (!isCurrentRequest()) return;
                if (!data || !Array.isArray(data.skuSales)) throw new Error('经营指标不完整');
                this.insights = data;
            }).catch(() => {
                if (isCurrentRequest()) {
                    this.insights = null;
                    this.insightsError = '经营指标暂不可用';
                }
            });

            // 加载今日概览
            ZM.http.get('/merchant/dashboard/today').then(res => {
                if (!isCurrentRequest()) return;
                if (res) {
                    this.stats.todayOrders = res.todayOrders || 0;
                    this.stats.todaySales = ZM.formatMoney(res.todaySales);
                    this.stats.todayNewFans = res.todayNewFans || 0;
                    this.stats.totalItems = res.totalItems || 0;
                }
            }).catch(() => {});

            // 加载销售趋势
            ZM.http.get('/merchant/dashboard/sales').then(res => {
                if (!isCurrentRequest()) return;
                this.renderSalesChart(res || []);
            }).catch(() => { if (isCurrentRequest()) this.renderSalesChart([]); });

            // 加载商品类别分布（按分类统计商品数量）
            ZM.http.get('/items/admin/stats/category-distribution').then(res => {
                if (!isCurrentRequest()) return;
                this.renderCategoryChart(res);
            }).catch(() => { if (isCurrentRequest()) this.renderCategoryChart(null); });

            // 加载热销商品
            ZM.http.get('/merchant/dashboard/top-items').then(res => {
                if (!isCurrentRequest()) return;
                this.renderTopItemsChart(res || []);
            }).catch(() => { if (isCurrentRequest()) this.renderTopItemsChart([]); });

            // 加载订单状态分布
            ZM.http.get('/orders/merchant/stats').then(res => {
                if (!isCurrentRequest()) return;
                this.renderOrderStatusChart(res || {});
            }).catch(() => { if (isCurrentRequest()) this.renderOrderStatusChart({}); });

            // 加载秒杀活动数据
            ZM.http.get('/merchant/dashboard/seckill').then(res => {
                if (!isCurrentRequest()) return;
                this.seckillStats = ZMA.hasCompleteData('/merchant/dashboard/seckill', res) ? res : [];
            }).catch(() => { if (isCurrentRequest()) this.seckillStats = []; });
        },
        renderSalesChart(data) {
            const valid = Array.isArray(data) && data.every(row => row
                && Number.isFinite(row.sales) && Number.isFinite(row.orders));
            const chart = ZMA.chart(document.getElementById('salesChart'), valid && data.length > 0,
                valid ? undefined : '销售趋势数据不完整，请重试。');
            if (!chart) return;
            // data是List<SalesTrendDTO>，每个元素有date/sales/orders
            const days = data.map(d => d.date || '');
            const salesData = data.map(d => d.sales / 100);
            const orderData = data.map(d => d.orders);
            chart.setOption({
                tooltip: { trigger: 'axis' },
                legend: { data: ['销售额', '订单量'] },
                grid: { left: '3%', right: '4%', bottom: '3%', containLabel: true },
                xAxis: { type: 'category', data: days, boundaryGap: false },
                yAxis: [
                    { type: 'value', name: '销售额(元)', position: 'left' },
                    { type: 'value', name: '订单量', position: 'right' }
                ],
                series: [
                    {
                        name: '销售额', type: 'line', smooth: true,
                        data: salesData,
                        itemStyle: { color: '#171717' },
                        lineStyle: { width: 2, type: 'solid' },
                        symbol: 'circle',
                        areaStyle: { color: ZMA.chartArea('#171717') }
                    },
                    {
                        name: '订单量', type: 'line', smooth: true, yAxisIndex: 1,
                        data: orderData,
                        itemStyle: { color: '#8A8A8A' },
                        lineStyle: { width: 2, type: 'dashed' },
                        symbol: 'rect',
                        areaStyle: { color: ZMA.chartArea('#8A8A8A') }
                    }
                ]
            });
        },
        renderCategoryChart(list) {
            const valid = ZMA.hasCompleteData('/items/admin/stats/category-distribution', list);
            const chart = ZMA.chart(document.getElementById('categoryChart'), valid && list.length > 0,
                valid ? '暂无在售或已下架商品。' : '商品类别分布数据不完整，请重试。');
            if (!chart) return;
            const categoryData = list.map(category => ({ name: category.name, value: category.itemCount }));
            const categoryTotal = categoryData.reduce((sum, row) => sum + row.value, 0);
            chart.setOption({
                tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
                legend: { orient: 'vertical', left: 'left', top: 'center', formatter: name => {
                    const row = categoryData.find(d => d.name === name);
                    return row && categoryTotal ? name + ' ' + Math.round(row.value / categoryTotal * 100) + '%' : name;
                } },
                series: [{
                    type: 'pie',
                    stillShowZeroSum: false,
                    radius: ['40%', '68%'],
                    center: ['60%', '50%'],
                    itemStyle: { borderRadius: 6, borderColor: '#fff', borderWidth: 2 },
                    label: { show: false },
                    labelLine: { show: false },
                    data: categoryData,
                    color: ZMA.chartPalette
                }]
            });
        },
        renderOrderStatusChart(data) {
            const names = {
                0: '未知状态', 1: '待付款', 2: '待发货', 3: '已到货', 4: '已完成',
                5: '已关闭', 6: '已评价', 7: '退货审核中', 8: '退货被拒绝'
            };
            const distribution = data.statusDistribution;
            const validMap = distribution && typeof distribution === 'object' && !Array.isArray(distribution);
            const entries = validMap ? Object.entries(distribution) : [];
            const statusData = entries.map(([status, raw]) => ({
                name: Object.prototype.hasOwnProperty.call(names, status) ? names[status] : null,
                value: typeof raw === 'string' && /^\d+$/.test(raw) ? Number(raw) : raw
            }));
            const complete = validMap && statusData.every(row => row.name
                && Number.isSafeInteger(row.value) && row.value >= 0);
            const chart = ZMA.chart(document.getElementById('orderStatusChart'),
                complete && statusData.some(row => row.value > 0),
                complete ? '暂无订单状态分布。' : '响应未提供完整订单统计，当前分布未知。');
            if (!chart) return;
            const visibleStatus = statusData.filter(row => row.value > 0);
            chart.setOption({
                tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
                legend: { orient: 'vertical', left: 'left', top: 'center', formatter: name => {
                    const row = visibleStatus.find(d => d.name === name);
                    return row ? name + ' ' + row.value : name;
                } },
                series: [{
                    type: 'pie',
                    stillShowZeroSum: false,
                    radius: '62%',
                    center: ['60%', '50%'],
                    data: visibleStatus,
                    color: ZMA.chartPalette,
                    label: { show: false },
                    labelLine: { show: false },
                    itemStyle: { borderRadius: 4, borderColor: '#fff', borderWidth: 2 }
                }]
            });
        },
        renderTopItemsChart(data) {
            const chart = ZMA.chart(document.getElementById('topItemsChart'), Array.isArray(data) && data.length > 0);
            if (!chart) return;
            // data是List<TopItemDTO>，每个元素有name/sold/totalSales
            const items = Array.isArray(data) ? data : [];
            const names = items.map(i => i.name || '商品').slice(0, 5);
            const values = items.map(i => i.sold == null ? null : i.sold).slice(0, 5);
            chart.setOption({
                tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
                grid: { left: '3%', right: '10%', bottom: '3%', containLabel: true },
                xAxis: { type: 'value' },
                yAxis: { type: 'category', data: names.reverse(), axisLabel: { width: 80, overflow: 'truncate' } },
                series: [{
                    type: 'bar',
                    data: values.reverse(),
                    itemStyle: {
                        color: '#333333',
                        borderRadius: [0, 4, 4, 0]
                    },
                    barWidth: 20,
                    label: { show: true, position: 'right', formatter: '{c}' }
                }]
            });
        }
    }
});
