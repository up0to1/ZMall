// 粉丝管理页面组件
Vue.component('fans-list-page', {
    mixins: [ZMA.pagedList('/shop/fans/page', 'keyword')],
    template: `
    <div>
        <!-- 粉丝统计 -->
        <div v-if="!zmaUnknown" class="zma-summary" style="display:flex;gap:15px;margin-bottom:20px;">
            <div class="page-card" style="flex:1;text-align:center;padding:15px;">
                <div style="font-size:28px;font-weight:bold;color:#171717;">{{stats.totalFans || 0}}</div>
                <div style="font-size:14px;color:#666666;margin-top:5px;">粉丝总数</div>
            </div>
            <div class="page-card" style="flex:1;text-align:center;padding:15px;">
                <div style="font-size:28px;font-weight:bold;color:#171717;">{{stats.todayNew || 0}}</div>
                <div style="font-size:14px;color:#666666;margin-top:5px;">今日新增</div>
            </div>
            <div class="page-card" style="flex:1;text-align:center;padding:15px;">
                <div style="font-size:28px;font-weight:bold;color:#171717;">{{stats.weekNew || 0}}</div>
                <div style="font-size:14px;color:#666666;margin-top:5px;">本周新增</div>
            </div>
            <div class="page-card" style="flex:1;text-align:center;padding:15px;">
                <div style="font-size:28px;font-weight:bold;color:#333333;">{{Number.isSafeInteger(stats.recentPaidFans) && stats.recentPaidFans >= 0 ? stats.recentPaidFans : '暂不可用'}}</div>
                <div style="font-size:14px;color:#666666;margin-top:5px;">活跃粉丝</div>
                <div style="font-size:12px;color:#666666;">近 7 天在本店完成付款</div>
            </div>
        </div>

        <!-- 粉丝列表 -->
        <div class="page-card">
            <div class="page-header">
                <h3>粉丝列表</h3>
            </div>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <div class="search-bar" style="margin-bottom:15px;">
                <el-input v-model="searchValue" @keyup.enter.native="applySearch" @clear="resetSearch" label="搜索粉丝用户ID" placeholder="搜索粉丝用户ID" size="small" style="width:220px;" clearable prefix-icon="el-icon-search"></el-input>
                <el-button type="primary" size="small" icon="el-icon-search" @click="applySearch">搜索</el-button>
                <el-button size="small" @click="resetSearch">重置</el-button>
            </div>
            <el-table :empty-text="zmaEmptyText" :data="rows" v-loading="loading" size="small" style="width:100%;">
                <el-table-column prop="userId" label="用户ID" width="150"></el-table-column>
                <el-table-column prop="createTime" label="关注时间" width="200">
                    <template slot-scope="scope">{{formatDate(scope.row.createTime)}}</template>
                </el-table-column>
                <el-table-column label="关注时长">
                    <template slot-scope="scope">
                        <span>{{calcDuration(scope.row.createTime)}}</span>
                    </template>
                </el-table-column>
            </el-table>
            <div style="margin-top:15px;text-align:right;display:flex;align-items:center;justify-content:flex-end;gap:8px;">
                <span v-if="listReady" style="font-size:14px;color:#666666;">共 {{total}} 条 / 共 {{Math.ceil(total/pageSize)||1}} 页</span>
                <el-pagination background layout="prev, pager, next, jumper" :total="total" :page-size="pageSize" :current-page="currentPage" @current-change="changePage"></el-pagination>
            </div>
        </div>
    </div>
    `,
    data() {
        return {
            stats: {},
        };
    },
    mounted() {
        this.loadStats();
        this.loadPage();
    },
    methods: {
        formatDate(val) { return ZM.formatDate(val); },
        loadStats() {
            ZM.http.get('/shop/fans/stats').then(res => {
                this.stats = res || {};
            }).catch(() => {});
        },
        calcDuration(createTime) {
            if (!createTime) return '-';
            var d = new Date(createTime);
            var now = new Date();
            var diff = now - d;
            var days = Math.floor(diff / 86400000);
            if (days < 1) return '今天';
            if (days < 30) return days + '天';
            if (days < 365) return Math.floor(days / 30) + '个月';
            return Math.floor(days / 365) + '年' + (Math.floor((days % 365) / 30) ? Math.floor((days % 365) / 30) + '个月' : '');
        }
    }
});
