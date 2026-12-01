// 商品列表页面组件
Vue.component('goods-list-page', {
    template: `
    <div>
        <div class="page-card">
            <div class="page-header">
                <h3>商品列表</h3>
                <el-button type="primary" size="small" icon="el-icon-plus" @click="handleAdd">添加商品</el-button>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <!-- 搜索栏 -->
            <div class="search-bar">
                <el-input v-model="search.name" label="商品名称" placeholder="商品名称" size="small" clearable></el-input>
                <el-select v-model="search.status" aria-label="商品状态" placeholder="商品状态" size="small" clearable>
                    <el-option label="已上架" :value="1"></el-option>
                    <el-option label="已下架" :value="2"></el-option>
                </el-select>
                <el-select v-model="search.itemType" aria-label="商品类型" placeholder="商品类型" size="small" clearable>
                    <el-option label="普通商品" :value="1"></el-option>
                    <el-option label="秒杀商品" :value="2"></el-option>
                </el-select>
                <el-button type="primary" size="small" icon="el-icon-search" @click="currentPage=1;loadList()">搜索</el-button>
                <el-button size="small" @click="resetSearch">重置</el-button>
                <el-button :type="search.onlyMine ? 'success' : ''" size="small" icon="el-icon-user" @click="toggleOnlyMine">
                    {{ search.onlyMine ? '仅看自己商品' : '查看全平台商品' }}
                </el-button>
                <span v-if="!search.onlyMine" style="font-size:12px;color:#666666;">（仅可查看他人商品，不可修改/删除/上下架）</span>
            </div>
            <!-- 表格 -->
            <el-table :empty-text="zmaEmptyText" :data="tableData" border stripe v-loading="loading" style="width:100%">
                <el-table-column prop="id" label="ID" width="70" align="center"></el-table-column>
                <el-table-column label="商品图片" width="90" align="center">
                    <template slot-scope="scope">
                        <el-image :src="getImageUrl(scope.row.image)" style="width:60px;height:60px;" fit="cover" v-if="scope.row.image"></el-image>
                        <span v-else>-</span>
                    </template>
                </el-table-column>
                <el-table-column prop="name" label="商品名称" min-width="180" show-overflow-tooltip></el-table-column>
                <el-table-column prop="category" label="分类" width="100" align="center"></el-table-column>
                <el-table-column label="价格" width="100" align="center">
                    <template slot-scope="scope">&yen;{{formatMoney(scope.row.price)}}</template>
                </el-table-column>
                <el-table-column prop="stock" label="库存" width="80" align="center"></el-table-column>
                <el-table-column label="状态" width="90" align="center">
                    <template slot-scope="scope">
                        <el-tag :type="scope.row.status===1?'success':scope.row.status===2?'info':'danger'" size="small">
                            {{scope.row.status===1?'已上架':scope.row.status===2?'已下架':'已删除'}}
                        </el-tag>
                    </template>
                </el-table-column>
                <el-table-column label="类型" width="100" align="center">
                    <template slot-scope="scope">
                        <el-tag :type="scope.row.itemType===2?'danger':''" size="small" effect="plain">
                            {{scope.row.itemType===2?'秒杀':'普通'}}
                        </el-tag>
                    </template>
                </el-table-column>
                <el-table-column label="操作" width="280" align="center" fixed="right">
                    <template slot-scope="scope">
                        <div style="display:flex;flex-wrap:wrap;gap:4px;justify-content:center;">
                            <el-button size="mini" @click="handleEdit(scope.row)" :disabled="!isOwner(scope.row)" :title="!isOwner(scope.row) ? '仅商品创建者可操作' : ''">编辑</el-button>
                            <el-button size="mini" :type="scope.row.status===1?'warning':'success'" @click="toggleStatus(scope.row)" :disabled="!isOwner(scope.row)" :title="!isOwner(scope.row) ? '仅商品创建者可操作' : ''">
                                {{scope.row.status===1?'下架':'上架'}}
                            </el-button>
                            <el-button size="mini" :type="scope.row.itemType===2?'':'danger'" @click="handleSetSeckill(scope.row)" :disabled="!isOwner(scope.row)" :title="!isOwner(scope.row) ? '仅商品创建者可操作' : ''">
                                {{scope.row.itemType===2?'秒杀设置':'设为秒杀'}}
                            </el-button>
                            <el-button size="mini" type="danger" @click="handleDelete(scope.row)" :disabled="!isOwner(scope.row)" :title="!isOwner(scope.row) ? '仅商品创建者可操作' : ''">删除</el-button>
                        </div>
                    </template>
                </el-table-column>
            </el-table>
            <!-- 分页 -->
            <div style="margin-top:16px;text-align:right;display:flex;align-items:center;justify-content:flex-end;gap:8px;">
                <span v-if="!zmaUnknown" style="font-size:14px;color:#666666;">共 {{total}} 条 / 共 {{totalPages}} 页，当前第 {{currentPage}} 页</span>
                <el-pagination background layout="prev, pager, next, jumper" :pager-count="11" :total="total" :page-size="pageSize" :current-page.sync="currentPage" @current-change="loadList"></el-pagination>
            </div>
        </div>

        <!-- 添加/编辑弹窗 -->
        <el-dialog :title="dialogTitle" :visible.sync="dialogVisible" width="800px" :close-on-click-modal="false">
            <el-form :model="form" :rules="formRules" ref="form" label-width="100px">
                <h4 class="zma-form-section">基本信息与服装属性</h4>
                <el-form-item label="商品名称" prop="name">
                    <el-input v-model="form.name" label="请输入商品名称" placeholder="请输入商品名称"></el-input>
                </el-form-item>
                <el-form-item label="商品分类" prop="category">
                    <el-select v-model="form.category" aria-label="请选择分类" placeholder="请选择分类" style="width:100%">
                        <el-option v-for="c in categories" :key="c.id" :label="c.name" :value="c.name"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="品牌" prop="brand">
                    <el-input v-model="form.brand" label="请输入品牌" placeholder="请输入品牌"></el-input>
                </el-form-item>
                <el-form-item label="颜色">
                    <el-select v-model="form.color" aria-label="请选择主色" placeholder="请选择主色" clearable style="width:100%">
                        <el-option v-for="c in colorOptions" :key="c" :label="c" :value="c"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="季节">
                    <el-select v-model="form.season" aria-label="请选择季节" placeholder="请选择季节" clearable style="width:100%">
                        <el-option label="春季" value="spring"></el-option>
                        <el-option label="夏季" value="summer"></el-option>
                        <el-option label="秋季" value="autumn"></el-option>
                        <el-option label="冬季" value="winter"></el-option>
                        <el-option label="四季通用" value="all"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="风格标签">
                    <el-select v-model="form.styleTags" multiple filterable allow-create
                               default-first-option aria-label="选择或输入风格标签" placeholder="选择或输入风格标签"
                               style="width:100%">
                        <el-option v-for="t in styleTagOptions" :key="t" :label="t" :value="t"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="尺码">
                    <el-select v-model="form.sizes" multiple filterable allow-create
                               default-first-option aria-label="选择或输入尺码（如 S/M/L/XL）" placeholder="选择或输入尺码（如 S/M/L/XL）"
                               style="width:100%">
                        <el-option v-for="s in sizeOptions" :key="s" :label="s" :value="s"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="材质">
                    <el-input v-model="form.material" label="如 纯棉、涤纶、皮革" placeholder="如 纯棉、涤纶、皮革"></el-input>
                </el-form-item>
                <h4 class="zma-form-section">价格与商品库存</h4>
                <el-form-item label="价格" prop="price">
                    <el-input-number v-model="form.price" :min="0" :precision="2" style="width:100%"></el-input-number>
                </el-form-item>
                <el-form-item label="成本价">
                    <el-input-number v-model="form.costPrice" :min="0" :precision="2" style="width:100%" aria-label="用于利润统计，前台不展示" placeholder="用于利润统计，前台不展示"></el-input-number>
                    <div style="font-size:12px;color:#666666;margin-top:4px;">仅后台统计用，前台用户不可见；下单时快照到订单详情</div>
                </el-form-item>
                <el-form-item label="库存" prop="stock">
                    <el-input-number v-model="form.stock" :min="0" style="width:100%"></el-input-number>
                </el-form-item>
                <el-divider content-position="left">图片信息</el-divider>
                <h4 class="zma-form-section">商品图片</h4>
                <el-form-item label="主图列表">
                    <div>
                        <el-upload
                            action="/api/items/admin/upload"
                            name="file"
                            :headers="uploadHeaders"
                            list-type="picture-card"
                            :file-list="mainImageFileList"
                            :on-success="handleMainImageSuccess"
                            :on-error="handleUploadError"
                            :on-remove="handleMainImageRemove"
                            :before-upload="beforeUpload"
                            accept="image/*"
                            :limit="9"
                            :on-exceed="() => $message.warning('最多上传9张主图')">
                            <i class="el-icon-plus"></i>
                        </el-upload>
                        <div style="font-size:12px;color:#666666;margin-top:4px;">最多9张，第一张为默认主图（兼容旧版 image 字段）</div>
                    </div>
                </el-form-item>
                <el-form-item label="详情图列表">
                    <div>
                        <el-upload
                            action="/api/items/admin/upload"
                            name="file"
                            :headers="uploadHeaders"
                            list-type="picture-card"
                            :file-list="detailImageFileList"
                            :on-success="handleDetailImageSuccess"
                            :on-error="handleUploadError"
                            :on-remove="handleDetailImageRemove"
                            :before-upload="beforeUpload"
                            accept="image/*"
                            :limit="20"
                            :on-exceed="() => $message.warning('详情图最多20张')">
                            <i class="el-icon-plus"></i>
                        </el-upload>
                        <div style="font-size:12px;color:#666666;margin-top:4px;">商品详情页轮播展示，最多20张</div>
                    </div>
                </el-form-item>
                <el-divider content-position="left">商品属性</el-divider>
                <h4 class="zma-form-section">商品详情</h4>
                <el-form-item label="适合性别">
                    <el-select v-model="form.targetGender" aria-label="请选择" placeholder="请选择" clearable style="width:100%">
                        <el-option label="男装" value="male"></el-option>
                        <el-option label="女装" value="female"></el-option>
                        <el-option label="中性" value="unisex"></el-option>
                    </el-select>
                </el-form-item>
                <el-form-item label="产地">
                    <el-input v-model="form.origin" label="如 广东省深圳市" placeholder="如 广东省深圳市"></el-input>
                </el-form-item>
                <el-form-item label="重量(克)">
                    <el-input-number v-model="form.weight" :min="0" style="width:100%" aria-label="含包装重量" placeholder="含包装重量"></el-input-number>
                </el-form-item>
                <el-form-item label="养护说明">
                    <el-input v-model="form.careInstructions" label="如 服装：30度以下机洗；茶叶：避光防潮；电子：避免进水" placeholder="如 服装：30度以下机洗；茶叶：避光防潮；电子：避免进水"></el-input>
                </el-form-item>
                <el-form-item label="商品描述">
                    <el-input v-model="form.description" type="textarea" :rows="3"
                              maxlength="500" show-word-limit
                              label="请输入商品详细描述（前台商品详情页展示）" placeholder="请输入商品详细描述（前台商品详情页展示）"></el-input>
                </el-form-item>
                <h4 class="zma-form-section">销售方式与秒杀</h4>
                <el-form-item label="商品类型">
                    <el-radio-group v-model="form.itemType">
                        <el-radio :label="1">普通商品</el-radio>
                        <el-radio :label="2">秒杀商品</el-radio>
                    </el-radio-group>
                </el-form-item>
                <!-- 秒杀商品额外设置 -->
                <template v-if="form.itemType===2">
                    <el-divider content-position="left">秒杀商品设置</el-divider>
                    <el-form-item label="秒杀价格" prop="seckillPrice">
                        <el-input-number v-model="form.seckillPrice" :min="0.01" :precision="2" style="width:100%"></el-input-number>
                        <div style="font-size:12px;color:#666666;margin-top:4px;">原价: &yen;{{formatMoney(form.price * 100)}}</div>
                    </el-form-item>
                    <el-form-item label="秒杀库存" prop="seckillStock">
                        <el-input-number v-model="form.seckillStock" :min="1" :max="form.stock" style="width:100%"></el-input-number>
                        <div style="font-size:12px;color:#666666;margin-top:4px;">商品库存: {{form.stock}}（秒杀库存不能超过商品库存）</div>
                    </el-form-item>
                    <el-form-item label="每人限购" prop="seckillMaxPerUser">
                        <el-input-number v-model="form.seckillMaxPerUser" :min="1" style="width:100%"></el-input-number>
                    </el-form-item>
                    <el-form-item label="秒杀时间" prop="seckillBegin">
                        <div style="display:flex;align-items:center;gap:8px;">
                            <el-date-picker v-model="form.seckillBegin" type="datetime" placeholder="开抢时间" style="flex:1" :picker-options="seckillBeginPickerOptions" default-time="10:00:00"></el-date-picker>
                            <span style="color:#666666;">至</span>
                            <el-date-picker v-model="form.seckillEnd" type="datetime" placeholder="结束时间" style="flex:1" :picker-options="seckillEndPickerOptions" default-time="22:00:00"></el-date-picker>
                        </div>
                    </el-form-item>
                </template>
            </el-form>
            <span slot="footer">
                <el-button @click="dialogVisible=false">取 消</el-button>
                <el-button type="primary" @click="submitForm" :loading="submitLoading">确 定</el-button>
            </span>
        </el-dialog>

        <!-- 设为秒杀弹窗 -->
        <el-dialog :title="itemSeckillForm.itemType===2?'秒杀设置':'设为秒杀商品'" :visible.sync="itemSeckillVisible" width="500px" :close-on-click-modal="false">
            <el-form :model="itemSeckillForm" :rules="itemSeckillRules" ref="itemSeckillForm" label-width="110px">
                <p style="margin:0 0 15px;color:#666666;font-size:14px;" v-if="itemSeckillForm.itemType!==2">将商品设为秒杀类型，需设置秒杀相关信息。商品基础信息可选择修改。</p>
                <el-form-item label="商品名称">
                    <el-input v-model="itemSeckillForm.name" label="可修改" placeholder="可修改"></el-input>
                </el-form-item>
                <el-form-item label="秒杀价格" prop="seckillPrice">
                    <el-input-number v-model="itemSeckillForm.seckillPrice" :min="0.01" :precision="2" style="width:100%"></el-input-number>
                    <div style="font-size:12px;color:#666666;margin-top:4px;">原价: &yen;{{formatMoney(itemSeckillForm.originalPrice)}}</div>
                </el-form-item>
                <el-form-item label="秒杀库存" prop="seckillStock">
                    <el-input-number v-model="itemSeckillForm.seckillStock" :min="1" style="width:100%"></el-input-number>
                    <div style="font-size:12px;color:#666666;margin-top:4px;">当前库存: {{itemSeckillForm.currentStock}}</div>
                </el-form-item>
                <el-form-item label="每人限购" prop="maxPerUser">
                    <el-input-number v-model="itemSeckillForm.maxPerUser" :min="1" style="width:100%"></el-input-number>
                </el-form-item>
                <el-form-item label="秒杀时间" prop="rushBegin">
                    <div style="display:flex;align-items:center;gap:8px;">
                        <el-date-picker v-model="itemSeckillForm.rushBegin" type="datetime" placeholder="开抢时间" style="flex:1" :picker-options="itemRushBeginPickerOptions" default-time="10:00:00"></el-date-picker>
                        <span style="color:#666666;">至</span>
                        <el-date-picker v-model="itemSeckillForm.rushEnd" type="datetime" placeholder="结束时间" style="flex:1" :picker-options="itemRushEndPickerOptions" default-time="22:00:00"></el-date-picker>
                    </div>
                </el-form-item>
            </el-form>
            <span slot="footer">
                <el-button @click="itemSeckillVisible=false">取 消</el-button>
                <el-button type="danger" v-if="itemSeckillForm.itemType===2" @click="cancelSeckill">取消秒杀</el-button>
                <el-button type="primary" @click="submitItemSeckill" :loading="itemSeckillLoading">确 定</el-button>
            </span>
        </el-dialog>
    </div>
    `,
    data() {
        return {
            loading: false,
            listRequestVersion: 0,
            tableData: [],
            total: 0,
            currentPage: 1,
            pageSize: 10,
            search: { name: '', status: null, itemType: null, onlyMine: false },
            categories: [],
            dialogVisible: false,
            dialogTitle: '添加商品',
            submitLoading: false,
            form: { id: null, name: '', category: '', brand: '', price: 0, costPrice: 0, stock: 0, image: '',
                   color: '', season: '', styleTags: [], sizes: [], material: '',
                   description: '', itemType: 1,
                   mainImages: [], detailImages: [],
                   targetGender: '', careInstructions: '', origin: '', weight: null, spuCode: '' },
            // el-upload picture-card 模式所需的 fileList（由 mainImages/detailImages 同步）
            mainImageFileList: [],
            detailImageFileList: [],
            // 颜色选项（中文，与 AI 随心搭 color 过滤一致）
            colorOptions: ['红色','橙色','黄色','绿色','青色','蓝色','紫色','粉色',
                           '黑色','白色','灰色','棕色','卡其色','米色','花色','金色','银色','其他'],
            // 风格标签预设选项（可自定义输入）
            styleTagOptions: ['休闲','通勤','运动','商务','街头','甜美','简约','复古',
                              '欧美','日系','韩系','中国风','民族风','性感','可爱','成熟'],
            // 尺码预设选项（可自定义输入）
            sizeOptions: ['XS','S','M','L','XL','XXL','XXXL',
                          '26','27','28','29','30','31','32','34','36','38','40',
                          '均码','35','36','37','38','39','40','41','42','43','44'],
            formRules: {
                name: [{ required: true, message: '请输入商品名称', trigger: 'blur' }],
                category: [{ required: true, message: '请选择分类', trigger: 'change' }],
                price: [{ required: true, message: '请输入价格', trigger: 'blur' }],
                stock: [{ required: true, message: '请输入库存', trigger: 'blur' }],
                seckillPrice: [{ required: true, message: '请输入秒杀价格', trigger: 'blur' }],
                seckillStock: [{ required: true, message: '请输入秒杀库存', trigger: 'blur' }],
                seckillBegin: [{ required: true, message: '请选择秒杀时间', trigger: 'change' }]
            },
            // 秒杀设置弹窗
            itemSeckillVisible: false,
            itemSeckillLoading: false,
            itemSeckillForm: { id: null, name: '', itemType: 1, originalPrice: 0, currentStock: 0, seckillPrice: 0, seckillStock: 10, maxPerUser: 1, rushBegin: null, rushEnd: null },
            itemSeckillRules: {
                seckillPrice: [{ required: true, message: '请输入秒杀价格', trigger: 'blur' }],
                seckillStock: [{ required: true, message: '请输入秒杀库存', trigger: 'blur' }],
                maxPerUser: [{ required: true, message: '请输入限购数量', trigger: 'blur' }],
                rushBegin: [{ required: true, message: '请选择秒杀时间', trigger: 'change' }]
            },
            // 图片上传
            uploadHeaders: { 'authorization': 'Bearer ' + ((typeof sessionStorage !== 'undefined' && sessionStorage.getItem('zm-admin-token') || localStorage.getItem('zm-admin-token')) || '') }
        };
    },
    computed: {
        totalPages() { return Math.ceil(this.total / this.pageSize) || 1; },
        // 添加/编辑弹窗秒杀时间选择器
        seckillBeginPickerOptions() {
            return { disabledDate: time => time.getTime() < Date.now() - 86400000 };
        },
        seckillEndPickerOptions() {
            const begin = this.form.seckillBegin ? new Date(this.form.seckillBegin) : null;
            return {
                disabledDate: time => {
                    if (begin) return time.getTime() < begin.getTime();
                    return time.getTime() < Date.now() - 86400000;
                }
            };
        },
        // 设为秒杀弹窗秒杀时间选择器
        itemRushBeginPickerOptions() {
            return { disabledDate: time => time.getTime() < Date.now() - 86400000 };
        },
        itemRushEndPickerOptions() {
            const begin = this.itemSeckillForm.rushBegin ? new Date(this.itemSeckillForm.rushBegin) : null;
            return {
                disabledDate: time => {
                    if (begin) return time.getTime() < begin.getTime();
                    return time.getTime() < Date.now() - 86400000;
                }
            };
        }
    },
    watch: {},
    mounted() {
        this.loadList();
        this.loadCategories();
    },
    methods: {
        formatMoney(val) { return ZM.formatMoney(val); },
        getImageUrl(path) {
            if (!path) return '';
            if (path.startsWith('http')) return path;
            // 本地存储的相对路径，通过nginx访问
            return path;
        },
        beforeUpload(file) {
            const isImage = file.type.startsWith('image/');
            const isLt5M = file.size / 1024 / 1024 < 5;
            if (!isImage) {
                this.$message.error('只能上传图片文件!');
                return false;
            }
            if (!isLt5M) {
                this.$message.error('图片大小不能超过5MB!');
                return false;
            }
            return true;
        },
        handleMainImageSuccess(res) {
            const url = (typeof res === 'string' && res) ? res : (res && res.data) ? res.data : null;
            if (!url) { this.$message.error('图片上传失败'); return; }
            if (!Array.isArray(this.form.mainImages)) this.form.mainImages = [];
            this.form.mainImages.push(url);
            this.mainImageFileList.push({ name: 'main_' + Date.now(), url: this.getImageUrl(url) });
            this.$message.success('主图上传成功');
        },
        handleMainImageRemove(file) {
            const idx = this.mainImageFileList.indexOf(file);
            if (idx >= 0) {
                this.mainImageFileList.splice(idx, 1);
                this.form.mainImages.splice(idx, 1);
            }
        },
        handleDetailImageSuccess(res) {
            const url = (typeof res === 'string' && res) ? res : (res && res.data) ? res.data : null;
            if (!url) { this.$message.error('图片上传失败'); return; }
            if (!Array.isArray(this.form.detailImages)) this.form.detailImages = [];
            this.form.detailImages.push(url);
            this.detailImageFileList.push({ name: 'detail_' + Date.now(), url: this.getImageUrl(url) });
            this.$message.success('详情图上传成功');
        },
        handleDetailImageRemove(file) {
            const idx = this.detailImageFileList.indexOf(file);
            if (idx >= 0) {
                this.detailImageFileList.splice(idx, 1);
                this.form.detailImages.splice(idx, 1);
            }
        },
        handleUploadError() {
            this.$message.error('图片上传失败，请重试');
        },
        loadList() {
            const requestVersion = ++this.listRequestVersion;
            this.loading = true;
            const params = { page: this.currentPage, size: this.pageSize };
            if (this.search.name) params.name = this.search.name;
            if (this.search.status !== null && this.search.status !== '') params.status = this.search.status;
            if (this.search.itemType !== null && this.search.itemType !== '') params.itemType = this.search.itemType;
            // onlyMine=true 仅看自己商品；false/不传 看全平台商品（CUD 操作按钮自动禁用）
            if (this.search.onlyMine) params.onlyMine = true;
            ZM.http.get('/items/admin/page', { params }).then(res => {
                if (requestVersion !== this.listRequestVersion) return;
                this.loading = false;
                let data = res;
                if (res && res.data && res.data.list) {
                    data = res.data;
                }
                if (data && data.list) {
                    this.tableData = data.list;
                    this.total = data.total || 0;
                } else if (Array.isArray(data)) {
                    this.tableData = data;
                    this.total = data.length;
                } else {
                    this.tableData = [];
                    this.total = 0;
                }
                // 边界检查：当前页超出总页数时回退到最后一页（防止越界后无法返回）
                const tp = Math.ceil(this.total / this.pageSize) || 1;
                if (this.currentPage > tp) {
                    this.currentPage = tp;
                    this.loadList();
                }
            }).catch(err => {
                if (requestVersion !== this.listRequestVersion) return;
                this.loading = false;
                this.tableData = [];
                this.total = 0;
                const status = err.response && err.response.status;
                if (status === 403) {
                    this.$message.error('当前账号无权限访问商品列表');
                } else {
                    this.$message.error('加载商品列表失败');
                }
            });
        },
        loadCategories() {
            ZM.http.get('/categories').then(res => {
                this.categories = Array.isArray(res) ? res : (res.list || []);
            }).catch(() => {});
        },
        resetSearch() {
            this.search = { name: '', status: null, itemType: null, onlyMine: false };
            this.currentPage = 1;
            this.loadList();
        },
        toggleOnlyMine() {
            this.search.onlyMine = !this.search.onlyMine;
            this.currentPage = 1;
            this.loadList();
        },
        // 判断当前商品是否属于登录商家（用于禁用他人商品的操作按钮）
        isOwner(row) {
            if (!row) return false;
            // 始终核对商品创建者，避免切换筛选时沿用的旧行被误判为本人商品
            const user = (typeof ZM !== 'undefined' && ZM.getUser) ? ZM.getUser() : {};
            return row.creater != null && row.creater === user.userId;
        },
        handleAdd() {
            this.dialogTitle = '添加商品';
            this.form = { id: null, name: '', category: '', brand: '', price: 0, costPrice: 0, stock: 0, image: '',
                          color: '', season: '', styleTags: [], sizes: [], material: '',
                          description: '', itemType: 1,
                          mainImages: [], detailImages: [],
                          targetGender: '', careInstructions: '', origin: '', weight: null, spuCode: '',
                          seckillPrice: 0, seckillStock: 10, seckillMaxPerUser: 1, seckillBegin: null, seckillEnd: null };
            this.mainImageFileList = [];
            this.detailImageFileList = [];
            this.dialogVisible = true;
        },
        handleEdit(row) {
            this.dialogTitle = '编辑商品';
            // 解析 styleTags/sizes：后端存储为 JSON 字符串，前端 el-select multiple 需要数组
            let styleTags = row.styleTags;
            if (typeof styleTags === 'string') {
                try { styleTags = JSON.parse(styleTags); } catch (e) { styleTags = []; }
            }
            if (!Array.isArray(styleTags)) styleTags = [];
            let sizes = row.sizes;
            if (typeof sizes === 'string') {
                try { sizes = JSON.parse(sizes); } catch (e) { sizes = []; }
            }
            if (!Array.isArray(sizes)) sizes = [];
            // 解析 mainImages/detailImages：后端存储为 JSON 字符串，前端需要数组
            let mainImages = row.mainImages;
            if (typeof mainImages === 'string') {
                try { mainImages = JSON.parse(mainImages); } catch (e) { mainImages = []; }
            }
            if (!Array.isArray(mainImages)) mainImages = [];
            // 兼容旧数据：若 mainImages 为空但 image 有值，用 image 作为唯一主图
            if (mainImages.length === 0 && row.image) {
                mainImages = [row.image];
            }
            let detailImages = row.detailImages;
            if (typeof detailImages === 'string') {
                try { detailImages = JSON.parse(detailImages); } catch (e) { detailImages = []; }
            }
            if (!Array.isArray(detailImages)) detailImages = [];
            this.form = { ...row, price: row.price / 100,
                          costPrice: row.costPrice != null ? row.costPrice / 100 : 0,
                          styleTags, sizes, mainImages, detailImages,
                          seckillPrice: 0, seckillStock: 10, seckillMaxPerUser: 1, seckillBegin: null, seckillEnd: null };
            // 同步 el-upload fileList（picture-card 模式需要 {name, url} 格式）
            this.mainImageFileList = mainImages.map((url, i) => ({ name: 'main_' + i, url: this.getImageUrl(url) }));
            this.detailImageFileList = detailImages.map((url, i) => ({ name: 'detail_' + i, url: this.getImageUrl(url) }));
            // 如果是秒杀商品，加载秒杀信息
            if (row.itemType === 2) {
                const form = this.form;
                ZM.http.get('/seckill/admin/item/list').then(res => {
                    if (this.form !== form) return;
                    const list = Array.isArray(res) ? res : (res.records || []);
                    const existing = list.find(i => i.itemId === row.id);
                    if (existing) {
                        this.form.seckillPrice = existing.seckillPrice ? existing.seckillPrice / 100 : 0;
                        this.form.seckillStock = existing.seckillStock || 10;
                        this.form.seckillMaxPerUser = existing.maxPerUser || 1;
                        if (existing.rushBeginTime && existing.rushEndTime) {
                            this.form.seckillBegin = existing.rushBeginTime;
                            this.form.seckillEnd = existing.rushEndTime;
                        }
                    }
                }).catch(() => {});
            }
            this.dialogVisible = true;
        },
        submitForm() {
            if (!this.dialogVisible || this.submitLoading) return;
            this.submitLoading = true;
            const form = this.form;
            this.$refs.form.validate(valid => {
                if (!valid || !this.dialogVisible || this.form !== form) {
                    this.submitLoading = false;
                    return;
                }
                // 秒杀商品校验
                if (this.form.itemType === 2) {
                    if (!this.form.seckillPrice || this.form.seckillPrice <= 0) {
                        this.submitLoading = false;
                        this.$message.warning('请输入秒杀价格');
                        return;
                    }
                    if (!this.form.seckillStock || this.form.seckillStock <= 0) {
                        this.submitLoading = false;
                        this.$message.warning('请输入秒杀库存');
                        return;
                    }
                    if (this.form.seckillStock > this.form.stock) {
                        this.submitLoading = false;
                        this.$message.warning('秒杀库存不能超过商品库存');
                        return;
                    }
                    if (this.form.seckillPrice > this.form.price) {
                        this.submitLoading = false;
                        this.$message.warning('秒杀价格不能超过原价（¥' + this.formatMoney(Math.round(this.form.price * 100)) + '）');
                        return;
                    }
                    if (!this.form.seckillBegin || !this.form.seckillEnd) {
                        this.submitLoading = false;
                        this.$message.warning('请选择秒杀时间');
                        return;
                    }
                    if (new Date(this.form.seckillBegin).getTime() <= Date.now() + 300000) {
                        this.submitLoading = false;
                        this.$message.warning('开抢时间请选择5分钟之后');
                        return;
                    }
                }
                // 前端输入元，后端存储分
                const data = { ...this.form };
                const isEdit = !!data.id;
                let itemSaved = false;
                data.price = Math.round(this.form.price * 100);
                data.costPrice = Math.round((this.form.costPrice || 0) * 100);
                // styleTags/sizes：前端数组 → 后端 JSON 字符串
                data.styleTags = (this.form.styleTags && this.form.styleTags.length)
                    ? JSON.stringify(this.form.styleTags) : null;
                data.sizes = (this.form.sizes && this.form.sizes.length)
                    ? JSON.stringify(this.form.sizes) : null;
                // mainImages/detailImages：前端数组 → 后端 JSON 字符串
                data.mainImages = (this.form.mainImages && this.form.mainImages.length)
                    ? JSON.stringify(this.form.mainImages) : null;
                data.detailImages = (this.form.detailImages && this.form.detailImages.length)
                    ? JSON.stringify(this.form.detailImages) : null;
                // image 字段兼容：取主图第一张（前台列表/搜索页仍用 image 字段展示）
                data.image = (this.form.mainImages && this.form.mainImages.length > 0)
                    ? this.form.mainImages[0] : (this.form.image || null);
                const req = this.form.id
                    ? ZM.http.put('/items/admin', data)
                    : ZM.http.post('/items/admin', data);
                req.then(res => {
                    itemSaved = true;
                    // 保留服务端已创建的 ID，关联失败后重试只更新此商品。
                    const newItemId = data.id || res;
                    if (!data.id) form.id = newItemId;
                    // 如果是秒杀商品，创建/更新秒杀记录
                    if (data.itemType === 2) {
                        const formatDateForApi = (val) => {
                            if (!val) return null;
                            if (typeof val === 'string') return val;
                            const d = new Date(val);
                            const pad = n => n < 10 ? '0' + n : n;
                            return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
                        };
                        const seckillData = {
                            itemId: newItemId,
                            seckillPrice: Math.round(data.seckillPrice * 100),
                            seckillStock: data.seckillStock,
                            maxPerUser: data.seckillMaxPerUser || 1,
                            rushBeginTime: formatDateForApi(data.seckillBegin),
                            rushEndTime: formatDateForApi(data.seckillEnd)
                        };
                        return ZM.http.post('/seckill/admin/item', seckillData);
                    }
                }).then(() => {
                    this.$message.success(isEdit ? '修改成功' : '添加成功');
                    if (this.form === form) this.dialogVisible = false;
                    this.loadList();
                }).catch(err => {
                    const forbidden = err.response && err.response.status === 403;
                    this.$message.error(itemSaved
                        ? '商品已保存，但秒杀信息保存失败' + (forbidden ? '（当前账号无权限）' : '') + '，请重试'
                        : forbidden ? '当前账号无权限保存此商品' : '操作失败，请重试');
                }).finally(() => {
                    this.submitLoading = false;
                });
            });
        },
        toggleStatus(row) {
            const newStatus = row.status === 1 ? 2 : 1;
            const action = newStatus === 1 ? '上架' : '下架';
            this.$confirm('确定要' + action + '该商品吗？', '提示', { type: 'warning' }).then(() => {
                ZM.http.put('/items/admin/status/' + row.id + '/' + newStatus).then(() => {
                    this.$message.success(action + '成功');
                    this.loadList();
                }).catch(() => { this.$message.error('操作失败'); });
            }).catch(() => {});
        },
        handleSetSeckill(row) {
            this.itemSeckillForm = {
                id: row.id,
                name: row.name,
                itemType: row.itemType || 1,
                originalPrice: row.price,
                currentStock: row.stock,
                seckillPrice: row.price ? row.price / 100 * 0.8 : 0,
                seckillStock: Math.min(10, row.stock || 10),
                maxPerUser: 1,
                rushBegin: null,
                rushEnd: null
            };
            // 如果已是秒杀商品，加载已有秒杀信息
            if (row.itemType === 2) {
                const form = this.itemSeckillForm;
                ZM.http.get('/seckill/admin/item/list').then(res => {
                    if (this.itemSeckillForm !== form) return;
                    const list = Array.isArray(res) ? res : (res.records || []);
                    const existing = list.find(i => i.itemId === row.id);
                    if (existing) {
                        this.itemSeckillForm.seckillPrice = existing.seckillPrice ? existing.seckillPrice / 100 : 0;
                        this.itemSeckillForm.seckillStock = existing.seckillStock || 10;
                        this.itemSeckillForm.maxPerUser = existing.maxPerUser || 1;
                        if (existing.rushBeginTime && existing.rushEndTime) {
                            this.itemSeckillForm.rushBegin = existing.rushBeginTime;
                            this.itemSeckillForm.rushEnd = existing.rushEndTime;
                        }
                    }
                }).catch(() => {});
            }
            this.itemSeckillVisible = true;
        },
        submitItemSeckill() {
            if (!this.itemSeckillVisible || this.itemSeckillLoading) return;
            this.itemSeckillLoading = true;
            const form = this.itemSeckillForm;
            this.$refs.itemSeckillForm.validate(valid => {
                if (!valid || !this.itemSeckillVisible || this.itemSeckillForm !== form) {
                    this.itemSeckillLoading = false;
                    return;
                }
                if (!this.itemSeckillForm.rushBegin || !this.itemSeckillForm.rushEnd) {
                    this.itemSeckillLoading = false;
                    this.$message.warning('请选择秒杀时间');
                    return;
                }
                if (new Date(this.itemSeckillForm.rushBegin).getTime() <= Date.now() + 300000) {
                    this.itemSeckillLoading = false;
                    this.$message.warning('开抢时间请选择5分钟之后');
                    return;
                }
                if (this.itemSeckillForm.seckillPrice * 100 > this.itemSeckillForm.originalPrice) {
                    this.itemSeckillLoading = false;
                    this.$message.warning('秒杀价格不能超过原价（¥' + this.formatMoney(this.itemSeckillForm.originalPrice) + '）');
                    return;
                }
                const formatDateForApi = (val) => {
                    if (!val) return null;
                    if (typeof val === 'string') return val;
                    const d = new Date(val);
                    const pad = n => n < 10 ? '0' + n : n;
                    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
                };
                const data = {
                    itemId: form.id,
                    seckillStock: form.seckillStock,
                    seckillPrice: Math.round(form.seckillPrice * 100),
                    maxPerUser: form.maxPerUser,
                    rushBeginTime: formatDateForApi(form.rushBegin),
                    rushEndTime: formatDateForApi(form.rushEnd)
                };
                const isExistingSeckill = form.itemType === 2;
                let typeUpdated = false;
                // 1. 设置商品类型为秒杀
                const setItemType = !isExistingSeckill
                    ? ZM.http.put('/items/admin/itemType/' + form.id + '/2')
                    : Promise.resolve();
                setItemType.then(() => {
                    typeUpdated = !isExistingSeckill;
                    // 2. 创建/更新秒杀商品信息
                    const req = isExistingSeckill
                        ? ZM.http.put('/seckill/admin/item', data)
                        : ZM.http.post('/seckill/admin/item', data);
                    return req;
                }).then(() => {
                    this.$message.success('秒杀设置成功');
                    if (this.itemSeckillForm === form) this.itemSeckillVisible = false;
                    this.loadList();
                }).catch(err => {
                    const forbidden = err.response && err.response.status === 403;
                    this.$message.error((typeUpdated ? '商品类型已更新，但秒杀信息保存失败' : '秒杀信息保存失败')
                        + (forbidden ? '（当前账号无权限）' : '') + '，请重试');
                }).finally(() => {
                    this.itemSeckillLoading = false;
                });
            });
        },
        cancelSeckill() {
            this.$confirm('确定要取消秒杀吗？商品将恢复为普通商品', '提示', { type: 'warning' }).then(() => {
                ZM.http.put('/seckill/admin/item/convert/' + this.itemSeckillForm.id).then(() => {
                    this.$message.success('已取消秒杀');
                    this.itemSeckillVisible = false;
                    this.loadList();
                }).catch(() => { this.$message.error('操作失败'); });
            }).catch(() => {});
        },
        handleDelete(row) {
            this.$confirm('确定要删除该商品吗？删除后不可恢复', '提示', { type: 'warning' }).then(() => {
                ZM.http.delete('/items/admin/' + row.id).then(() => {
                    this.$message.success('删除成功');
                    this.loadList();
                }).catch(() => { this.$message.error('删除失败'); });
            }).catch(() => {});
        }
    }
});
