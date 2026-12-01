// 库存管理页面组件
Vue.component('goods-stock-page', {
    template: `
    <div>
        <p class="zma-help">库存按具体 SKU 管理；每次调整会校验库存版本并记录操作。</p>
        <!-- 低库存预警 -->
        <legacy-return-receipts></legacy-return-receipts>
        <div class="page-card" style="margin-bottom:20px;">
            <div class="page-header" style="display:flex;justify-content:space-between;align-items:center;">
                <h3><i class="el-icon-warning" style="color:#171717;"></i> 低库存预警</h3>
                <div>
                    <span style="font-size:14px;color:#666666;margin-right:10px;">预警阈值</span>
                    <el-input-number aria-label="低库存预警阈值" v-model="threshold" :min="1" :max="1000" size="small" style="width:120px;"></el-input-number>
                    <el-button type="danger" size="small" @click="loadLowStock" style="margin-left:10px;">查询</el-button>
                </div>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <el-table :empty-text="zmaEmptyText" :data="lowStockItems" v-loading="lowLoading" size="small" style="width:100%;">
                <el-table-column prop="itemId" label="商品ID" width="100"></el-table-column>
                <el-table-column prop="productName" label="商品名称" min-width="160" show-overflow-tooltip></el-table-column>
                <el-table-column label="SKU规格" min-width="150" show-overflow-tooltip>
                    <template slot-scope="scope">{{scope.row.skuName || scope.row.skuCode || ('SKU '+scope.row.skuId)}}</template>
                </el-table-column>
                <el-table-column label="SKU库存" width="100">
                    <template slot-scope="scope">
                        <span style="color:#171717;font-weight:bold;">{{scope.row.stock}}</span>
                    </template>
                </el-table-column>
                <el-table-column label="操作" width="160">
                    <template slot-scope="scope">
                        <el-button type="text" size="small" @click="openAdjust(scope.row)">调整 SKU</el-button>
                    </template>
                </el-table-column>
            </el-table>
            <div v-if="!lowLoading && lowStockItems.length===0 && !zmaUnknown" style="text-align:center;padding:20px;color:#171717;">
                <i class="el-icon-success"></i> 暂无低库存商品
            </div>
        </div>

        <!-- 库存列表 -->
        <div class="page-card">
            <div class="page-header" style="display:flex;justify-content:space-between;align-items:center;">
                <h3>库存管理</h3>
                <el-input v-model="keyword" label="搜索商品或SKU" placeholder="搜索商品、规格或SKU编码" size="small" style="width:260px;" clearable prefix-icon="el-icon-search" @clear="currentPage=1;loadStock()" @keyup.enter.native="currentPage=1;loadStock()">
                </el-input>
            </div>
            <el-table :empty-text="zmaEmptyText" :data="stockList" v-loading="stockLoading" size="small" style="width:100%;">
                <el-table-column prop="itemId" label="商品ID" width="100"></el-table-column>
                <el-table-column prop="productName" label="商品名称" min-width="160" show-overflow-tooltip></el-table-column>
                <el-table-column prop="skuId" label="SKU ID" width="100"></el-table-column>
                <el-table-column prop="skuCode" label="SKU编码" min-width="140" show-overflow-tooltip></el-table-column>
                <el-table-column label="规格" min-width="130" show-overflow-tooltip>
                    <template slot-scope="scope">{{scope.row.skuName || scope.row.skuCode || ('SKU '+scope.row.skuId)}}</template>
                </el-table-column>
                <el-table-column prop="price" label="价格(分)" width="100"></el-table-column>
                <el-table-column label="SKU库存" width="100">
                    <template slot-scope="scope">
                        <span :style="{color: scope.row.stock <= threshold ? '#171717' : '#171717', fontWeight:'bold'}">{{scope.row.stock}}</span>
                    </template>
                </el-table-column>
                <el-table-column label="SKU状态" width="90">
                    <template slot-scope="scope"><el-tag :type="scope.row.skuStatus===1?'success':'info'" size="mini">{{scope.row.skuStatus===1?'启用':'停用'}}</el-tag></template>
                </el-table-column>
                <el-table-column label="操作" width="200">
                    <template slot-scope="scope">
                        <el-button type="text" size="small" @click="openAdjust(scope.row)">调整库存</el-button>
                    </template>
                </el-table-column>
            </el-table>
            <div style="margin-top:15px;text-align:right;display:flex;align-items:center;justify-content:flex-end;gap:8px;">
                <span v-if="!zmaUnknown" style="font-size:14px;color:#666666;">共 {{stockTotal}} 条 / 共 {{stockTotalPages}} 页，当前第 {{currentPage}} 页</span>
                <el-pagination background layout="prev, pager, next, jumper" :pager-count="11" :total="stockTotal" :page-size="pageSize" :current-page.sync="currentPage" @current-change="loadStock"></el-pagination>
            </div>
        </div>

        <!-- 库存调整对话框 -->
        <el-dialog title="调整 SKU 库存" :visible.sync="adjustVisible" width="450px">
            <div v-if="adjustItem" style="margin-bottom:15px;">
                <p><strong>商品：</strong>{{adjustItem.productName}}</p>
                <p><strong>规格：</strong>{{adjustItem.skuName || adjustItem.skuCode || ('SKU '+adjustItem.skuId)}}（SKU {{adjustItem.skuId}}）</p>
                <p><strong>当前库存：</strong>{{adjustItem.stock}}</p>
            </div>
            <el-form label-width="100px">
                <el-form-item label="设置库存">
                    <el-input-number v-model="targetStock" :min="0" :step="1" style="width:200px;"></el-input-number>
                    <div style="font-size:12px;color:#666666;margin-top:5px;">只调整当前规格；库存版本变化时需刷新后重试。</div>
                </el-form-item>
            </el-form>
            <span slot="footer">
                <el-button @click="adjustVisible=false">取消</el-button>
                <el-button type="primary" @click="doAdjust" :loading="adjustLoading">确认</el-button>
            </span>
        </el-dialog>
    </div>
    `,
    data() {
        return {
            threshold: 10,
            lowStockItems: [],
            lowLoading: false,
            lowStockRequestVersion: 0,
            stockList: [],
            stockLoading: false,
            stockTotal: 0,
            stockRequestVersion: 0,
            currentPage: 1,
            pageSize: 10,
            keyword: '',
            adjustVisible: false,
            adjustItem: null,
            targetStock: 0,
            adjustVersion: 0,
            adjustLoading: false,
            adjustAttempt: null
        };
    },
    computed: {
        stockTotalPages() { return Math.ceil(this.stockTotal / this.pageSize) || 1; }
    },
    watch: {},
    mounted() {
        this.loadLowStock();
        this.loadStock();
    },
    methods: {
        loadLowStock() {
            const requestVersion = ++this.lowStockRequestVersion;
            this.lowLoading = true;
            const params = { page: 1, size: 200, lowStockThreshold: this.threshold };
            ZM.http.get('/items/admin/stock/skus', { params }).then(res => {
                if (requestVersion !== this.lowStockRequestVersion) return;
                console.log('[低库存] 响应:', JSON.stringify(res));
                let data = res;
                if (res && res.data) data = res.data;
                this.lowStockItems = Array.isArray(data) ? data : (data && data.list ? data.list : []);
                this.lowLoading = false;
            }).catch(err => {
                if (requestVersion !== this.lowStockRequestVersion) return;
                this.lowLoading = false;
                this.lowStockItems = [];
                console.error('[低库存] 请求失败:', err);
                const status = err.response && err.response.status;
                if (status === 403) {
                    this.$message.error('当前账号无权限访问低库存预警');
                }
            });
        },
        loadStock() {
            const requestVersion = ++this.stockRequestVersion;
            this.stockLoading = true;
            const params = { page: this.currentPage, size: this.pageSize };
            if (this.keyword) params.keyword = this.keyword;
            ZM.http.get('/items/admin/stock/skus', {
                params: params
            }).then(res => {
                if (requestVersion !== this.stockRequestVersion) return;
                let data = res;
                if (res && res.data && res.data.list) data = res.data;
                this.stockList = data && data.list ? data.list : (Array.isArray(data) ? data : []);
                this.stockTotal = data && data.total ? data.total : 0;
                this.stockLoading = false;
                // 边界检查：当前页超出总页数时回退到最后一页（防止越界后无法返回）
                const tp = Math.ceil(this.stockTotal / this.pageSize) || 1;
                if (this.currentPage > tp) {
                    this.currentPage = tp;
                    this.loadStock();
                }
            }).catch(err => {
                if (requestVersion !== this.stockRequestVersion) return;
                this.stockLoading = false;
                this.stockList = [];
                this.stockTotal = 0;
                const status = err.response && err.response.status;
                if (status === 403) {
                    this.$message.error('当前账号无权限访问库存列表');
                }
            });
        },
        openAdjust(item) {
            this.adjustVersion++;
            this.adjustItem = item;
            this.targetStock = item.stock;
            this.adjustAttempt = null;
            this.adjustVisible = true;
        },
        operationKey() {
            const random = Math.random().toString(36).slice(2, 12);
            return 'stock-' + Date.now().toString(36) + '-' + random;
        },
        doAdjust() {
            if (!this.adjustVisible || this.adjustLoading) return;
            if (!Number.isSafeInteger(Number(this.targetStock)) || this.targetStock < 0) {
                this.$message.warning('库存不能为负数');
                return;
            }
            if (Number(this.targetStock) === Number(this.adjustItem.stock)) {
                this.$message.warning('库存未变化');
                return;
            }
            const requestVersion = this.adjustVersion;
            const item = this.adjustItem;
            const targetStock = Number(this.targetStock);
            this.adjustLoading = true;
            const fingerprint = JSON.stringify({ skuId: item.skuId, targetStock, revision: item.revision });
            if (!this.adjustAttempt || this.adjustAttempt.fingerprint !== fingerprint) {
                this.adjustAttempt = { fingerprint, key: this.operationKey() };
            }
            const request = ZM.http.put('/items/admin/stock/skus/' + item.skuId,
                { targetStock, expectedRevision: Number(item.revision) },
                { headers: { 'Idempotency-Key': this.adjustAttempt.key } });
            request.then(() => {
                this.adjustLoading = false;
                this.$message.success('库存设置成功');
                if (requestVersion === this.adjustVersion) {
                    this.adjustVisible = false;
                    this.adjustAttempt = null;
                }
                this.loadStock();
                this.loadLowStock();
            }).catch(err => {
                this.adjustLoading = false;
                if (requestVersion === this.adjustVersion) {
                    if (err && err.response && err.response.status === 409) {
                        this.adjustVisible = false;
                        this.$message.error('库存版本已变化，请刷新后重新调整');
                        this.loadStock();
                        this.loadLowStock();
                    } else {
                        this.$message.error('库存设置失败，可安全重试');
                    }
                }
            });
        }
    }
});
