package com.hmall.trade.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.trade.domain.dto.OrderFormDTO;
import io.seata.core.context.RootContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.security.MessageDigest;
import java.util.List;

/** Request mapping lives in the same branch transaction as the order, not in a short-lived cache. */
@Service
public class CheckoutRequestStore {
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier verifier;
    private final ObjectMapper json=new ObjectMapper().configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY,true);
    public CheckoutRequestStore(JdbcTemplate jdbc,GlobalCommitVerifier verifier){this.jdbc=jdbc;this.verifier=verifier;}
    public void validateKey(String key) {
        if(key==null || !key.matches("[A-Za-z0-9][A-Za-z0-9._:-]{15,127}"))throw CheckoutException.invalid();
    }
    public String fingerprint(OrderFormDTO form) {
        if(form==null || form.getPaymentType()==null || form.getPaymentType()<1 || form.getPaymentType()>3
                || form.getDetails()==null || form.getDetails().isEmpty() || form.getDetails().size()>100
                || (form.getAddressId()!=null && form.getAddressId()<=0) || (form.getCouponId()!=null && form.getCouponId()<=0)
                || (form.getOutfitTaskId()!=null && form.getOutfitTaskId().length()>128)
                || form.getDetails().stream().anyMatch(d->d==null || d.getItemId()==null || d.getItemId()<=0
                    || d.getNum()==null || d.getNum()<=0 || (d.getSkuId()!=null && d.getSkuId()<=0)))throw CheckoutException.invalid();
        try {
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(form));
            StringBuilder hash=new StringBuilder(64);for(byte b:bytes)hash.append(String.format("%02x",b&255));return hash.toString();
        } catch(java.io.IOException | java.security.NoSuchAlgorithmException error){throw CheckoutException.invalid();}
    }
    public Request find(long user,String key){return find(user,key,false);}
    public Long committedBuyerOrder(long buyer,String reference) {
        if(reference==null || !reference.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw CheckoutException.invalid();
        Request request=find(buyer,"buyer-preview:"+reference);
        if(request==null) throw CheckoutException.unconfirmed();
        return replay(request,request.hash);
    }
    private Request find(long user,String key,boolean lock) {
        List<Request> rows=jdbc.query("SELECT id,user_id,payload_hash,order_id,global_xid FROM checkout_request "
                + "WHERE user_id=? AND request_key=?"+(lock?" FOR UPDATE":""),(row,index)->
                new Request(row.getLong(1),row.getLong(2),row.getString(3),(Long)row.getObject(4),row.getString(5)),user,key);
        return rows.isEmpty()?null:rows.get(0);
    }
    /** null means this transaction owns the new reservation; an existing request must be replayed. */
    public Request claim(long user,String key,String hash) {
        requireTransaction();validateKey(key);
        if(user<=0 || hash==null || !hash.matches("[a-f0-9]{64}"))throw CheckoutException.invalid();
        try {
            jdbc.update("INSERT INTO checkout_request(id,user_id,request_key,payload_hash,global_xid) VALUES(?,?,?,?,?)",
                    IdWorker.getId(),user,key,hash,RootContext.getXID());return null;
        } catch(DuplicateKeyException conflict) {
            // Locking read sees the winning transaction even at MySQL's REPEATABLE READ isolation.
            Request existing=find(user,key,true);
            if(existing==null)throw CheckoutException.unconfirmed();
            return existing;
        }
    }
    public void complete(long user,String key,long orderId) {
        requireTransaction();
        if(jdbc.update("UPDATE checkout_request SET order_id=? WHERE user_id=? AND request_key=? AND global_xid=? AND order_id IS NULL",
                orderId,user,key,RootContext.getXID())!=1)throw CheckoutException.unconfirmed();
    }
    public Long replay(Request request,String hash) {
        if(request==null)throw CheckoutException.unconfirmed();
        if(!request.hash.equals(hash))throw new CheckoutException(409,"CHECKOUT_KEY_CONFLICT","该请求键已用于不同订单内容，请先核对原订单");
        if(request.orderId==null || request.xid==null || request.xid.isBlank()
                || verifier.status(request.xid)!=CommitState.COMMITTED)throw CheckoutException.unconfirmed();
        Integer owned=jdbc.queryForObject("SELECT COUNT(*) FROM `order` WHERE id=? AND user_id=?",Integer.class,request.orderId,request.user);
        if(owned==null || owned!=1)throw CheckoutException.unconfirmed();
        return request.orderId;
    }
    private void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive() || RootContext.getXID()==null || RootContext.getXID().isBlank())
            throw new IllegalStateException("下单请求映射必须与订单处于同一本地和全局事务");
    }
    public static final class Request {
        final long id,user;final String hash,xid;final Long orderId;
        Request(long id,long user,String hash,Long orderId,String xid){this.id=id;this.user=user;this.hash=hash;this.orderId=orderId;this.xid=xid;}
    }
}
