package com.example.order.controller;

import com.example.common.Result;
import com.example.order.dto.AddCartDTO;
import com.example.order.service.CartService;
import com.example.order.vo.CartVO;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/cart")
@RequiredArgsConstructor
public class CartController {

    private final CartService cartService;

    @PostMapping
    public Result<Void> add(@Validated @RequestBody AddCartDTO dto) {
        cartService.add(dto);
        return Result.success();
    }

    @GetMapping
    public Result<List<CartVO>> myCart() {
        return Result.success(cartService.myCart());
    }

    @PutMapping("/{cartId}")
    public Result<Void> update(@PathVariable Long cartId, @RequestBody AddCartDTO dto) {
        cartService.updateQuantity(cartId, dto.getQuantity());
        return Result.success();
    }

    @DeleteMapping("/{cartId}")
    public Result<Void> remove(@PathVariable Long cartId) {
        cartService.remove(cartId);
        return Result.success();
    }
}
