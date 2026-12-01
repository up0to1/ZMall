package com.hmall.item.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.hmall.item.domain.po.Item;
import io.seata.core.context.RootContext;
import lombok.Data;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

/** SKU identity is immutable. Only zero-stock creation and explicit versioned display-field replacement are supported. */
@Service
public class InventorySkuCatalogService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    public InventorySkuCatalogService(JdbcTemplate jdbc,PlatformTransactionManager manager) {
        this.jdbc=jdbc;transactions=new TransactionTemplate(manager);
    }
    @Data public static class Result { private long operationId; private String skuId; private long revision; private String status; }

    public Result create(Long merchant,String key,SkuCatalogRequest.Create request) {
        validateActor(merchant,key);if(request==null||request.getItemId()==null||request.getItemId()<=0
                ||request.getSkuCode()==null||!request.getSkuCode().matches("[A-Za-z0-9._:-]{1,64}")
                ||request.getSpecification()==null||request.getSpecification().size()>16) {
            throw new IllegalArgumentException("需要商品、SKU编码和规格对象");
        }
        validateFields(request);
        request.getSpecification().forEach((name,value)->{
            if(name==null||name.isBlank()||name.length()>32||value==null||value.isBlank()||value.length()>128)
                throw new IllegalArgumentException("无效规格属性");
        });
        return write(merchant,key,"SKU_CREATE",request.getItemId(),null,request,null,
                request.getSkuCode(),new TreeMap<>(request.getSpecification()));
    }

    public Result edit(Long merchant,String key,Long skuId,SkuCatalogRequest.Edit request) {
        validateActor(merchant,key);if(skuId==null||skuId<=0||request==null||request.getExpectedRevision()==null
                ||request.getExpectedRevision()<0) throw new IllegalArgumentException("资料编辑需要SKU和有效版本");
        validateFields(request);
        var rows=jdbc.queryForList("SELECT spu_id FROM sku WHERE id=?",skuId);
        if(rows.isEmpty()) throw new IllegalArgumentException("SKU不存在");
        return write(merchant,key,"SKU_EDIT",number(rows.get(0),"spu_id"),skuId,request,request.getExpectedRevision(),null,null);
    }

    private Result write(Long merchant,String key,String type,long itemId,Long skuId,SkuCatalogRequest.Fields fields,
                         Long expected,String code,Map<String,String> spec) {
        Map<String,Object> payload=new TreeMap<>();payload.put("merchant",merchant);payload.put("itemId",itemId);
        payload.put("skuId",skuId);payload.put("type",type);payload.put("expectedRevision",expected);
        payload.put("skuCode",code);payload.put("specification",spec);payload.put("fields",fields);
        String hash=hash(encode(payload)),operationKey=type.toLowerCase(Locale.ROOT)+":"+merchant+":"+key;
        return transactions.execute(tx->{
            jdbc.update("INSERT INTO inventory_operation(operation_key,operation_type,payload_hash,status,global_xid) "
                    + "VALUES(?,?,?,'PENDING',?) ON DUPLICATE KEY UPDATE payload_hash=payload_hash",operationKey,type,hash,RootContext.getXID());
            var operation=jdbc.queryForMap("SELECT id,payload_hash,status,result_json FROM inventory_operation "
                    + "WHERE operation_key=? AND operation_type=? FOR UPDATE",operationKey,type);
            if(!hash.equals(operation.get("payload_hash"))) throw new InventoryConflictException("同一幂等键的内容不一致");
            if("SUCCEEDED".equals(operation.get("status"))) {
                try{return json.readValue(operation.get("result_json").toString(),Result.class);}
                catch(JsonProcessingException error){throw new IllegalStateException("SKU结果记录损坏",error);}
            }
            // Connector/J treats TINYINT(1) as Boolean; cast the enum so type 2 is not collapsed to true/type 1.
            var parents=jdbc.queryForList("SELECT id,status,creater,CAST(item_type AS SIGNED) AS item_type,stock FROM item WHERE id=? FOR UPDATE",itemId);
            if(parents.isEmpty()) throw new IllegalArgumentException("商品不存在");
            var parent=parents.get(0);
            if(!Objects.equals(merchant,parent.get("creater"))) throw new InventoryAuthorizationException("无权编辑其他商家的SKU");
            if(parent.get("item_type")==null||number(parent,"item_type")!=1||!Arrays.asList(1,2).contains(parent.get("status")))
                throw new IllegalArgumentException("仅已知普通商品可维护SKU");
            long id,revision;int stock,skuStatus,defaultSku;
            if(skuId==null) {
                long total=Objects.requireNonNull(jdbc.queryForObject("SELECT COALESCE(SUM(stock),0) FROM sku WHERE spu_id=? AND status=1",Long.class,itemId));
                if(total!=number(parent,"stock")) throw new InventoryConflictException("商品库存与规格汇总不一致，需要先对账");
                if(jdbc.queryForObject("SELECT COUNT(*) FROM sku WHERE spu_id=? AND sku_code=?",Long.class,itemId,code)>0
                        ||jdbc.queryForObject("SELECT COUNT(*) FROM sku WHERE spu_id=? AND spec_json=CAST(? AS JSON)",Long.class,itemId,encode(spec))>0)
                    throw new InventoryConflictException("SKU编码或规格组合已存在");
                defaultSku=jdbc.queryForObject("SELECT COUNT(*) FROM sku WHERE spu_id=?",Long.class,itemId)==0?1:0;
                var generated=new GeneratedKeyHolder();
                try {
                    jdbc.update(connection->{
                        var statement=connection.prepareStatement("INSERT INTO sku(spu_id,sku_code,name,price,stock,image,spec_json,bar_code,is_default,status,sort,revision) "
                                + "VALUES(?,?,?,?,0,?,?,?, ?,0,?,1)",Statement.RETURN_GENERATED_KEYS);
                        statement.setLong(1,itemId);statement.setString(2,code);statement.setString(3,fields.getName());
                        statement.setInt(4,fields.getPrice());statement.setString(5,fields.getImage());statement.setString(6,encode(spec));
                        statement.setString(7,fields.getBarCode());statement.setInt(8,defaultSku);statement.setInt(9,fields.getSort());return statement;
                    },generated);
                } catch(DuplicateKeyException conflict){throw new InventoryConflictException("SKU编码已存在");}
                id=Objects.requireNonNull(generated.getKey()).longValue();revision=1;stock=0;skuStatus=0;
            } else {
                var variants=jdbc.queryForList("SELECT id,spu_id,stock,status,is_default,revision FROM sku WHERE id=? FOR UPDATE",skuId);
                if(variants.isEmpty()||number(variants.get(0),"spu_id")!=itemId) throw new IllegalArgumentException("SKU归属已变化");
                var old=variants.get(0);long before=number(old,"revision");
                if(expected!=before) throw new InventoryConflictException("SKU版本已变化");
                revision=Math.addExact(before,1L);id=skuId;stock=Math.toIntExact(number(old,"stock"));
                skuStatus=Math.toIntExact(number(old,"status"));defaultSku=Math.toIntExact(number(old,"is_default"));
                if(jdbc.update("UPDATE sku SET name=?,price=?,image=?,bar_code=?,sort=?,revision=? WHERE id=? AND revision=?",
                        fields.getName(),fields.getPrice(),fields.getImage(),fields.getBarCode(),fields.getSort(),revision,id,before)!=1)
                    throw new InventoryConflictException("SKU发生并发修改");
            }
            if(defaultSku==1) jdbc.update("UPDATE item SET price=? WHERE id=?",fields.getPrice(),itemId);
            long operationId=number(operation,"id");
            jdbc.update("INSERT INTO inventory_movement(operation_id,order_line_ref,item_id,sku_id,delta,before_qty,after_qty,revision) "
                    + "VALUES(?,?,?,?,0,?,?,?)",operationId,"catalog:"+id,itemId,id,stock,stock,revision);
            Map<String,Object> event=new TreeMap<>();event.put("external_sku_id",Long.toString(id));event.put("revision",revision);
            event.put("available_qty",skuStatus==1?stock:0);event.put("stock_qty",stock);event.put("enabled",skuStatus==1);
            event.put("quality","ready");event.put("observed_at",Instant.now().toString());
            jdbc.update("INSERT INTO connector_outbox(event_id,event_type,merchant_id,resource_id,resource_revision,global_xid,payload) "
                    + "VALUES(?,'inventory.level.changed',?,?,?,?,?)",UUID.randomUUID().toString(),merchant,Long.toString(id),revision,RootContext.getXID(),encode(event));
            new CatalogRevisionWriter(jdbc).record(new Item().setId(itemId).setCreater(merchant).setStatus(((Number)parent.get("status")).intValue()));
            var result=new Result();result.setOperationId(operationId);result.setSkuId(Long.toString(id));result.setRevision(revision);result.setStatus("SUCCEEDED");
            jdbc.update("UPDATE inventory_operation SET status='SUCCEEDED',result_json=? WHERE id=?",encode(result),operationId);
            return result;
        });
    }

    private void validateFields(SkuCatalogRequest.Fields fields) {
        if(fields.getName()==null||fields.getName().isBlank()||fields.getName().length()>200
                ||fields.getPrice()==null||fields.getPrice()<0) throw new IllegalArgumentException("需要名称和非负分单位价格");
        fields.setImage(fields.getImage()==null?"":fields.getImage());fields.setBarCode(fields.getBarCode()==null?"":fields.getBarCode());
        fields.setSort(fields.getSort()==null?0:fields.getSort());
        if(fields.getImage().length()>512||fields.getBarCode().length()>64||fields.getSort()<0)
            throw new IllegalArgumentException("图片、条码或排序无效");
    }
    private void validateActor(Long merchant,String key) {
        if(merchant==null||merchant<=0||key==null||!key.matches("[A-Za-z0-9:_./-]{1,64}"))
            throw new IllegalArgumentException("需要商家和有效幂等键");
    }
    private long number(Map<String,Object> row,String field){Object value=row.get(field);
        return value instanceof Boolean?((Boolean)value?1L:0L):((Number)value).longValue();}
    private String encode(Object value) {
        try{return json.writeValueAsString(value);}catch(JsonProcessingException error){throw new IllegalStateException("SKU序列化失败",error);}
    }
    private String hash(String value) {
        try {byte[] digest=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            var result=new StringBuilder();for(byte b:digest)result.append(String.format("%02x",b&0xff));return result.toString();
        }catch(java.security.NoSuchAlgorithmException error){throw new IllegalStateException(error);}
    }
}
