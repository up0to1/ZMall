package com.hmall.social.governance;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import com.hmall.api.dto.ShopGovernanceDTO;
import java.util.*;
@RestController
@RequiredArgsConstructor
@RequestMapping("/shop")
public class GovernanceController {
 private final GovernanceService service;
 @GetMapping("/onboarding/my-shop-state") public ShopGovernanceDTO myState(){return service.myState();}
 @GetMapping("/internal/governance/{merchantId}") public ShopGovernanceDTO status(@PathVariable Long merchantId){return service.status(merchantId);}
 @GetMapping("/onboarding") public List<Map<String,Object>> mine(){return service.mine();}
 @PostMapping("/onboarding") public void submit(@RequestBody GovernanceService.Form f){service.submit(f);}
 @PutMapping("/onboarding/withdraw") public void withdraw(@RequestBody GovernanceService.Form f){service.withdraw(f);}
 @GetMapping("/admin/applications") public Map<String,Object> applications(@RequestParam(defaultValue="1") int pageNo,@RequestParam(defaultValue="20") int pageSize){return service.applications(pageNo,pageSize);}
 @PutMapping("/admin/applications/{id}/approve") public void approve(@PathVariable Long id,@RequestBody GovernanceService.Form f){service.approve(id,f);}
 @PutMapping("/admin/applications/{id}/reject") public void reject(@PathVariable Long id,@RequestBody GovernanceService.Form f){service.reject(id,f);}
 @GetMapping("/admin/shops") public Map<String,Object> shops(@RequestParam(defaultValue="1") int pageNo,@RequestParam(defaultValue="20") int pageSize){return service.shops(pageNo,pageSize);}
 @PutMapping("/admin/shops/{id}") public void edit(@PathVariable Long id,@RequestBody GovernanceService.Form f){service.edit(id,f);}
 @PutMapping("/admin/shops/{id}/state") public void state(@PathVariable Long id,@RequestParam String state,@RequestBody GovernanceService.Form f){service.state(id,state,f);}
 @GetMapping("/admin/shops/{id}/audit") public Map<String,Object> history(@PathVariable Long id,@RequestParam(defaultValue="1") int pageNo,@RequestParam(defaultValue="20") int pageSize){return service.history(id,pageNo,pageSize);}
 @DeleteMapping("/admin/shops/{id}") public void delete(@PathVariable Long id){service.delete(id);}
}
