// 订单列表页面组件
Vue.component('order-list-page', {
    mixins: [ZMA.pagedList('/orders/merchant/page', ({ search }) => ({
        orderId: search.orderId.trim() || undefined, status: search.status === '' ? undefined : search.status
    }))],
    template: `
    <div>
        <!-- 订单统计卡片 -->
        <div v-if="!zmaUnknown" class="stat-cards" style="margin-bottom:16px;">
            <div class="stat-card">
                <div class="stat-icon red"><i class="el-icon-s-order"></i></div>
                <div class="stat-info">
                    <div class="stat-label">今日新单</div>
                    <div class="stat-value">{{orderStats.todayNew || 0}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon orange"><i class="el-icon-time"></i></div>
                <div class="stat-info">
                    <div class="stat-label">待发货</div>
                    <div class="stat-value">{{orderStats.pendingShip || 0}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon blue"><i class="el-icon-truck"></i></div>
                <div class="stat-info">
                    <div class="stat-label">已发货</div>
                    <div class="stat-value">{{orderStats.shipped || 0}}</div>
                </div>
            </div>
            <div class="stat-card">
                <div class="stat-icon green"><i class="el-icon-circle-check"></i></div>
                <div class="stat-info">
                    <div class="stat-label">退货审核中</div>
                    <div class="stat-value">{{orderStats.refunding || 0}}</div>
                </div>
            </div>
        </div>

        <div class="page-card">
            <div class="page-header">
                <h3>订单列表</h3>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <!-- 搜索栏 -->
            <div class="search-bar">
                <el-input v-model="search.orderId" @keyup.enter.native="applySearch" label="订单号" placeholder="订单号" size="small" clearable></el-input>
                <el-select v-model="search.status" aria-label="订单状态" placeholder="订单状态" size="small" clearable>
                    <el-option label="待付款" :value="1"></el-option>
                    <el-option label="待发货" :value="2"></el-option>
                    <el-option label="已到货" :value="3"></el-option>
                    <el-option label="已完成" :value="4"></el-option>
                    <el-option label="已关闭" :value="5"></el-option>
                    <el-option label="已评价" :value="6"></el-option>
                    <el-option label="退货审核中" :value="7"></el-option>
                    <el-option label="退货被拒绝" :value="8"></el-option>
                </el-select>
                <el-button type="primary" size="small" icon="el-icon-search" @click="applySearch">搜索</el-button>
                <el-button size="small" @click="resetSearch">重置</el-button>
            </div>
            <!-- 表格 -->
            <el-table :empty-text="zmaEmptyText" :data="rows" border stripe v-loading="loading" style="width:100%">
                <el-table-column prop="id" label="订单号" width="180" align="center"></el-table-column>
                <el-table-column label="下单用户" width="100" align="center">
                    <template slot-scope="scope">
                        <span>{{scope.row.userId || '-'}}</span>
                    </template>
                </el-table-column>
                <el-table-column label="商品信息" min-width="200">
                    <template slot-scope="scope">
                        <span>{{scope.row.itemName || '-'}}</span>
                        <el-tag v-if="isItemDeleted(scope.row.itemName)" type="danger" size="mini" style="margin-left:6px;">商品已被删除</el-tag>
                        <span v-if="scope.row.itemCount"> ({{scope.row.itemCount}}件)</span>
                    </template>
                </el-table-column>
                <el-table-column label="订单金额" width="110" align="center">
                    <template slot-scope="scope">&yen;{{formatMoney(scope.row.totalFee)}}</template>
                </el-table-column>
                <el-table-column label="状态" width="100" align="center">
                    <template slot-scope="scope">
                        <el-tag :type="statusTagType(scope.row.status)" size="small">{{statusText(scope.row.status)}}</el-tag>
                    </template>
                </el-table-column>
                <el-table-column label="下单时间" width="170" align="center">
                    <template slot-scope="scope">{{formatDate(scope.row.createTime || scope.row.createdTime)}}</template>
                </el-table-column>
                <el-table-column label="操作" width="280" align="center" fixed="right">
                    <template slot-scope="scope">
                        <el-button size="mini" @click="viewDetail(scope.row)">详情</el-button>
                        <template v-if="!scope.row.packageAware && scope.row.status===2 && scope.row.orderType!==2">
                            <el-tag v-if="scope.row.crossShopOrder" size="mini" type="warning">跨店订单暂不支持发货</el-tag>
                            <el-button v-else size="mini" type="primary" @click="handleShip(scope.row)">发货</el-button>
                        </template>
                        <el-button size="mini" type="success" v-if="!scope.row.packageAware && scope.row.status===7" :disabled="loading || !!returnReviews[scope.row.id]" @click="handleApproveReturn(scope.row)">通过退货</el-button>
                        <el-button size="mini" type="danger" v-if="!scope.row.packageAware && scope.row.status===7" :disabled="loading || !!returnReviews[scope.row.id]" @click="handleRejectReturn(scope.row)">拒绝退货</el-button>
                    </template>
                </el-table-column>
            </el-table>
            <!-- 分页 -->
            <div style="margin-top:16px;text-align:right;display:flex;align-items:center;justify-content:flex-end;gap:8px;">
                <span v-if="listReady" style="font-size:14px;color:#666666;">共 {{total}} 条 / 共 {{Math.ceil(total/pageSize)||1}} 页</span>
                <el-pagination background layout="prev, pager, next, jumper" :total="total" :page-size="pageSize" :current-page="currentPage" @current-change="changePage"></el-pagination>
            </div>
        </div>

        <!-- 订单详情弹窗 -->
        <el-dialog title="订单详情" :visible.sync="detailVisible" width="780px">
            <div class="order-detail" v-if="currentOrder"><store-packages v-if="currentOrder.packageAware" merchant :order-id="currentOrder.id" @changed="refreshPackageOrder"></store-packages>
                <div class="detail-row"><div class="detail-label">订单号：</div><div class="detail-value">{{currentOrder.id}}</div></div>
                <div class="detail-row"><div class="detail-label">下单用户：</div><div class="detail-value">{{currentOrder.userId}}</div></div>
                <div class="detail-row"><div class="detail-label">订单状态：</div><div class="detail-value"><el-tag :type="statusTagType(currentOrder.status)" size="small">{{statusText(currentOrder.status)}}</el-tag></div></div>
                <div class="detail-row"><div class="detail-label">订单金额：</div><div class="detail-value" style="color:#171717;font-weight:bold;">&yen;{{formatMoney(currentOrder.totalFee)}}</div></div>
                <div class="detail-row" v-if="currentOrder.postFee != null"><div class="detail-label">运费：</div><div class="detail-value" style="color:#333333;">&yen;{{formatMoney(currentOrder.postFee)}}（商家承担）</div></div>
                <div class="detail-row"><div class="detail-label">下单时间：</div><div class="detail-value">{{formatDate(currentOrder.createTime || currentOrder.createdTime)}}</div></div>
                <div class="detail-row"><div class="detail-label">支付时间：</div><div class="detail-value">{{formatDate(currentOrder.payTime || currentOrder.paymentTime)}}</div></div>
                <div class="detail-row" v-if="currentOrder.consignTime"><div class="detail-label">发货时间：</div><div class="detail-value">{{formatDate(currentOrder.consignTime)}}</div></div>
                <div class="detail-row" v-if="currentOrder.closeTime"><div class="detail-label">关闭时间：</div><div class="detail-value">{{formatDate(currentOrder.closeTime)}}</div></div>
                <el-divider></el-divider>
                <h4 style="margin-bottom:10px;">商品列表</h4>
                <el-table :empty-text="zmaEmptyText" :data="currentOrder.orderDetails || []" border size="small">
                    <el-table-column label="商品名称" min-width="150">
                        <template slot-scope="scope">
                            <span>{{scope.row.name}}</span>
                            <el-tag v-if="isItemDeleted(scope.row.name)" type="danger" size="mini" style="margin-left:6px;">商品已被删除</el-tag>
                        </template>
                    </el-table-column>
                    <el-table-column prop="price" label="售价" width="100" align="center">
                        <template slot-scope="scope">&yen;{{formatMoney(scope.row.price)}}</template>
                    </el-table-column>
                    <el-table-column prop="costPrice" label="成本价" width="100" align="center" v-if="currentOrder.orderDetails && currentOrder.orderDetails[0] && currentOrder.orderDetails[0].costPrice != null">
                        <template slot-scope="scope">&yen;{{formatMoney(scope.row.costPrice)}}</template>
                    </el-table-column>
                    <el-table-column prop="num" label="数量" width="80" align="center"></el-table-column>
                    <el-table-column label="小计" width="100" align="center">
                        <template slot-scope="scope">&yen;{{formatMoney(scope.row.price * scope.row.num)}}</template>
                    </el-table-column>
                </el-table>
                <template v-if="returnReceiptLines.length">
                    <el-divider></el-divider>
                    <h4>登记退货收货</h4>
                    <p>实际收到商品后再登记。库存恢复完成后，数量会计入「已入库」。</p>
                    <el-table :data="returnReceiptLines" size="small" border>
                        <el-table-column prop="name" label="商品" min-width="130"></el-table-column>
                        <el-table-column prop="skuId" label="SKU" min-width="120"></el-table-column>
                        <el-table-column prop="registered" label="已登记" width="80"></el-table-column>
                        <el-table-column prop="restored" label="已入库" width="80"></el-table-column>
                        <el-table-column prop="remaining" label="可收数量" width="90"></el-table-column>
                        <el-table-column label="本次实收" min-width="120">
                            <template slot-scope="scope">
                                <el-input-number v-model="returnReceiptQuantities[scope.row.orderDetailId]"
                                    :min="0" :max="scope.row.remaining" :precision="0" :controls="false" size="mini"
                                    :aria-label="'本次实收 SKU ' + scope.row.skuId"
                                    :disabled="receiptSubmitting || !!receiptAttempt || scope.row.remaining === 0"
                                    style="width:95px"></el-input-number>
                            </template>
                        </el-table-column>
                    </el-table>
                    <div style="margin-top:12px;">
                        <el-button type="primary" size="small" v-if="receiptAttempt || returnReceiptLines.some(line => line.remaining > 0)"
                            :loading="receiptSubmitting" @click="submitReturnReceipt">
                            {{ receiptAttempt ? '重试上一笔登记' : '登记退货收货' }}
                        </el-button>
                        <el-button size="small" :disabled="receiptSubmitting" @click="viewDetail(currentOrder)">刷新收货状态</el-button>
                    </div>
                </template>
                <!-- 物流信息 -->
                <template v-if="currentOrder.logistics">
                    <el-divider></el-divider>
                    <h4 style="margin-bottom:10px;">物流信息</h4>
                    <div class="detail-row" v-if="currentOrder.logistics.logisticsCompany"><div class="detail-label">物流公司：</div><div class="detail-value">{{currentOrder.logistics.logisticsCompany}}</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.logisticsNumber"><div class="detail-label">物流单号：</div><div class="detail-value">{{currentOrder.logistics.logisticsNumber}}</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.trackingUrl"><div class="detail-label">追踪链接：</div><div class="detail-value"><a :href="currentOrder.logistics.trackingUrl" target="_blank" style="color:#171717;">查看物流</a></div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.shipFromText"><div class="detail-label">发货地：</div><div class="detail-value">{{currentOrder.logistics.shipFromText}}</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.weight"><div class="detail-label">包裹重量：</div><div class="detail-value">{{currentOrder.logistics.weight}} 克</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.shippingFee != null"><div class="detail-label">运费：</div><div class="detail-value" style="color:#333333;">&yen;{{formatMoney(currentOrder.logistics.shippingFee)}}</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.contact"><div class="detail-label">收件人：</div><div class="detail-value">{{currentOrder.logistics.contact}} {{currentOrder.logistics.mobile}}</div></div>
                    <div class="detail-row" v-if="currentOrder.logistics.province"><div class="detail-label">收货地址：</div><div class="detail-value">{{currentOrder.logistics.province}} {{currentOrder.logistics.city}} {{currentOrder.logistics.town}} {{currentOrder.logistics.street}}</div></div>
                </template>
            </div>
        </el-dialog>

        <!-- 发货弹窗（填写物流信息） -->
        <el-dialog title="订单发货" :visible.sync="shipVisible" width="500px" :close-on-click-modal="false">
            <el-form :model="shipForm" label-width="100px" size="small">
                <el-form-item label="订单号">
                    <span style="color:#666666;">{{shipForm.orderId}}</span>
                </el-form-item>
                <el-form-item label="物流公司">
                    <el-select v-model="shipForm.logisticsCompany" aria-label="选择或输入物流公司" placeholder="选择或输入物流公司" filterable allow-create default-first-option style="width:100%">
                        <el-option label="顺丰速运" value="顺丰速运"></el-option>
                        <el-option label="中通快递" value="中通快递"></el-option>
                        <el-option label="圆通速递" value="圆通速递"></el-option>
                        <el-option label="韵达快递" value="韵达快递"></el-option>
                        <el-option label="申通快递" value="申通快递"></el-option>
                        <el-option label="百世快递" value="百世快递"></el-option>
                        <el-option label="京东物流" value="京东物流"></el-option>
                        <el-option label="EMS" value="EMS"></el-option>
                        <el-option label="DHL" value="DHL"></el-option>
                        <el-option label="FedEx" value="FedEx"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="物流单号">
                    <el-input v-model="shipForm.logisticsNumber" label="请输入物流单号" placeholder="请输入物流单号"></el-input>
                </el-form-item>
                <el-form-item label="追踪链接">
                    <el-input v-model="shipForm.trackingUrl" label="可选，国际物流常用URL追踪" placeholder="可选，国际物流常用URL追踪"></el-input>
                </el-form-item>
                <div style="margin:8px 0 0 100px;color:#666666;font-size:12px;">
                    不填物流信息将走"模拟发货"流程（直接到货）。填写后物流记录将同步更新。
                </div>
            </el-form>
            <span slot="footer">
                <el-button @click="shipVisible=false">取 消</el-button>
                <el-button type="primary" @click="submitShip" :loading="shipLoading">确认发货</el-button>
            </span>
        </el-dialog>

        <!-- 销售趋势与热销商品 -->
        <div class="chart-row zma-order-charts">
            <div class="page-card" style="flex:1;">
                <div style="font-size:16px;font-weight:bold;margin-bottom:10px;">销售趋势（近7天）</div>
                <div id="orderSalesChart" style="height:320px;"></div>
            </div>
            <div class="page-card" style="flex:1;">
                <div style="font-size:16px;font-weight:bold;margin-bottom:10px;">热销商品排行</div>
                <div id="orderTopItemsChart" style="height:320px;"></div>
            </div>
        </div>
    </div>
    `,
    data() {
        return {
            statsRequestVersion: 0,
            search: { orderId: '', status: null },
            orderStats: { todayNew: 0, pendingShip: 0, shipped: 0, refunding: 0 },
            detailVisible: false,
            currentOrder: null,
            detailRequestVersion: 0,
            returnReceiptQuantities: {},
            receiptAttempt: null,
            receiptSubmitting: false,
            shipVisible: false,
            shipLoading: false,
            returnReviews: {},
            shipForm: { orderId: null, logisticsCompany: '', logisticsNumber: '', trackingUrl: '' }
        };
    },
    computed: {
        returnReceiptLines() {
            return this.currentOrder?.returnReceiptLines || [];
        },
    },
    mounted() {
        this.loadPage();
        this.loadStats();
        this.loadSalesTrend();
        this.loadTopItems();
    },
    methods: {
        formatMoney(val) { return ZM.formatMoney(val); },
        formatDate(val) { return ZM.formatDate(val); },
        statusText(s) {
            const map = { 1: '待付款', 2: '待发货', 3: '已到货', 4: '已完成', 5: '已关闭', 6: '已评价', 7: '退货审核中', 8: '退货被拒绝' };
            return map[s] || '未知';
        },
        statusTagType(s) {
            const map = { 1: 'warning', 2: 'danger', 3: '', 4: 'success', 5: 'info', 6: 'success', 7: 'warning', 8: 'danger' };
            return map[s] || '';
        },
        // 判断商品是否已被物理删除（后端在商品删除时会把 order_detail.name 改写为"【原商品名】商品已删除"）
        isItemDeleted(name) {
            return !!name && name.indexOf('】商品已删除') >= 0;
        },
        loadStats() {
            const requestVersion = ++this.statsRequestVersion;
            ZM.http.get('/orders/merchant/stats').then(res => {
                if (requestVersion !== this.statsRequestVersion) return;
                if (res) {
                    this.orderStats = {
                        todayNew: res.todayNew || 0,
                        pendingShip: res.pendingShip || 0,
                        shipped: res.shipped || 0,
                        refunding: res.refunding || 0
                    };
                }
            }).catch(() => {});
        },
        resetSearch() {
            this.search = { orderId: '', status: null };
            return this.applySearch();
        },
        refreshPackageOrder() {
            this.loadData();
            if (this.currentOrder) this.viewDetail(this.currentOrder);
        },
        viewDetail(row) {
            if (this.receiptSubmitting) return;
            const requestVersion = ++this.detailRequestVersion;
            const apply = order => {
                if (requestVersion !== this.detailRequestVersion) return;
                this.currentOrder = order;
                this.returnReceiptQuantities = Object.fromEntries(this.returnReceiptLines.map(line => [line.orderDetailId, 0]));
                this.receiptAttempt = this.returnReceiptLines.length ? this.loadReceiptAttempt(order.id) : null;
                this.detailVisible = true;
            };
            return ZM.http.get('/orders/merchant/' + row.id).then(res => apply(res || row)).catch(() => {
                apply({ ...row, returnReceiptLines: [] });
                this.$message.error('订单详情加载失败');
            });
        },
        receiptStorageKey(orderId) {
            return 'zmall-return-receipt:' + ZM.getUser().userId + ':' + orderId;
        },
        loadReceiptAttempt(orderId) {
            try {
                return JSON.parse(sessionStorage.getItem(this.receiptStorageKey(orderId)));
            } catch {
                return null;
            }
        },
        async submitReturnReceipt() {
            if (this.receiptSubmitting || !this.returnReceiptLines.length) return;
            const order = this.currentOrder;
            const storageKey = this.receiptStorageKey(order.id);
            let attempt = this.receiptAttempt;
            if (!attempt) {
                const lines = this.returnReceiptLines.map(line => ({
                    id: line.orderDetailId,
                    quantity: this.returnReceiptQuantities[line.orderDetailId] || 0,
                    remaining: line.remaining
                })).filter(line => line.quantity !== 0);
                if (!lines.length || lines.some(line => !/^[1-9]\d{0,18}$/.test(line.id)
                        || !Number.isInteger(line.quantity) || line.quantity < 1 || line.quantity > line.remaining)) {
                    this.$message.warning('请输入有效的本次实收数量');
                    return;
                }
                const key = 'receipt-' + Array.from(crypto.getRandomValues(new Uint8Array(16)),
                    value => value.toString(16).padStart(2, '0')).join('');
                // Send exact decimal JSON integers, including IDs beyond JavaScript's safe integer range.
                const body = '{"lines":[' + lines.map(line =>
                    '{"orderDetailId":' + line.id + ',"quantity":' + line.quantity + '}').join(',') + ']}';
                attempt = { key, body };
                try {
                    sessionStorage.setItem(storageKey, JSON.stringify(attempt));
                } catch {
                    this.$message.error('无法保存登记凭证，请检查浏览器存储后重试');
                    return;
                }
                this.receiptAttempt = attempt;
            }
            this.receiptSubmitting = true;
            let refresh = false;
            try {
                const result = await ZM.http.post('/orders/merchant/' + order.id + '/return-receipts', attempt.body, {
                    headers: { 'Idempotency-Key': attempt.key, 'Content-Type': 'application/json' }
                });
                if (!result?.receiptId) throw new Error('Missing receipt identifier');
                this.$message.success(result.status === 'SUCCEEDED' ? '退货已入库' : '已登记实收，库存恢复处理中');
                refresh = true;
            } catch (error) {
                const status = error.response?.status;
                refresh = [400, 403, 409].includes(status);
                this.$message.error(refresh ? (error.response.data?.msg || '收货登记被拒绝，请核对订单')
                    : '登记结果暂未确认，请重试上一笔登记');
            } finally {
                this.receiptSubmitting = false;
            }
            if (refresh) {
                sessionStorage.removeItem(storageKey);
                this.receiptAttempt = null;
                await this.viewDetail(order);
            }
        },
        handleShip(row) {
            if (row.crossShopOrder) return;
            this.shipForm = {
                orderId: row.id,
                logisticsCompany: '',
                logisticsNumber: '',
                trackingUrl: ''
            };
            this.shipVisible = true;
        },
        submitShip() {
            // 物流公司与单号必须成对填写
            const hasCompany = !!this.shipForm.logisticsCompany;
            const hasNumber = !!this.shipForm.logisticsNumber;
            if (hasCompany !== hasNumber) {
                this.$message.warning('物流公司与物流单号需同时填写，或同时留空走模拟发货');
                return;
            }
            this.$confirm('确认发货？填写了物流信息将同步到物流记录', '提示', { type: 'warning' }).then(() => {
                this.shipLoading = true;
                const body = {
                    logisticsCompany: this.shipForm.logisticsCompany || null,
                    logisticsNumber: this.shipForm.logisticsNumber || null,
                    trackingUrl: this.shipForm.trackingUrl || null
                };
                ZM.http.put('/orders/merchant/' + this.shipForm.orderId + '/ship', body).then(() => {
                    this.shipLoading = false;
                    this.shipVisible = false;
                    this.$message.success('发货成功');
                    this.loadPage();
                    this.loadStats();
                }).catch(error => {
                    this.shipLoading = false;
                    const message = error.response && error.response.data && error.response.data.msg;
                    this.$message.error(message || '发货失败');
                });
            }).catch(() => {});
        },
        handleApproveReturn(row) {
            return this.reviewReturn(row, 'approve-return', '确定通过退货申请并退回余额？', '已通过退货申请');
        },
        handleRejectReturn(row) {
            return this.reviewReturn(row, 'reject-return', '确定拒绝退货申请？用户可再次申请退货', '已拒绝退货申请');
        },
        async reviewReturn(row, action, prompt, successMessage) {
            const id = row.id;
            if (this.loading || this.returnReviews[id] || !this.rows.some(order => order.id === id && order.status === 7)) return;
            this.$set(this.returnReviews, id, true);
            try {
                const confirmed = await this.$confirm(prompt, '提示', { type: 'warning' }).then(() => true, () => false);
                if (!confirmed) return;
                await ZM.http.put('/orders/merchant/' + id + '/' + action);
                this.$message.success(successMessage);
                this.loadStats();
                await this.loadPage();
            } catch (error) {
                if (error.response?.status === 409) {
                    this.$message.warning('订单状态已变化，正在刷新列表');
                    await this.loadPage();
                } else {
                    this.$message.error('操作失败');
                }
            } finally {
                this.$delete(this.returnReviews, id);
            }
        },
        loadSalesTrend() {
            ZM.http.get('/orders/merchant/sales-trend').then(res => {
                this.renderSalesTrendChart(res || []);
            }).catch(() => { this.renderSalesTrendChart([]); });
        },
        renderSalesTrendChart(data) {
            const chartDom = document.getElementById('orderSalesChart');
            if (!chartDom) return;
            const chart = ZMA.chart(chartDom, Array.isArray(data) && data.length > 0);
            if (!chart) return;
            const list = Array.isArray(data) ? data : [];
            const days = list.map(d => d.date || '');
            const salesData = list.map(d => d.sales ? d.sales / 100 : 0);
            const orderData = list.map(d => d.orders || 0);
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
                        name: '销售额', type: 'line', smooth: true, data: salesData,
                        itemStyle: { color: '#171717' },
                        lineStyle: { width: 2, type: 'solid' },
                        symbol: 'circle',
                        areaStyle: { color: ZMA.chartArea('#171717') }
                    },
                    {
                        name: '订单量', type: 'line', smooth: true, yAxisIndex: 1, data: orderData,
                        itemStyle: { color: '#8A8A8A' },
                        lineStyle: { width: 2, type: 'dashed' },
                        symbol: 'rect',
                        areaStyle: { color: ZMA.chartArea('#8A8A8A') }
                    }
                ]
            });
        },
        loadTopItems() {
            ZM.http.get('/orders/merchant/top-items').then(res => {
                this.renderTopItemsChart(res || []);
            }).catch(() => { this.renderTopItemsChart([]); });
        },
        renderTopItemsChart(data) {
            const chartDom = document.getElementById('orderTopItemsChart');
            if (!chartDom) return;
            const chart = ZMA.chart(chartDom, Array.isArray(data) && data.length > 0);
            if (!chart) return;
            const items = Array.isArray(data) ? data.slice(0, 5) : [];
            const names = items.map(i => i.name || '商品');
            const values = items.map(i => i.sold || 0);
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
                    label: { show: true, position: 'right', formatter: '{c}件' }
                }]
            });
        }
    }
});

