package com.example.order.service;

import com.example.order.dto.CreateOrderDTO;
import com.example.order.vo.OrderVO;
import java.util.List;

public interface OrderService {
    OrderVO create(CreateOrderDTO dto);
    OrderVO detail(Long id);
    List<OrderVO> myOrders();
    void pay(Long orderId);
    void cancel(Long orderId);
}
