// 商品分类页面组件
Vue.component('goods-category-page', {
    template: `
    <div>
        <div class="page-card">
            <div class="page-header">
                <h3>商品分类</h3>
                <el-button size="small" @click="loadList" :loading="loading">刷新</el-button>
            </div>
            <p class="zma-help">全站商品分类由平台管理员维护，商家可以在此查看。</p>
        <zma-request-state :requests="zmaRequests"></zma-request-state>
            <el-table :empty-text="zmaEmptyText" :data="tableData" border stripe v-loading="loading" row-key="id" default-expand-all :tree-props="{children:'children',hasChildren:'hasChildren'}">
                <el-table-column prop="id" label="ID" width="80" align="center"></el-table-column>
                <el-table-column prop="name" label="分类名称" min-width="200"></el-table-column>
                <el-table-column prop="sort" label="排序" width="80" align="center"></el-table-column>
            </el-table>
        </div>
    </div>
    `,
    data() {
        return {
            loading: false,
            listRequestVersion: 0,
            tableData: []
        };
    },
    mounted() {
        this.loadList();
    },
    methods: {
        loadList() {
            const requestVersion = ++this.listRequestVersion;
            this.loading = true;
            ZM.http.get('/categories').then(res => {
                if (requestVersion !== this.listRequestVersion) return;
                this.loading = false;
                let list = Array.isArray(res) ? res : (res.records || res.list || []);
                // 构建树形结构
                const map = {};
                const tree = [];
                list.forEach(item => { map[item.id] = { ...item, children: [] }; });
                list.forEach(item => {
                    if (item.parentId && map[item.parentId]) {
                        map[item.parentId].children.push(map[item.id]);
                    } else {
                        tree.push(map[item.id]);
                    }
                });
                // 清理空children
                const clean = nodes => nodes.forEach(n => { if (n.children.length === 0) delete n.children; else clean(n.children); });
                clean(tree);
                this.tableData = tree;
            }).catch(() => {
                if (requestVersion !== this.listRequestVersion) return;
                this.loading = false;
                this.tableData = [];
            });
        }
    }
});
