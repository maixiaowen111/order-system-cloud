package com.example.order.service.impl;

import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.order.entity.Cart;
import com.example.order.feign.ProductFeignClient;
import com.example.order.mapper.CartMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.Serializable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 购物车越权修复（mock mapper，不碰真库）：
 *   改/删之前只按 cartId 操作、不校验归属 —— 任何人拿到别人的 cartId 就能改/删别人的购物车。
 *   现在 updateQuantity / remove 先查记录、比对 UserContext 归属：不是自己的 → 403，绝不落库。
 */
class CartServiceImplTest {

    private CartMapper cartMapper;
    private ProductFeignClient productFeignClient;
    private CartServiceImpl service;

    @BeforeEach
    void setUp() {
        cartMapper = mock(CartMapper.class);
        productFeignClient = mock(ProductFeignClient.class);
        service = new CartServiceImpl(cartMapper, productFeignClient);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 购物车记录属用户 5 */
    private static Cart cartOf5(Long id) {
        Cart c = new Cart();
        c.setId(id);
        c.setUserId(5L);
        c.setProductId(10L);
        c.setQuantity(2);
        return c;
    }

    @Test
    void 改别人的购物车_403_不落库() {
        when(cartMapper.selectById(1L)).thenReturn(cartOf5(1L));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.updateQuantity(1L, 5));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 删别人的购物车_403_不删除() {
        when(cartMapper.selectById(1L)).thenReturn(cartOf5(1L));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.remove(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        // BaseMapper 有 deleteById(Serializable) 与 deleteById(T) 两个重载，显式转 Serializable 消歧
        verify(cartMapper, never()).deleteById((Serializable) any());
    }

    @Test
    void 改自己的购物车_放行() {
        when(cartMapper.selectById(1L)).thenReturn(cartOf5(1L));
        UserContext.set(5L, "a", "USER");

        service.updateQuantity(1L, 5);

        verify(cartMapper).updateById(argThat(c ->
                c.getId().equals(1L) && c.getQuantity() == 5 && c.getUserId().equals(5L)));
    }

    @Test
    void 删自己的购物车_放行() {
        when(cartMapper.selectById(1L)).thenReturn(cartOf5(1L));
        UserContext.set(5L, "a", "USER");

        service.remove(1L);

        verify(cartMapper).deleteById((Serializable) 1L);
    }

    @Test
    void 购物车不存在_404() {
        when(cartMapper.selectById(1L)).thenReturn(null);
        UserContext.set(5L, "a", "USER");

        Throwable t = catchThrowable(() -> service.updateQuantity(1L, 5));

        assertThat(((BusinessException) t).getCode()).isEqualTo(404);
        verify(cartMapper, never()).updateById(any());
    }
}
