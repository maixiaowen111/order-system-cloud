package com.example.order.service.impl;

import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.order.entity.Order;
import com.example.order.entity.OrderItem;
import com.example.order.feign.ProductFeignClient;
import com.example.order.feign.StockFeignClient;
import com.example.order.mapper.CartMapper;
import com.example.order.mapper.EventRecordMapper;
import com.example.order.mapper.OrderItemMapper;
import com.example.order.mapper.OrderMapper;
import com.example.order.validate.OrderValidateHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微服务订单的归属校验 + 状态条件更新（mock mapper，不碰真库）：
 *   归属：订单含收件人信息，detail/pay/cancel 都只能动自己的订单（403）
 *   并发：支付/取消用条件更新（markPaid/markCancelled 影响行数当闸门），
 *         没抢到的人不能改状态，更不能再恢复一次库存。
 */
class OrderServiceImplTest {

    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private StockFeignClient stockFeignClient;
    private OrderServiceImpl service;

    @BeforeEach
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        CartMapper cartMapper = mock(CartMapper.class);
        stockFeignClient = mock(StockFeignClient.class);
        ProductFeignClient productFeignClient = mock(ProductFeignClient.class);
        EventRecordMapper eventRecordMapper = mock(EventRecordMapper.class);
        OrderValidateHandler orderValidateChain = mock(OrderValidateHandler.class);

        service = new OrderServiceImpl(orderMapper, orderItemMapper, cartMapper,
                stockFeignClient, productFeignClient, eventRecordMapper,
                new ObjectMapper(), orderValidateChain);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 订单属于用户 5 */
    private static Order orderOf5(Long id, String status) {
        Order o = new Order();
        o.setId(id);
        o.setUserId(5L);
        o.setOrderNo("NO" + id);
        o.setStatus(status);
        o.setTotalAmount(new BigDecimal("1999.00"));
        return o;
    }

    // ---------- 归属校验：只能动自己的订单 ----------

    @Test
    void 不是订单主人_查详情403() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "PAID"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.detail(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderItemMapper, never()).selectList(any());
    }

    @Test
    void 不是订单主人_支付403() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.pay(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderMapper, never()).markPaid(any());
    }

    @Test
    void 不是订单主人_取消403_不碰状态不还库存() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderMapper, never()).markCancelled(any());
        verify(stockFeignClient, never()).restore(any());
    }

    @Test
    void 无用户上下文_取消401() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        // 不设置 UserContext → 内部校验兜底

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(401);
    }

    // ---------- 并发：条件更新防重复操作 ----------

    @Test
    void 并发支付_条件更新0行_拦下() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        // 另一个并发请求已抢先支付（状态已不是 WAIT_PAY）→ 本次影响行数=0
        when(orderMapper.markPaid(1L)).thenReturn(0);

        Throwable t = catchThrowable(() -> service.pay(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不允许支付");
    }

    @Test
    void 并发取消_条件更新0行_拦下且绝不重复恢复库存() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        // 另一个并发请求已抢先取消 → 本次 markCancelled 影响 0 行
        when(orderMapper.markCancelled(1L)).thenReturn(0);

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不允许取消");
        // 关键：没抢到取消权，绝不能还库存（否则两个取消各还一次，库存被凭空加回去）
        verify(stockFeignClient, never()).restore(any());
    }

    @Test
    void 支付成功_条件更新命中() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        when(orderMapper.markPaid(1L)).thenReturn(1);

        service.pay(1L);

        verify(orderMapper).markPaid(1L);
    }

    @Test
    void 取消成功_先抢到取消权_再恢复库存() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        when(orderMapper.markCancelled(1L)).thenReturn(1);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));

        service.cancel(1L);

        verify(orderMapper).markCancelled(1L);
        // 只有赢家才恢复库存，恢复的是订单里每一项的数量
        verify(stockFeignClient).restore(argThat(body ->
                body != null
                        && Long.valueOf(10L).equals(body.get("productId"))
                        && Integer.valueOf(2).equals(body.get("quantity"))));
    }

    @Test
    void 订单不存在_取消404() {
        when(orderMapper.selectById(1L)).thenReturn(null);
        UserContext.set(5L, "a", "USER");

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(404);
    }
}
