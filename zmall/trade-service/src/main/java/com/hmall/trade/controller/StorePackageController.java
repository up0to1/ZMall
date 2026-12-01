package com.hmall.trade.controller;
import com.hmall.trade.service.StorePackageService;
import com.hmall.trade.domain.dto.ShipOrderDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class StorePackageController {
 private final StorePackageService packages;
 @GetMapping("/{id}/packages") public List<Map<String,Object>> buyer(@PathVariable Long id){return packages.list(id,false);}
 @GetMapping("/merchant/{id}/packages") public List<Map<String,Object>> merchant(@PathVariable Long id){return packages.list(id,true);}
 @PutMapping("/{id}/packages/{packageId}/{action}") public void buyerChange(@PathVariable Long id,@PathVariable Long packageId,@PathVariable String action){packages.change(id,packageId,false,action,null);}
 @PutMapping("/merchant/{id}/packages/{packageId}/{action}") public void merchantChange(@PathVariable Long id,@PathVariable Long packageId,@PathVariable String action,@RequestBody(required=false) ShipOrderDTO shipping){packages.change(id,packageId,true,action,shipping);}
}
