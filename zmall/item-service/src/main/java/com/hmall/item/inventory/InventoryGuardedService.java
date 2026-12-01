package com.hmall.item.inventory;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.baomidou.mybatisplus.extension.kotlin.KtUpdateChainWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmall.common.exception.BadRequestException;
import org.springframework.transaction.annotation.Transactional;
import java.io.Serializable;
import java.util.Collection;
import java.util.Map;

/** Reject blind service writes in SKU mode. Explicit item/ledger paths remain responsible for their own invariants. */
public abstract class InventoryGuardedService<M extends BaseMapper<T>, T> extends ServiceImpl<M,T> {

    protected final void requireLegacyGenericWrite() {
        throw new BadRequestException("SKU_REQUIRED：请使用有版本和幂等保护的受控写入口");
    }

    @Override @Transactional(rollbackFor=Exception.class)
    public boolean saveBatch(Collection<T> rows,int size) { requireLegacyGenericWrite(); return super.saveBatch(rows,size); }
    @Override @Transactional(rollbackFor=Exception.class)
    public boolean saveOrUpdateBatch(Collection<T> rows,int size) { requireLegacyGenericWrite(); return super.saveOrUpdateBatch(rows,size); }
    @Override @Transactional(rollbackFor=Exception.class)
    public boolean updateBatchById(Collection<T> rows,int size) { requireLegacyGenericWrite(); return super.updateBatchById(rows,size); }
    @Override @Transactional(rollbackFor=Exception.class)
    public boolean saveOrUpdate(T row) { requireLegacyGenericWrite(); return super.saveOrUpdate(row); }
    @Override
    public boolean saveOrUpdate(T row,Wrapper<T> filter) { requireLegacyGenericWrite(); return super.saveOrUpdate(row,filter); }
    @Override
    public boolean update(T row,Wrapper<T> filter) { requireLegacyGenericWrite(); return super.update(row,filter); }
    @Override
    public boolean remove(Wrapper<T> filter) { requireLegacyGenericWrite(); return super.remove(filter); }
    @Override
    public boolean removeByMap(Map<String,Object> filter) { requireLegacyGenericWrite(); return super.removeByMap(filter); }
    @Override
    public boolean removeByIds(Collection<? extends Serializable> ids) { requireLegacyGenericWrite(); return super.removeByIds(ids); }
    @Override
    public LambdaUpdateChainWrapper<T> lambdaUpdate() { requireLegacyGenericWrite(); return super.lambdaUpdate(); }
    @Override
    public UpdateChainWrapper<T> update() { requireLegacyGenericWrite(); return super.update(); }
    @Override
    public KtUpdateChainWrapper<T> ktUpdate() { requireLegacyGenericWrite(); return super.ktUpdate(); }
}
