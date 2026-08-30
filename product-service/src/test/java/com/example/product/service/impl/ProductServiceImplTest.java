package com.example.product.service.impl;

import com.example.common.exception.BusinessException;
import com.example.product.dto.ProductDTO;
import com.example.product.entity.Product;
import com.example.product.mapper.ProductMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品价格/库存/状态参数校验 + 缓存一致性（mock mapper + redis，不碰真库/Redis）：
 *   - price 必须 > 0，stock 必须 >= 0：新增/修改共用同一套规则，非法值 400 且绝不落库；
 *   - status 只能是 0 或 1，非法值 400 且不改库；
 *   - 修改成功必须删对应缓存，落库失败绝不删缓存。
 */
class ProductServiceImplTest {

    private ProductMapper productMapper;
    private RedisTemplate<String, Object> redisTemplate;
    private ProductServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        productMapper = mock(ProductMapper.class);
        redisTemplate = mock(RedisTemplate.class);
        service = new ProductServiceImpl(productMapper, redisTemplate);
    }

    private static Product product(Long id) {
        Product p = new Product();
        p.setId(id);
        p.setName("测试商品");
        p.setPrice(new BigDecimal("99.00"));
        p.setStock(10);
        p.setStatus(1);
        p.setDeleted(0);
        return p;
    }

    private static ProductDTO dto() {
        ProductDTO d = new ProductDTO();
        d.setName("测试商品");
        d.setPrice(new BigDecimal("99.00"));
        d.setStock(10);
        return d;
    }

    // ---------- 商品参数校验（Service 层兜底，非法值 400 且绝不落库） ----------

    @Test
    void 新增_价格为0_400_不落库() {
        ProductDTO d = dto();
        d.setPrice(new BigDecimal("0.00"));

        Throwable t = catchThrowable(() -> service.create(d));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("大于 0");
        verify(productMapper, never()).insert(any());
    }

    @Test
    void 新增_价格为负数_400_不落库() {
        ProductDTO d = dto();
        d.setPrice(new BigDecimal("-1.00"));

        Throwable t = catchThrowable(() -> service.create(d));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(productMapper, never()).insert(any());
    }

    @Test
    void 新增_库存为负数_400_不落库() {
        ProductDTO d = dto();
        d.setStock(-5);

        Throwable t = catchThrowable(() -> service.create(d));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("库存");
        verify(productMapper, never()).insert(any());
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void 修改_价格为负数_400_不落库不删缓存() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        ProductDTO d = dto();
        d.setPrice(new BigDecimal("-1.00"));
        Throwable t = catchThrowable(() -> service.update(1L, d));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(productMapper, never()).updateById(any());
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void 修改_库存为负数_400_不落库() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        ProductDTO d = dto();
        d.setStock(-1);
        Throwable t = catchThrowable(() -> service.update(1L, d));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(productMapper, never()).updateById(any());
    }

    // ---------- 状态只能 0 / 1 ----------

    @Test
    void 改状态_status为2_400_不改库() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        Throwable t = catchThrowable(() -> service.updateStatus(1L, 2));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("0 或 1");
        verify(productMapper, never()).updateById(any());
    }

    @Test
    void 改状态_status为负数_400_不改库() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        Throwable t = catchThrowable(() -> service.updateStatus(1L, -1));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(productMapper, never()).updateById(any());
    }

    @Test
    void 改状态_status合法_更新并删缓存() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        service.updateStatus(1L, 0);

        verify(productMapper).updateById(any());
        verify(redisTemplate).delete("product:detail:1");
    }

    // ---------- 缓存一致性：成功删缓存，落库失败绝不删 ----------

    @Test
    void 修改_成功_必须删缓存() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));

        service.update(1L, dto());

        verify(redisTemplate).delete("product:detail:1");
    }

    @Test
    void 修改_落库失败_不删缓存() {
        when(productMapper.selectById(1L)).thenReturn(product(1L));
        when(productMapper.updateById(any())).thenThrow(new RuntimeException("db down"));

        Throwable t = catchThrowable(() -> service.update(1L, dto()));

        assertThat(t).isInstanceOf(RuntimeException.class);
        verify(redisTemplate, never()).delete(anyString());
    }
}
