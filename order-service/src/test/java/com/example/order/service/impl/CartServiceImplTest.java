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

    // ---------- 购物车数量校验：0/负数/超上限一律拦下，绝不写库 ----------

    private static com.example.order.dto.AddCartDTO dtoOf(Long productId, Integer quantity) {
        com.example.order.dto.AddCartDTO dto = new com.example.order.dto.AddCartDTO();
        dto.setProductId(productId);
        dto.setQuantity(quantity);
        return dto;
    }

    @Test
    void 加购_数量0_400_不写库() {
        Throwable t = catchThrowable(() -> service.add(dtoOf(10L, 0)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("大于 0");
        verify(cartMapper, never()).insert(any());
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 加购_数量负数_400_不写库() {
        Throwable t = catchThrowable(() -> service.add(dtoOf(10L, -5)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(cartMapper, never()).insert(any());
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 加购_数量超上限_400_不写库() {
        Throwable t = catchThrowable(() -> service.add(dtoOf(10L, 1000)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("999");
        verify(cartMapper, never()).insert(any());
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 加购_数量为空_400_不写库() {
        Throwable t = catchThrowable(() -> service.add(dtoOf(10L, null)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("数量不能为空");
        verify(cartMapper, never()).insert(any());
    }

    @Test
    void 加购_商品id为空_400_不写库() {
        Throwable t = catchThrowable(() -> service.add(dtoOf(null, 2)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("商品不能为空");
        verify(cartMapper, never()).insert(any());
    }

    @Test
    void 改数量_数量0_400_不查库不改库() {
        Throwable t = catchThrowable(() -> service.updateQuantity(1L, 0));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        // 非法数量在归属校验之前就拦下：连 cartMapper.selectById 都不该发生
        verify(cartMapper, never()).selectById(any());
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 改数量_数量负数_400() {
        Throwable t = catchThrowable(() -> service.updateQuantity(1L, -1));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 改数量_数量超上限_400() {
        Throwable t = catchThrowable(() -> service.updateQuantity(1L, 1000));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("999");
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 改数量_数量为空_400() {
        Throwable t = catchThrowable(() -> service.updateQuantity(1L, null));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("数量不能为空");
        verify(cartMapper, never()).updateById(any());
    }

    @Test
    void 加购_合法数量_正常插入() {
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(cartMapper.selectOne(any())).thenReturn(null);
        UserContext.set(5L, "a", "USER");

        service.add(dtoOf(10L, 2));

        verify(cartMapper).insert(any());
    }

    // ---------- 合并数量上限：已有 + 本次 不能超 999，超了 400 且不写库 ----------

    @Test
    void 加购_已有900再买200_400_不写库() {
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        Cart exist = cartOf5(1L);
        exist.setQuantity(900);
        when(cartMapper.selectOne(any())).thenReturn(exist);
        UserContext.set(5L, "a", "USER");

        Throwable t = catchThrowable(() -> service.add(dtoOf(10L, 200)));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("999");
        // 合并超限直接拦下，不写库 → 购物车仍保持 900
        verify(cartMapper, never()).updateById(any());
        verify(cartMapper, never()).insert(any());
    }

    @Test
    void 加购_合并后恰为999_允许更新() {
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        Cart exist = cartOf5(1L);
        exist.setQuantity(800);
        when(cartMapper.selectOne(any())).thenReturn(exist);
        UserContext.set(5L, "a", "USER");

        service.add(dtoOf(10L, 199));

        verify(cartMapper).updateById(argThat(c -> c.getQuantity() == 999));
        verify(cartMapper, never()).insert(any());
    }
}
