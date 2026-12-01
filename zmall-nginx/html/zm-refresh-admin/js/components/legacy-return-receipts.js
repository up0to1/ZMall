Vue.component('legacy-return-receipts', {
    template: `<section class="page-card">
        <h3>历史退回库存核对</h3>
        <p>按实物选择规格，每批仅登记已核实的数量，剩余数量可稍后继续登记。</p>
        <el-button :disabled="busy" @click="load(0)">查看待核对记录</el-button>
        <el-button :disabled="busy" @click="load(0,true)">缺凭证包裹（仅说明）</el-button>
        <p role="status">{{message}}</p>
        <el-table v-if="rows.length" :data="rows">
            <el-table-column prop="order_id" label="订单"></el-table-column>
            <el-table-column v-if="packageCases" prop="id" label="包裹"></el-table-column><el-table-column v-else prop="item_id" label="商品"></el-table-column>
            <el-table-column v-if="!packageCases" label="待核对"><template slot-scope="s">{{s.row.quantity-s.row.received}}</template></el-table-column>
            <el-table-column label="操作"><template slot-scope="s"><el-button v-if="!packageCases" :disabled="busy" @click="select(s.row)">核对实物</el-button><el-button :disabled="busy" @click="explain(s.row)">提交说明（不入库）</el-button></template></el-table-column>
        </el-table>
        <el-button v-if="rows.length===50" :disabled="busy" @click="load(rows[49].id,packageCases)">下一页</el-button>
        <el-dialog title="登记历史退回实收" :visible.sync="open" :close-on-click-modal="false">
            <p v-if="row">订单 {{row.order_id}}，待核对 {{row.quantity-row.received}} 件</p>
            <el-select v-model="sku" aria-label="实收规格" placeholder="选择实物对应的规格">
                <el-option v-for="s in options" :key="s.id" :value="s.id" :label="(s.name || s.sku_code) + ' · ' + s.id"></el-option>
            </el-select>
            <el-input-number v-if="row" v-model="quantity" aria-label="本批实收件数" :min="1" :max="row.quantity-row.received" :step-strictly="true"></el-input-number>
            <el-button :disabled="busy || !sku || !quantity" @click="receive">确认实收并入库</el-button>
        </el-dialog>
    </section>`,
    data() {
        return {rows:[], options:[], row:null, sku:null, quantity:1, busy:false, open:false, message:'', after:0,packageCases:false};
    },
    methods: {
        async load(after,packageCases=false) {
            this.busy=true;
            try {
                this.rows=await ZM.http.get('/items/admin/legacy-returns'+(packageCases?'/packages':''), {params:{after}});
                this.after=after; this.packageCases=packageCases;
                this.message=this.rows.length ? '' : '当前没有更多待核对记录';
            } catch (_) { this.message='读取待核对记录失败，请重试'; }
            finally { this.busy=false; }
        },
        async select(row) {
            this.busy=true;
            try {
                this.options=await ZM.http.get('/items/admin/legacy-returns/'+row.id+'/skus');
                this.row=row; this.sku=null; this.quantity=1;
                this.open=this.options.length>0;
                this.message=this.open ? '' : '此商品暂无可核对的 SKU';
            } catch (_) { this.message='读取商品规格失败，请重试'; }
            finally { this.busy=false; }
        },
        async explain(row) {
            let answer;
            try { answer=await this.$prompt('请说明为何无法核实该批规格或数量','历史退回说明',{inputValidator:v=>!!(v && v.trim() && v.length<=400)||'请填写1至400字'}); }
            catch (_) { return; }
            this.busy=true;
            try { await ZM.http.post('/items/admin/legacy-returns/'+(this.packageCases?'packages/':'')+row.id+'/explanation',{reason:answer.value}); this.message='已记录说明，未变更库存'; }
            catch (_) { this.message='未能确认说明已提交，请刷新核对'; }
            finally { this.busy=false; }
        },
        async receive() {
            if(this.busy) return;
            this.busy=true;
            try {
                await ZM.http.post('/items/admin/legacy-returns/'+this.row.id+'/receipt',
                    {skuId:this.sku, quantity:this.quantity, previouslyReceived:this.row.received});
                this.open=false;
                this.$message.success('本批实收入库成功');
                await this.load(this.after);
            } catch (_) {
                this.open=false;
                await this.load(this.after);
                this.$message.warning('请核对最新剩余数量后再登记');
            } finally { this.busy=false; }
        }
    }
});
