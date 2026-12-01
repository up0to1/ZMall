// Feed推送管理页面组件
Vue.component('feed-manage-page', {
    mixins: [ZMA.pagedList('/shop/feed/page', 'keyword')],
    template: `
    <div>
        <div class="page-card">
            <div class="page-header" style="display:flex;justify-content:space-between;align-items:center;">
                <h3>推送管理</h3>
                <el-button type="primary" size="small" icon="el-icon-plus" @click="openCreate">发布推送</el-button>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <div class="search-bar" style="margin-bottom:15px;">
                <el-input v-model="searchValue" @keyup.enter.native="applySearch" @clear="resetSearch" label="搜索推送内容" placeholder="搜索推送内容" size="small" style="width:220px;" clearable prefix-icon="el-icon-search"></el-input>
                <el-button type="primary" size="small" icon="el-icon-search" @click="applySearch">搜索</el-button>
                <el-button size="small" @click="resetSearch">重置</el-button>
            </div>
            <el-table :empty-text="zmaEmptyText" :data="rows" v-loading="loading" size="small" style="width:100%;">
                <el-table-column prop="id" label="ID" width="80"></el-table-column>
                <el-table-column prop="content" label="推送内容" min-width="200" show-overflow-tooltip></el-table-column>
                <el-table-column label="关联商品" min-width="160">
                    <template slot-scope="scope">
                        <span v-if="scope.row.itemName">{{scope.row.itemName}}</span>
                        <span v-else-if="scope.row.itemId">ID:{{scope.row.itemId}}</span>
                        <span v-else style="color:#666666;">无</span>
                    </template>
                </el-table-column>
                <el-table-column prop="images" label="图片" width="100">
                    <template slot-scope="scope">
                        <el-image v-if="parseImages(scope.row.images).length" :src="getImageUrl(parseImages(scope.row.images)[0])" style="width:50px;height:50px;border-radius:4px;" fit="cover" :preview-src-list="parseImages(scope.row.images).map(getImageUrl)"></el-image>
                        <span v-else style="color:#666666;">无</span>
                    </template>
                </el-table-column>
                <el-table-column prop="liked" label="点赞数" width="80"></el-table-column>
                <el-table-column prop="createTime" label="发布时间" width="160">
                    <template slot-scope="scope">{{formatDate(scope.row.createTime)}}</template>
                </el-table-column>
                <el-table-column label="操作" width="120" fixed="right">
                    <template slot-scope="scope">
                        <el-button type="text" size="small" style="color:#171717;" @click="deleteFeed(scope.row)">删除</el-button>
                    </template>
                </el-table-column>
            </el-table>
            <div style="margin-top:15px;text-align:right;display:flex;align-items:center;justify-content:flex-end;gap:8px;">
                <span v-if="listReady" style="font-size:14px;color:#666666;">共 {{total}} 条 / 共 {{Math.ceil(total/pageSize)||1}} 页</span>
                <el-pagination background layout="prev, pager, next, jumper" :total="total" :page-size="pageSize" :current-page="currentPage" @current-change="changePage"></el-pagination>
            </div>
        </div>

        <!-- 发布推送对话框 -->
        <el-dialog title="发布推送" :visible.sync="createVisible" width="650px" :close-on-click-modal="false"
                   :close-on-press-escape="!createLoading" :show-close="!createLoading">
            <div v-if="pendingBatch" aria-live="polite">
                <p>已确认 {{pendingBatch.completed}}/{{pendingBatch.itemIds.length}} 条</p>
                <p style="overflow-wrap:anywhere;">{{pendingBatch.content}}</p>
                <p v-if="publishError" class="is-error">{{publishError}}</p>
            </div>
            <el-form v-else :model="createForm" label-width="100px">
                <el-form-item label="推送内容" required>
                    <el-input v-model="createForm.content" type="textarea" :rows="4" label="请输入推送内容，如新品上架、促销活动等" placeholder="请输入推送内容，如新品上架、促销活动等" maxlength="500" show-word-limit></el-input>
                </el-form-item>
                <el-form-item label="关联商品">
                    <el-radio-group v-model="itemSelectType" @change="handleItemSelectTypeChange">
                        <el-radio label="none">不关联商品</el-radio>
                        <el-radio label="all">全部商品</el-radio>
                        <el-radio label="custom">指定商品</el-radio>
                    </el-radio-group>
                    <div v-if="itemSelectType==='custom'" v-loading="itemsLoading" style="margin-top:10px;">
                        <div style="display:flex;gap:8px;margin-bottom:8px;">
                            <el-input v-model="itemSearchKey" label="搜索商品名称" placeholder="搜索商品名称" size="small" style="width:200px;" @input="filterItems"></el-input>
                            <el-checkbox v-model="itemSelectAll" @change="toggleSelectAllItems">全选</el-checkbox>
                        </div>
                        <el-checkbox-group v-model="selectedItemIds" @change="handleSelectedItemChange">
                            <div style="max-height:200px;overflow-y:auto;border:1px solid #eee;border-radius:4px;padding:8px;">
                                <div v-for="item in filteredItemList" :key="item.id" style="display:flex;align-items:center;padding:4px 0;border-bottom:1px solid #f5f5f5;">
                                    <el-checkbox :label="item.id" style="margin-right:8px;">&nbsp;</el-checkbox>
                                    <el-image v-if="item.image" :src="getImageUrl(item.image)" style="width:30px;height:30px;margin-right:8px;flex-shrink:0;" fit="cover"></el-image>
                                    <span style="font-size:14px;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">{{item.name}}</span>
                                    <span style="font-size:12px;color:#171717;margin-left:8px;flex-shrink:0;">&yen;{{formatMoney(item.price)}}</span>
                                </div>
                                <div v-if="!filteredItemList.length" style="text-align:center;color:#666666;padding:20px;">暂无商品</div>
                            </div>
                        </el-checkbox-group>
                        <div v-if="selectedItemIds.length" style="margin-top:8px;font-size:12px;color:#171717;">已选择 {{selectedItemIds.length}} 个商品</div>
                    </div>
                </el-form-item>
                <el-form-item label="上传图片（最多5张）">
                    <div style="display:flex;flex-wrap:wrap;gap:8px;">
                        <div v-for="(img,i) in feedImageList" :key="i" style="width:80px;height:80px;position:relative;">
                            <el-image :src="getImageUrl(img)" style="width:100%;height:100%;" fit="cover"></el-image>
                            <el-button size="mini" type="danger" circle icon="el-icon-delete" style="position:absolute;top:-8px;right:-8px;min-width:20px;width:20px;height:20px;padding:0;" @click="feedImageList.splice(i,1)"></el-button>
                        </div>
                        <el-upload v-if="feedImageList.length < 5" action="/api/shop/feed/upload" name="file" :headers="uploadHeaders" :show-file-list="false" :on-success="handleFeedUploadSuccess" :before-upload="beforeFeedUpload" accept="image/*">
                            <el-button size="small" icon="el-icon-plus">上传图片</el-button>
                        </el-upload>
                    </div>
                </el-form-item>
            </el-form>
            <span slot="footer">
                <el-button @click="createVisible=false" :disabled="createLoading">{{pendingBatch ? '关闭' : '取消'}}</el-button>
                <el-button v-if="pendingBatch" @click="endBatch" :disabled="createLoading">结束本批</el-button>
                <el-button type="primary" @click="doCreate" :loading="createLoading"
                           :disabled="(itemsLoading && itemSelectType !== 'none') || !!(pendingBatch && pendingBatch.unconfirmedLegacy)">
                    {{pendingBatch ? '继续发布' : '发布'}}
                </el-button>
            </span>
        </el-dialog>
    </div>
    `,
    data() {
        return {
            createVisible: false,
            createLoading: false,
            pendingBatch: null,
            pendingBatchStorageKey: 'zmall-merchant-feed-batch:' + ZM.getUser().userId,
            publishError: '',
            publishRetrySafe: false,
            createForm: { content: '' },
            feedImageList: [],
            uploadHeaders: { 'authorization': 'Bearer ' + ((typeof sessionStorage !== 'undefined' && sessionStorage.getItem('zm-admin-token') || localStorage.getItem('zm-admin-token')) || '') },
            // 商品选择
            itemSelectType: 'none',
            itemsLoading: false,
            allItemList: [],
            filteredItemList: [],
            itemSearchKey: '',
            itemSelectAll: false,
            selectedItemIds: []
        };
    },
    mounted() {
        this.restorePendingBatch();
        this.loadPage().then(page => { this.publishRetrySafe = !!(page && page.publishRetrySafe === true); });
    },
    methods: {
        formatDate(val) { return ZM.formatDate(val); },
        formatMoney(val) { return ZM.formatMoney(val); },
        getImageUrl(path) {
            if (!path) return '';
            if (path.startsWith('http')) return path;
            return path;
        },
        beforeFeedUpload(file) {
            const isImage = file.type.startsWith('image/');
            const isLt5M = file.size / 1024 / 1024 < 5;
            if (!isImage) { this.$message.error('只能上传图片文件!'); return false; }
            if (!isLt5M) { this.$message.error('图片大小不能超过5MB!'); return false; }
            return true;
        },
        handleFeedUploadSuccess(res) {
            const path = typeof res === 'string' && res ? res : (res && res.data ? res.data : '');
            if (path) {
                this.feedImageList.push(path);
            } else {
                this.$message.error('图片上传失败');
            }
        },
        async loadAllItems() {
            if (this.itemsLoading) return;
            this.itemsLoading = true;
            const items = [];
            try {
                let pages = 1;
                for (let page = 1; page <= pages; page++) {
                    const res = await ZM.http.get('/items/admin/page', { params: { page, size: 1000, onlyMine: true } });
                    const data = res && res.data && res.data.list ? res.data : res;
                    const list = Array.isArray(data) ? data : data && data.list;
                    if (!Array.isArray(list)) throw new Error('商品列表数据无效');
                    items.push(...list);
                    if (page === 1 && data.pages != null) {
                        pages = Number(data.pages);
                        if (!Number.isSafeInteger(pages) || pages < 0) throw new Error('商品分页数据无效');
                    }
                }
                this.allItemList = items;
                this.filterItems();
            } catch (error) {
                this.$message.error('本店商品加载失败，请重新选择关联方式');
            } finally {
                this.itemsLoading = false;
            }
        },
        filterItems() {
            const key = (this.itemSearchKey || '').toLowerCase();
            if (!key) {
                this.filteredItemList = [...this.allItemList];
            } else {
                this.filteredItemList = this.allItemList.filter(i => (i.name || '').toLowerCase().includes(key));
            }
        },
        handleItemSelectTypeChange(val) {
            this.selectedItemIds = [];
            this.itemSelectAll = false;
            if (val !== 'none' && this.allItemList.length === 0) {
                this.loadAllItems();
            }
        },
        toggleSelectAllItems(val) {
            if (val) {
                this.selectedItemIds = this.filteredItemList.map(i => i.id);
            } else {
                this.selectedItemIds = [];
            }
        },
        handleSelectedItemChange(val) {
            this.itemSelectAll = val.length === this.filteredItemList.length && this.filteredItemList.length > 0;
        },
        parseImages(images) {
            if (!images) return [];
            try {
                var arr = JSON.parse(images);
                return Array.isArray(arr) ? arr : [];
            } catch (e) {
                return images.split(',').filter(function(s) { return s.trim(); });
            }
        },
        openCreate() {
            if (this.pendingBatch) {
                this.createVisible = true;
                return;
            }
            this.createForm = { content: '' };
            this.feedImageList = [];
            this.itemSelectType = 'none';
            this.selectedItemIds = [];
            this.itemSelectAll = false;
            this.itemSearchKey = '';
            this.createVisible = true;
        },
        restorePendingBatch() {
            try {
                const batch = JSON.parse(sessionStorage.getItem(this.pendingBatchStorageKey));
                if (batch && Array.isArray(batch.itemIds) && Number.isInteger(batch.completed)
                    && batch.completed >= 0 && batch.completed < batch.itemIds.length) {
                    this.pendingBatch = batch;
                    if (batch.unconfirmedLegacy) this.publishError = '有一条推送结果待核对。请在列表确认后结束本批。';
                }
            } catch { /* The current dialog works when browser storage is unavailable. */ }
        },
        savePendingBatch() {
            try {
                if (this.pendingBatch) sessionStorage.setItem(this.pendingBatchStorageKey, JSON.stringify(this.pendingBatch));
                else sessionStorage.removeItem(this.pendingBatchStorageKey);
            } catch { /* The current dialog keeps the batch in memory. */ }
        },
        async endBatch() {
            try {
                await this.$confirm('结束这批推送？已发布的推送会保留。', '提示', { type: 'warning' });
                this.pendingBatch = null;
                this.publishError = '';
                this.savePendingBatch();
                this.createVisible = false;
                this.loadPage();
            } catch { /* The merchant kept the batch open. */ }
        },
        async doCreate() {
            if (!this.createVisible || this.createLoading || (this.itemsLoading && this.itemSelectType !== 'none')
                || (this.pendingBatch && this.pendingBatch.unconfirmedLegacy)) return;
            if (!this.pendingBatch) {
                if (!this.createForm.content.trim()) {
                    this.$message.warning('请输入推送内容');
                    return;
                }
                const itemIds = this.itemSelectType === 'none' ? [null]
                    : this.itemSelectType === 'all' ? this.allItemList.map(item => item.id) : this.selectedItemIds;
                if (!itemIds.length) {
                    this.$message.warning(this.itemSelectType === 'all' ? '暂无本店商品' : '请选择至少一个商品');
                    return;
                }
                const key = Array.from(crypto.getRandomValues(new Uint8Array(16)),
                    byte => byte.toString(16).padStart(2, '0')).join('');
                this.pendingBatch = {
                    key, itemIds: [...new Set(itemIds)], completed: 0, content: this.createForm.content,
                    images: this.feedImageList.length ? JSON.stringify(this.feedImageList) : null,
                };
                this.savePendingBatch();
            }
            const batch = this.pendingBatch;
            this.createLoading = true;
            this.publishError = '';
            try {
                while (batch.completed < batch.itemIds.length) {
                    const index = batch.completed;
                    await ZM.http.post('/shop/feed', {
                        itemId: batch.itemIds[index], content: batch.content, images: batch.images,
                    }, { headers: { 'Idempotency-Key': batch.key + ':' + index } });
                    batch.completed++;
                    this.savePendingBatch();
                }
                this.pendingBatch = null;
                this.savePendingBatch();
                this.$message.success('推送发布成功（共' + batch.itemIds.length + '条）');
                this.createVisible = false;
            } catch (error) {
                const response = error.response;
                if (!this.publishRetrySafe && (!response || response.status === 408 || response.status >= 500)) {
                    this.$set(batch, 'unconfirmedLegacy', true);
                    this.savePendingBatch();
                    this.publishError = '有一条推送结果待核对。请在列表确认后结束本批。';
                } else {
                    const message = response && response.data && response.data.msg;
                    this.publishError = (message || '未收到发布结果') + '。可以继续发布本批剩余推送。';
                }
            } finally {
                this.createLoading = false;
                this.loadPage();
            }
        },
        deleteFeed(item) {
            this.$confirm('确定删除该推送吗？', '提示', { type: 'warning' }).then(() => {
                ZM.http.delete('/shop/feed/' + item.id).then(() => {
                    this.$message.success('删除成功');
                    this.loadPage();
                }).catch(() => { this.$message.error('删除失败'); });
            }).catch(() => {});
        }
    }
});
