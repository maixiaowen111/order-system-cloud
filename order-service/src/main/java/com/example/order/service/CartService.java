package com.example.order.service;

import com.example.order.dto.AddCartDTO;
import com.example.order.vo.CartVO;
import java.util.List;

public interface CartService {
    void add(AddCartDTO dto);
    List<CartVO> myCart();
    void updateQuantity(Long cartId, Integer quantity);
    void remove(Long cartId);
}
