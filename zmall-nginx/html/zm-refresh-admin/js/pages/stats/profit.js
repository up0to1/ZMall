// 利润统计页面组件（含运费/成本/利润）
Vue.component('profit-stats-page', {
    template: `
    <div>
        <!-- 概览卡片 -->
        <div v-if="!zmaUnknown" class="stat-cards" style="margin-bottom:16px;">
            <div class="stat-card">
                <div class="stat-icon blue"><i class="el-icon-coin"></i></div>
                <div class="stat-info">
                    <div class="stat-label">销售额</div>
                    <div class="stat-value">&yen;{{formatMoney(stats.totalSales)}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon orange"><i class="el-icon-goods"></i></div>
                <div class="stat-info">
                    <div class="stat-label">商品成本</div>
                    <div class="stat-value">&yen;{{formatMoney(stats.totalCost)}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon green"><i class="el-icon-truck"></i></div>
                <div class="stat-info">
                    <div class="stat-label">运费成本</div>
                    <div class="stat-value">&yen;{{formatMoney(stats.totalShippingFee)}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon red"><i class="el-icon-trophy"></i></div>
                <div class="stat-info">
                    <div class="stat-label">净利润</div>
                    <div class="stat-value" style="color:#171717;">&yen;{{formatMoney(stats.netProfit)}}</div>
                </div>
            </div>
        </div>

        <div class="page-card">
            <div class="page-header">
                <h3>利润统计</h3>
                <div style="display:flex;align-items:center;gap:8px;">
                    <el-radio-group v-model="days" size="small" @change="loadStats">
                        <el-radio-button :label="7">近7天</el-radio-button>
                        <el-radio-button :label="30">近30天</el-radio-button>
                        <el-radio-button :label="90">近90天</el-radio-button>
                        <el-radio-button :label="365">近1年</el-radio-button>
                    </el-radio-group>
                </div>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>

            <!-- 详细数据表 -->
            <el-table v-if="!zmaUnknown" :empty-text="zmaEmptyText" :data="detailTable" border stripe size="small" style="width:100%;">
                <el-table-column prop="label" label="指标" min-width="180"></el-table-column>
                <el-table-column label="金额（元）" width="160" align="center">
                    <template slot-scope="scope">
                        <span :style="{color: scope.row.color || '#333333', fontWeight: scope.row.bold ? 'bold' : 'normal'}">
                            &yen;{{scope.row.value}}
                        </span>
                    </template>
                </el-table-column>
                <el-table-column label="说明" min-width="280" show-overflow-tooltip>
                    <template slot-scope="scope">
                        <span style="color:#666666;font-size:12px;">{{scope.row.desc}}</span>
                    </template>
                </el-table-column>
            </el-table>

            <!-- 利润趋势图 -->
            <div style="margin-top:20px;">
                <div style="font-size:16px;font-weight:bold;margin-bottom:10px;">利润趋势（{{days}}天）</div>
                <div id="profitTrendChart" style="height:380px;"></div>
            </div>
        </div>
    </div>
    `,
    data() {
        return {
            days: 7,
            stats: {
                orderCount: 0,
                totalSales: 0,
                totalCost: 0,
                totalShippingFee: 0,
                totalDiscount: 0,
                grossProfit: 0,
                netProfit: 0,
                profitMargin: 0
            },
            trend: [],
            statsRequestVersion: 0,
            _chart: null,
            _onResize: null
        };
    },
    computed: {
        detailTable() {
            return [
                { label: '订单数（已完成）', value: this.stats.orderCount || 0, desc: '统计已完成订单（状态=交易成功/已评价），不含已关闭', color: '#333333' },
                { label: '销售额', value: this.formatMoney(this.stats.totalSales), desc: '本店商品的实付金额（优惠后，不含运费）', color: '#555555', bold: true },
                { label: '商品成本', value: this.formatMoney(this.stats.totalCost), desc: '订单详情中成本价快照 × 数量之和', color: '#666666' },
                { label: '运费成本', value: this.formatMoney(this.stats.totalShippingFee), desc: '跨店订单按各店商品金额比例分摊运费', color: '#333333' },
                { label: '优惠折扣', value: this.formatMoney(this.stats.totalDiscount), desc: '跨店订单按各店商品金额比例分摊优惠', color: '#777777' },
                { label: '毛利润', value: this.formatMoney(this.stats.grossProfit), desc: '销售额 − 商品成本', color: '#444444', bold: true },
                { label: '净利润', value: this.formatMoney(this.stats.netProfit), desc: '销售额 − 商品成本 − 运费', color: '#171717', bold: true },
                { label: '利润率', value: ((this.stats.profitMargin || 0)).toFixed(2) + '%', desc: '净利润 ÷ 销售额 × 100%', color: '#171717', bold: true }
            ];
        }
    },
    mounted() {
        this._onResize = () => { if (this._chart) this._chart.resize(); };
        window.addEventListener('resize', this._onResize);
        this.loadStats();
    },
    beforeDestroy() {
        window.removeEventListener('resize', this._onResize);
        if (this._chart) {
            this._chart.dispose();
            this._chart = null;
        }
    },
    methods: {
        formatMoney(val) { return ZM.formatMoney(val); },
        loadStats() {
            const requestVersion = ++this.statsRequestVersion;
            const selectedDays = this.days;
            // 利润概览
            ZM.http.get('/orders/merchant/profit-stats', { params: { days: selectedDays } }).then(res => {
                if (requestVersion !== this.statsRequestVersion) return;
                if (res) {
                    this.stats = { ...this.stats, ...res };
                }
            }).catch(() => {});
            // 利润趋势
            ZM.http.get('/orders/merchant/profit-trend', { params: { days: selectedDays } }).then(res => {
                if (requestVersion !== this.statsRequestVersion) return;
                this.trend = Array.isArray(res) ? res : [];
                this.$nextTick(() => this.renderTrendChart());
            }).catch(() => {
                if (requestVersion !== this.statsRequestVersion) return;
                this.trend = [];
                this.$nextTick(() => this.renderTrendChart());
            });
        },
        renderTrendChart() {
            const dom = document.getElementById('profitTrendChart');
            if (!dom) return;
            // 复用 echarts 实例，避免重复 init 警告与内存泄漏
            this._chart = ZMA.chart(dom, this.trend.length > 0);
            if (!this._chart) return;
            const list = this.trend;
            let dates = list.map(d => d.date || '');
            let salesData = list.map(d => Number.isFinite(d.sales) ? d.sales / 100 : null);
            let costData = list.map(d => Number.isFinite(d.cost) ? d.cost / 100 : null);
            let shipData = list.map(d => Number.isFinite(d.shippingFee) ? d.shippingFee / 100 : null);
            let profitData = list.map(d => Number.isFinite(d.netProfit) ? d.netProfit / 100 : null);
            this._chart.setOption({
                tooltip: { trigger: 'axis' },
                legend: { data: ['销售额', '商品成本', '运费', '净利润'] },
                grid: { left: '3%', right: '4%', bottom: '3%', containLabel: true },
                xAxis: { type: 'category', data: dates, boundaryGap: false },
                yAxis: { type: 'value', name: '金额(元)' },
                series: [
                    {
                        name: '销售额', type: 'line', connectNulls: false, smooth: true, data: salesData,
                        itemStyle: { color: '#171717' },
                        lineStyle: { width: 2, type: 'solid' },
                        symbol: 'circle',
                        areaStyle: { color: ZMA.chartArea('#171717') }
                    },
                    {
                        name: '商品成本', type: 'line', connectNulls: false, smooth: true, data: costData,
                        itemStyle: { color: '#8A8A8A' },
                        lineStyle: { width: 2, type: 'dashed' },
                        symbol: 'rect'
                    },
                    {
                        name: '运费', type: 'line', connectNulls: false, smooth: true, data: shipData,
                        itemStyle: { color: '#B0B0B0' },
                        lineStyle: { width: 2, type: 'dotted' },
                        symbol: 'triangle'
                    },
                    {
                        name: '净利润', type: 'line', connectNulls: false, smooth: true, data: profitData,
                        itemStyle: { color: '#5A5A5A' },
                        lineStyle: { width: 3, type: 'solid' },
                        symbol: 'diamond',
                        areaStyle: { color: ZMA.chartArea('#5A5A5A') }
                    }
                ]
            });
        }
    }
});
