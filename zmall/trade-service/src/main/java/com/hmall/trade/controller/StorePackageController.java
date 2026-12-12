package com.hmall.trade.controller;
import com.hmall.trade.service.StorePackageService;
import com.hmall.trade.service.CheckoutException;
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
 @PutMapping("/internal/mallwork-buyer-aftersales/{id}/{packageId}/{action}")
 public void buyerAftersales(@PathVariable Long id, @PathVariable Long packageId, @PathVariable String action,
                            @RequestParam int expectedStatus) {
  packages.buyerAftersales(id, packageId, action, expectedStatus);
 }
 @ExceptionHandler(CheckoutException.class)
 public org.springframework.http.ResponseEntity<?> checkoutConflict(CheckoutException error) {
  return org.springframework.http.ResponseEntity.status(error.getCode()).body(Map.of("reason_code", error.getErrorCode()));
 }
 @PutMapping("/merchant/{id}/packages/{packageId}/{action}") public void merchantChange(@PathVariable Long id,@PathVariable Long packageId,@PathVariable String action,@RequestBody(required=false) ShipOrderDTO shipping){packages.change(id,packageId,true,action,shipping);}
}
