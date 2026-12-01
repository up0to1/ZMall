// AI 数据看板页面组件（阶段一：AI 模特图指标）
Vue.component('ai-stats-page', {
    template: `
    <div>
        <!-- 顶部概览卡片 -->
        <div v-if="!zmaUnknown" class="stat-cards" style="margin-bottom:16px;">
            <div class="stat-card">
                <div class="stat-icon blue"><i class="el-icon-plus"></i></div>
                <div class="stat-info">
                    <div class="stat-label">今日新增任务</div>
                    <div class="stat-value">{{overview.taskToday}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon orange"><i class="el-icon-s-data"></i></div>
                <div class="stat-info">
                    <div class="stat-label">累计任务</div>
                    <div class="stat-value">{{overview.taskTotal}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon green"><i class="el-icon-star-on"></i></div>
                <div class="stat-info">
                    <div class="stat-label">平均评分</div>
                    <div class="stat-value">{{overview.avgRating ? overview.avgRating.toFixed(2) : '0.00'}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon red"><i class="el-icon-upload"></i></div>
                <div class="stat-info">
                    <div class="stat-label">发布转化率</div>
                    <div class="stat-value" style="color:#171717;">{{(overview.publishRate * 100).toFixed(1)}}%</div>
                </div>
            </div>
        </div>

        <!-- 趋势图 -->
        <div class="page-card">
            <div class="page-header">
                <h3>AI 模特图任务趋势</h3>
                <div style="display:flex;align-items:center;gap:8px;">
                    <el-radio-group v-model="days" size="small" @change="loadTrend">
                        <el-radio-button :label="7">近7天</el-radio-button>
                        <el-radio-button :label="30">近30天</el-radio-button>
                        <el-radio-button :label="90">近90天</el-radio-button>
                    </el-radio-group>
                </div>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <div id="aiTrendChart" style="height:380px;"></div>
        </div>

        <!-- 双列图表：任务状态分布 + 评分分布 -->
        <div style="display:flex;gap:16px;margin-top:16px;flex-wrap:wrap;">
            <div class="page-card" style="flex:1;min-width:380px;">
                <div class="page-header"><h3>任务状态分布</h3></div>
                <div id="aiStatusPie" style="height:340px;"></div>
            </div>
            <div class="page-card" style="flex:1;min-width:380px;">
                <div class="page-header"><h3>评分分布</h3></div>
                <div id="aiRatingBar" style="height:340px;"></div>
            </div>
        </div>

        <!-- 概览明细表 -->
        <div class="page-card" style="margin-top:16px;">
            <div class="page-header"><h3>指标明细</h3></div>
            <el-table v-if="!zmaUnknown" :empty-text="zmaEmptyText" :data="detailTable" border stripe size="small" style="width:100%;">
                <el-table-column prop="label" label="指标" min-width="180"></el-table-column>
                <el-table-column label="数值" width="160" align="center">
                    <template slot-scope="scope">
                        <span :style="{color: scope.row.color || '#333333', fontWeight: scope.row.bold ? 'bold' : 'normal'}">
                            {{scope.row.value}}
                        </span>
                    </template>
                </el-table-column>
                <el-table-column label="说明" min-width="280" show-overflow-tooltip>
                    <template slot-scope="scope">
                        <span style="color:#666666;font-size:12px;">{{scope.row.desc}}</span>
                    </template>
                </el-table-column>
            </el-table>
        </div>

        <!-- 底部说明 -->
        <div style="margin-top:16px;padding:12px 16px;background:#FAFAFA;border:1px solid #D6D6D6;border-radius:4px;color:#666666;font-size:14px;">
            <i class="el-icon-info" style="color:#333333;margin-right:4px;"></i>
            本看板仅统计现有 AI 模特图任务。生成流程正在调整，可用性以实际任务结果为准。
        </div>
    </div>
    `,
    data() {
        return {
            days: 7,
            overview: {
                taskTotal: 0, taskToday: 0,
                successCount: 0, failedCount: 0, processingCount: 0, pendingCount: 0,
                successRate: 0, avgCostMs: 0,
                publishedCount: 0, publishRate: 0,
                avgRating: 0, ratingCount: 0,
                rejectCount: 0, rejectRate: 0,
                poolCount: 0
            },
            trend: [],
            trendRequestVersion: 0,
            ratingDist: [],
            _trendChart: null,
            _pieChart: null,
            _barChart: null,
            _onResize: null
        };
    },
    computed: {
        detailTable() {
            const o = this.overview;
            return [
                { label: '累计任务总数', value: o.taskTotal, desc: '商家全部 AI 模特图任务（task_type=MODEL）', color: '#333333', bold: true },
                { label: '今日新增任务', value: o.taskToday, desc: '今日 00:00 后创建的任务数', color: '#555555' },
                { label: '成功任务数', value: o.successCount, desc: 'status=SUCCESS', color: '#333333' },
                { label: '失败任务数', value: o.failedCount, desc: 'status=FAILED / TIMEOUT', color: '#171717' },
                { label: '处理中任务数', value: o.processingCount, desc: 'status=PROCESSING', color: '#666666' },
                { label: '待处理任务数', value: o.pendingCount, desc: 'status=PENDING', color: '#777777' },
                { label: '成功率', value: (o.successRate * 100).toFixed(1) + '%', desc: '成功任务数 ÷ 累计任务总数', color: '#333333', bold: true },
                { label: '平均耗时', value: o.avgCostMs + ' ms', desc: '仅成功任务的平均耗时（cost_ms）', color: '#333333' },
                { label: '已发布到主图数', value: o.publishedCount, desc: 'published_item_id 非空的任务数', color: '#555555' },
                { label: '发布转化率', value: (o.publishRate * 100).toFixed(1) + '%', desc: '已发布数 ÷ 成功任务数', color: '#171717', bold: true },
                { label: '平均评分', value: o.avgRating ? o.avgRating.toFixed(2) : '0.00', desc: '商家五星评分均值（1-5）', color: '#666666' },
                { label: '评分数', value: o.ratingCount, desc: 'feedback_type=RATING 的反馈数', color: '#333333' },
                { label: '拒绝次数', value: o.rejectCount, desc: 'feedback_type=REJECT 的反馈数', color: '#171717' },
                { label: '拒绝率', value: (o.rejectRate * 100).toFixed(1) + '%', desc: '拒绝次数 ÷ (评分数 + 拒绝次数)', color: '#171717' },
                { label: '入池数', value: o.poolCount, desc: 'saved_to_pool=1 的反馈数（最终图入系统模特图池）', color: '#444444' }
            ];
        }
    },
    mounted() {
        this._onResize = () => {
            if (this._trendChart) this._trendChart.resize();
            if (this._pieChart) this._pieChart.resize();
            if (this._barChart) this._barChart.resize();
        };
        window.addEventListener('resize', this._onResize);
        this.loadOverview();
        this.loadTrend();
    },
    beforeDestroy() {
        window.removeEventListener('resize', this._onResize);
        if (this._trendChart) { this._trendChart.dispose(); this._trendChart = null; }
        if (this._pieChart) { this._pieChart.dispose(); this._pieChart = null; }
        if (this._barChart) { this._barChart.dispose(); this._barChart = null; }
    },
    methods: {
        loadOverview() {
            ZM.http.get('/merchant/dashboard/ai-overview').then(res => {
                if (ZMA.hasCompleteData('/merchant/dashboard/ai-overview', res)) {
                    this.overview = { ...this.overview, ...res };
                }
                this.$nextTick(() => this.renderStatusPie());
            }).catch(() => {
                this.$nextTick(() => this.renderStatusPie());
            });
            // 评分分布
            ZM.http.get('/merchant/dashboard/ai-rating-dist').then(res => {
                this.ratingDist = ZMA.hasCompleteData('/merchant/dashboard/ai-rating-dist', res) ? res : [];
                this.$nextTick(() => this.renderRatingBar());
            }).catch(() => {
                this.ratingDist = [];
                this.$nextTick(() => this.renderRatingBar());
            });
        },
        loadTrend() {
            const requestVersion = ++this.trendRequestVersion;
            const selectedDays = this.days;
            ZM.http.get('/merchant/dashboard/ai-trend', { params: { days: selectedDays } }).then(res => {
                if (requestVersion !== this.trendRequestVersion) return;
                this.trend = ZMA.hasCompleteData('/merchant/dashboard/ai-trend', res) ? res : [];
                this.$nextTick(() => this.renderTrendChart());
            }).catch(() => {
                if (requestVersion !== this.trendRequestVersion) return;
                this.trend = [];
                this.$nextTick(() => this.renderTrendChart());
            });
        },
        renderTrendChart() {
            const dom = document.getElementById('aiTrendChart');
            if (!dom) return;
            this._trendChart = ZMA.chart(dom, this.trend.length > 0);
            if (!this._trendChart) return;
            const list = this.trend;
            let dates = list.map(d => d.date || '');
            let totalData = list.map(d => Number.isFinite(d.total) ? d.total : null);
            let successData = list.map(d => Number.isFinite(d.success) ? d.success : null);
            let failedData = list.map(d => Number.isFinite(d.failed) ? d.failed : null);
            let costData = list.map(d => Number.isFinite(d.avgCostMs) ? d.avgCostMs : null);
            this._trendChart.setOption({
                tooltip: { trigger: 'axis' },
                legend: { data: ['任务总数', '成功数', '失败数', '平均耗时(ms)'] },
                grid: { left: '3%', right: '4%', bottom: '3%', containLabel: true },
                xAxis: { type: 'category', data: dates, boundaryGap: false },
                yAxis: [
                    { type: 'value', name: '任务数' },
                    { type: 'value', name: '耗时(ms)', position: 'right' }
                ],
                series: [
                    {
                        name: '任务总数', type: 'line', connectNulls: false, smooth: true, data: totalData,
                        itemStyle: { color: '#171717' },
                        lineStyle: { width: 2, type: 'solid' },
                        symbol: 'circle',
                        areaStyle: { color: ZMA.chartArea('#171717') }
                    },
                    {
                        name: '成功数', type: 'line', connectNulls: false, smooth: true, data: successData,
                        itemStyle: { color: '#8A8A8A' },
                        lineStyle: { width: 2, type: 'dashed' },
                        symbol: 'rect'
                    },
                    {
                        name: '失败数', type: 'line', connectNulls: false, smooth: true, data: failedData,
                        itemStyle: { color: '#5A5A5A' },
                        lineStyle: { width: 2, type: 'dotted' },
                        symbol: 'triangle'
                    },
                    {
                        name: '平均耗时(ms)', type: 'line', connectNulls: false, smooth: true, data: costData,
                        yAxisIndex: 1,
                        itemStyle: { color: '#B0B0B0' },
                        lineStyle: { width: 3, type: 'solid' },
                        symbol: 'diamond'
                    }
                ]
            });
        },
        renderStatusPie() {
            const dom = document.getElementById('aiStatusPie');
            if (!dom) return;
            const known = this.zmaReady('loadOverview', '/merchant/dashboard/ai-overview');
            const positive = ['successCount','failedCount','processingCount','pendingCount'].some(k => this.overview[k] > 0);
            this._pieChart = ZMA.chart(dom, known && positive, known ? '真实任务计数为 0，暂无状态分布。' : '任务统计未知，请等待加载或重试。');
            if (!this._pieChart) return;
            const o = this.overview;
            const data = [
                { name: '成功', value: o.successCount, color: '#171717' },
                { name: '失败', value: o.failedCount, color: '#5A5A5A' },
                { name: '处理中', value: o.processingCount, color: '#8A8A8A' },
                { name: '待处理', value: o.pendingCount, color: '#B0B0B0' }
            ];
            this._pieChart.setOption({
                tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
                legend: { bottom: 0, left: 'center', formatter: name => { const row = data.find(d => d.name === name); return row ? name + ' ' + row.value : name; } },
                series: [{
                    type: 'pie',
                    stillShowZeroSum: false,
                    radius: ['40%', '65%'],
                    center: ['50%', '45%'],
                    label: { show: false },
                    labelLine: { show: false },
                    data: data.map(d => ({ name: d.name, value: d.value, itemStyle: { color: d.color } }))
                }]
            });
        },
        renderRatingBar() {
            const dom = document.getElementById('aiRatingBar');
            if (!dom) return;
            this._barChart = ZMA.chart(dom, this.ratingDist.length > 0);
            if (!this._barChart) return;
            const dist = this.ratingDist;
            const labels = dist.map(d => d.star + '星');
            const counts = dist.map(d => d.count);
            const colors = ['#171717', '#5A5A5A', '#8A8A8A', '#B0B0B0', '#D0D0D0'];
            this._barChart.setOption({
                tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
                grid: { left: '3%', right: '4%', bottom: '3%', containLabel: true },
                xAxis: { type: 'category', data: labels },
                yAxis: { type: 'value', name: '评分数' },
                series: [{
                    type: 'bar',
                    data: counts.map((v, i) => ({ value: v, itemStyle: { color: colors[i] || '#555555' } })),
                    barWidth: '50%',
                    label: { show: true, position: 'top' }
                }]
            });
        }
    }
});
