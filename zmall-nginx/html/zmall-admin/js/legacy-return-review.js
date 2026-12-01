Vue.component('legacy-return-review',{
    template:`<section><h2>历史退款待核对</h2><p>无回补结案仅关闭剩余待核对数量，不改变退款和库存。</p>
        <button :disabled="busy" @click="load(0)">查看旧单明细</button><button :disabled="busy" @click="load(0,true)">查看缺凭证包裹</button><p role="status">{{message}}</p>
        <div v-for="row in rows" :key="row.id">订单 {{row.order_id}}，<span v-if="packageCases">包裹 {{row.id}}，无可用扣减凭证。</span><span v-else>商品 {{row.item_id}}，剩余 {{row.quantity-row.received}} 件。</span>商家说明：{{row.merchant_note || '无'}}
        <button :disabled="busy || !row.merchant_note" @click="close(row)">无回补结案</button></div>
        <button v-if="rows.length===50" :disabled="busy" @click="load(rows[49].id,packageCases)">下一页</button></section>`,
    data(){return {busy:false,rows:[],message:'',after:0,packageCases:false}},
    methods:{
        client(){return axios.create({baseURL:'/api/items/admin/legacy-returns/platform',headers:{authorization:'Bearer '+sessionStorage.getItem('zmall-platform-token')}})},
        async load(after,packageCases=false){
            this.busy=true;
            try{this.rows=(await this.client().get(packageCases?'/packages':'/pending',{params:{after}})).data;this.after=after;this.packageCases=packageCases;this.message=this.rows.length?'':'无待处理记录'}
            catch(_){this.rows=[];this.message='读取失败，请确认平台管理员身份后重试'}
            finally{this.busy=false}
        },
        async close(row){
            let answer;
            try{answer=await this.$prompt('本操作不会入库。请输入结案原因','确认无回补结案',{inputValidator:v=>!!(v&&v.trim()&&v.length<=400)||'请填写1至400字'})}catch(_){return}
            this.busy=true;
            try{await this.client().post((this.packageCases?'/packages/':'/')+row.id+'/close',{reason:answer.value});await this.load(this.after,this.packageCases)}
            catch(_){this.message='结案结果未确认，请刷新核对'}
            finally{this.busy=false}
        }
    }
});
