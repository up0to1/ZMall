package com.hmall.trade.controller;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequiredArgsConstructor
public class MerchantReferenceController {
 private final JdbcTemplate jdbc;
 @GetMapping("/orders/internal/governance/{id}/references")
 public long references(@PathVariable Long id) {
  long count=0;
  List<Map<String,Object>> columns=jdbc.queryForList("SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND COLUMN_NAME IN ('merchant_id','shop_id')");
  for(Map<String,Object> c:columns){String t=c.get("TABLE_NAME").toString(), col=c.get("COLUMN_NAME").toString();
   if(!t.matches("[A-Za-z0-9_]+")||!col.matches("[A-Za-z0-9_]+"))throw new IllegalStateException("Unsupported reference identifier");
   count+=jdbc.queryForObject("SELECT COUNT(*) FROM `"+t+"` WHERE `"+col+"`=?",Long.class,id);
  }
  if(jdbc.queryForObject("SELECT COUNT(*) FROM order_detail WHERE merchant_id IS NULL",Long.class)>0)count++;
  return count;
 }
}
