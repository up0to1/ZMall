package com.hmall.social.governance;
import com.hmall.api.client.MerchantAccountClient;
import com.hmall.api.dto.ShopGovernanceDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.common.exception.*;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@org.springframework.stereotype.Service
@RequiredArgsConstructor
public class GovernanceService {
 private final JdbcTemplate jdbc;
 private final TransactionTemplate tx;
 private final MerchantAccountClient accounts;
 private final com.hmall.api.client.MerchantReferenceClient.Item itemReferences;
 private final com.hmall.api.client.MerchantReferenceClient.Trade tradeReferences;
 private final com.hmall.api.client.MerchantReferenceClient.Pay payReferences;
 @Data public static class Form { private String shopName,contact,phone,address,description,reason; private Long version; }
 private void validate(Form f) {
  f.shopName=bounded(f.shopName,128); f.contact=bounded(f.contact,128);
  f.phone=bounded(f.phone,32); f.address=bounded(f.address,512);
  if(!f.phone.matches("[+0-9 ()-]{5,32}")) throw new BadRequestException("联系电话格式无效");
  if(f.description!=null && f.description.length()>4000) throw new BadRequestException("经营说明过长");
 }
 private String bounded(String value,int max) {
  if(value==null||value.trim().isEmpty()||value.trim().length()>max)throw new BadRequestException("资料缺失或超过长度限制");
  return value.trim();
 }
 private Long actor(){ Long id=UserContext.getUser(); if(id==null)throw new ForbiddenException("请登录");return id; }
 private void admin(){if(!Integer.valueOf(3).equals(accounts.role(actor())))throw new ForbiddenException("仅平台管理员可操作");}
 private void audit(Long id,String action,String reason){if(reason!=null&&reason.length()>512)throw new BadRequestException("理由过长");jdbc.update("INSERT INTO merchant_governance_audit(actor_id,merchant_id,action,reason) VALUES(?,?,?,?)",actor(),id,action,reason);}
 private void changed(int n){if(n!=1)throw new BadRequestException("状态或版本已变化，请刷新");}
 public ShopGovernanceDTO status(Long merchantId){
  List<String> states=jdbc.queryForList("SELECT state FROM shop_governance WHERE merchant_id=?",String.class,merchantId);
  ShopGovernanceDTO d=new ShopGovernanceDTO();d.setMerchantId(merchantId);d.setState(states.isEmpty()?"ABSENT":states.get(0));d.setActive("ACTIVE".equals(d.getState()));return d;
 }
 public ShopGovernanceDTO myState(){return status(actor());}
 public List<Map<String,Object>> mine(){accounts.role(actor());return jdbc.queryForList("SELECT * FROM merchant_application WHERE user_id=?",actor());}
 public void submit(Form f){
  Long id=actor();if(!Integer.valueOf(1).equals(accounts.role(id)))throw new ForbiddenException("仅普通账号可申请");
  validate(f);
  tx.execute(s->{List<Map<String,Object>> a=jdbc.queryForList("SELECT * FROM merchant_application WHERE user_id=? FOR UPDATE",id);
   if(a.isEmpty())jdbc.update("INSERT INTO merchant_application(user_id,shop_name,contact,phone,address,description,state) VALUES(?,?,?,?,?,?,'PENDING')",id,f.shopName,f.contact,f.phone,f.address,f.description);
   else changed(jdbc.update("UPDATE merchant_application SET shop_name=?,contact=?,phone=?,address=?,description=?,state='PENDING',version=version+1,reason=NULL WHERE user_id=? AND version=? AND state IN ('WITHDRAWN','REJECTED','CLOSED')",f.shopName,f.contact,f.phone,f.address,f.description,id,f.version));
   audit(id,"SUBMIT",null);return null;});
 }
 public void withdraw(Form f){if(!Integer.valueOf(1).equals(accounts.role(actor())))throw new ForbiddenException("仅普通账号可撤回");tx.execute(s->{changed(jdbc.update("UPDATE merchant_application SET state='WITHDRAWN',version=version+1 WHERE user_id=? AND version=? AND state='PENDING'",actor(),f.version));audit(actor(),"WITHDRAW",null);return null;});}
 public Map<String,Object> applications(int pageNo,int pageSize){admin();return page("merchant_application", "SELECT * FROM merchant_application ORDER BY updated_at DESC",pageNo,pageSize);}
 public void reject(Long id,Form f){admin();if(f.reason==null||f.reason.isBlank())throw new BadRequestException("请填写驳回理由");tx.execute(s->{changed(jdbc.update("UPDATE merchant_application SET state='REJECTED',version=version+1,reviewer_id=?,reason=? WHERE user_id=? AND version=? AND state='PENDING'",actor(),f.reason,id,f.version));audit(id,"REJECT",f.reason);return null;});}
 public void approve(Long id,Form f){admin();
  Boolean complete=tx.execute(s->{Map<String,Object>a=jdbc.queryForMap("SELECT * FROM merchant_application WHERE user_id=? FOR UPDATE",id);
   long v=((Number)a.get("version")).longValue();String state=(String)a.get("state");
   if(f.version==null||f.version!=v)throw new BadRequestException("版本已变化");
   if("APPROVED".equals(state))return true;
   if("APPROVING".equals(state))return false;
   if(!"PENDING".equals(state))throw new BadRequestException("申请不可审核");
   jdbc.update("UPDATE merchant_application SET state='APPROVING',reviewer_id=? WHERE user_id=?",actor(),id);
   if(!jdbc.queryForList("SELECT id FROM shop WHERE id=? OR user_id=?",Long.class,id,id).isEmpty())throw new BadRequestException("账号已存在店铺，不能重复入驻");
   jdbc.update("INSERT INTO shop(id,user_id,shop_name,contact_phone,address,description,create_time,update_time) VALUES(?,?,?,?,?,?,NOW(),NOW())",id,id,a.get("shop_name"),a.get("phone"),a.get("address"),a.get("description"));
   if(jdbc.update("UPDATE shop_governance SET state='PROVISIONING',version=version+1 WHERE merchant_id=? AND state='DELETED'",id)==0)
    jdbc.update("INSERT INTO shop_governance(merchant_id,state) VALUES(?,'PROVISIONING')",id);audit(id,"APPROVING",null);return false;});
  if(Boolean.TRUE.equals(complete))return;
  accounts.convert(id);
  tx.execute(s->{
   Map<String,Object> application=jdbc.queryForMap("SELECT state,version FROM merchant_application WHERE user_id=? FOR UPDATE",id);
   if("APPROVED".equals(application.get("state")))return null;
   if(!"APPROVING".equals(application.get("state"))||!f.version.equals(((Number)application.get("version")).longValue()))throw new BadRequestException("审批状态已变化");
   changed(jdbc.update("UPDATE shop_governance SET state='ACTIVE',version=version+1 WHERE merchant_id=? AND state='PROVISIONING'",id));
   changed(jdbc.update("UPDATE merchant_application SET state='APPROVED' WHERE user_id=? AND state='APPROVING'",id));
   audit(id,"APPROVE",null);return null;
  });
 }
 public Map<String,Object> shops(int pageNo,int pageSize){admin();return page("shop", "SELECT s.*,g.state,g.version FROM shop s JOIN shop_governance g ON s.id=g.merchant_id ORDER BY s.id",pageNo,pageSize);}
 public void state(Long id,String state,Form f){
  admin();
  if(!Set.of("ACTIVE","FROZEN").contains(state))throw new BadRequestException("经营状态无效");
  String previous="ACTIVE".equals(state)?"FROZEN":"ACTIVE";
  tx.execute(s->{
   changed(jdbc.update("UPDATE shop_governance SET state=?,version=version+1 WHERE merchant_id=? AND version=? AND state=?",state,id,f.version,previous));
   // Also sweep previously frozen stores on recovery. No product is automatically republished.
   itemReferences.unlist(id);
   audit(id,state,f.reason);
   return null;
  });
 }
 public void delete(Long id) {
  admin();
  tx.execute(s->{Map<String,Object> g=jdbc.queryForMap("SELECT state FROM shop_governance WHERE merchant_id=? FOR UPDATE",id);
   if(!Set.of("ACTIVE","FROZEN").contains(g.get("state")))throw new BadRequestException("店铺状态不允许删除");
   jdbc.update("UPDATE shop_governance SET state='DELETING',version=version+1 WHERE merchant_id=?",id);audit(id,"DELETE_CHECK",null);return null;});
  try {
   for(Long refs:Arrays.asList(itemReferences.count(id),tradeReferences.count(id),payReferences.count(id),accounts.references(id))) {
    if(refs==null||refs!=0)throw new BadRequestException("店铺存在商品、交易、资金或业务引用");
   }
   Long local=jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM shop_feed WHERE shop_id=?)+(SELECT COUNT(*) FROM shop_follow WHERE shop_id=?)",Long.class,id,id);
   if(local==null||local!=0)throw new BadRequestException("店铺存在内容或关注引用");
   tx.execute(s->{
    changed(jdbc.update("UPDATE shop_governance SET state='DELETED',version=version+1 WHERE merchant_id=? AND state='DELETING'",id));
    // The local schemas share a MySQL instance. Revoke merchant authority atomically with shop removal.
    changed(jdbc.update("UPDATE `hm-user`.`user` SET role=1,authority_version=authority_version+1 WHERE id=? AND role=2",id));
    jdbc.update("UPDATE `hm-user`.source_store_delegation SET status='REVOKED',delegation_version=delegation_version+1 WHERE store_id=? AND status='ACTIVE'",id.toString());
    jdbc.update("DELETE FROM shop_address WHERE shop_id=?",id);
    changed(jdbc.update("DELETE FROM shop WHERE id=? AND user_id=?",id,id));
    jdbc.update("UPDATE merchant_application SET state='CLOSED',version=version+1 WHERE user_id=? AND state='APPROVED'",id);
    audit(id,"DELETE",null);
    return null;
   });
  } catch(RuntimeException failure) {
   tx.execute(s->{jdbc.update("UPDATE shop_governance SET state='FROZEN',version=version+1 WHERE merchant_id=? AND state='DELETING'",id);audit(id,"DELETE_REFUSED",failure.getClass().getSimpleName());return null;});
   throw new BadRequestException("删除未完成：存在业务引用或依赖无法核验；店铺已冻结");
  }
 }
 public Map<String,Object> page(String table,String query,int pageNo,int pageSize) {
  if(pageNo<1||pageSize<1||pageSize>100)throw new BadRequestException("分页参数无效");
  return Map.of("list",jdbc.queryForList(query+" LIMIT ? OFFSET ?",pageSize,(long)(pageNo-1)*pageSize),"total",jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class),"pageNo",pageNo,"pageSize",pageSize);
 }
 public void edit(Long id,Form f) {
  admin();validate(f);
  tx.execute(s->{changed(jdbc.update("UPDATE shop_governance SET version=version+1 WHERE merchant_id=? AND version=? AND state IN ('ACTIVE','FROZEN')",id,f.version));
   changed(jdbc.update("UPDATE shop SET shop_name=?,contact_phone=?,address=?,description=?,update_time=NOW() WHERE id=? AND user_id=?",f.shopName,f.phone,f.address,f.description,id,id));audit(id,"EDIT",f.reason);return null;});
 }
 public Map<String,Object> history(Long id,int pageNo,int pageSize) {
  admin();if(pageNo<1||pageSize<1||pageSize>100)throw new BadRequestException("分页参数无效");
  return Map.of("list",jdbc.queryForList("SELECT * FROM merchant_governance_audit WHERE merchant_id=? ORDER BY id DESC LIMIT ? OFFSET ?",id,pageSize,(long)(pageNo-1)*pageSize),"total",jdbc.queryForObject("SELECT COUNT(*) FROM merchant_governance_audit WHERE merchant_id=?",Long.class,id),"pageNo",pageNo,"pageSize",pageSize);
 }
}

