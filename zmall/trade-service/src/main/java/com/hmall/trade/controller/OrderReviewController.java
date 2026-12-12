package com.hmall.trade.controller;

import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.ReviewLineDTO;
import com.hmall.trade.service.OrderReviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class OrderReviewController {
    private final OrderReviewService reviews;

    @GetMapping("/{orderId}/review-lines")
    public List<ReviewLineDTO> lines(@PathVariable Long orderId) {
        return reviews.lines(orderId);
    }

    /** Gateway blocks this path; social forwards the current buyer, not a request-supplied user ID. */
    @PostMapping("/internal/reviews")
    public void submit(@RequestBody CommentCreateDTO dto) {
        reviews.submit(dto);
    }
}
