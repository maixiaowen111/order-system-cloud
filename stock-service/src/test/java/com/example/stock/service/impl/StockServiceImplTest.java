package com.example.stock.service.impl;

import com.example.common.exception.BusinessException;
import com.example.stock.entity.Stock;
import com.example.stock.mapper.StockMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 库存并发控制的验证（mock mapper + mock Redisson，不连真 Redis）：
 *   扣减和恢复必须拿同一把锁 lock:product:{id} —— 保证"并发恢复"不会互相覆盖
 *   （修复前 restore 没加锁，两个取消同时恢复会少加一次，库存永久丢失）。
 *   关键点：恢复库存为 null 的商品时也要正常解锁（finally 兜底）。
 */
class StockServiceImplTest {

    private StockMapper stockMapper;
    private RedissonClient redissonClient;
    private RLock lock;
    private StockServiceImpl service;

    @BeforeEach
    void setUp() {
        stockMapper = mock(StockMapper.class);
        redissonClient = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redissonClient.getLock("lock:product:10")).thenReturn(lock);
        service = new StockServiceImpl(stockMapper, redissonClient);
    }

    private static Stock stock(int stock, int status) {
        Stock s = new Stock();
        s.setId(10L);
        s.setStock(stock);
        s.setStatus(status);
        s.setPrice(new BigDecimal("8999.00"));
        return s;
    }

    @Test
    void 扣减成功_拿锁_原子改库存_还锁() {
        when(stockMapper.selectById(10L)).thenReturn(stock(100, 1));

        BigDecimal price = service.deduct(10L, 2);

        assertThat(price).isEqualByComparingTo("8999.00");
        // 拿的是商品级锁，扣减+恢复共用
        verify(redissonClient).getLock("lock:product:10");
        verify(lock).lock();
        // 库存 100-2=98 写回
        verify(stockMapper).updateById(org.mockito.ArgumentMatchers.argThat(
                s -> s.getStock() == 98));
        verify(lock).unlock();
    }

    @Test
    void 扣减库存不足_抛异常_不写库_仍还锁() {
        when(stockMapper.selectById(10L)).thenReturn(stock(5, 1));

        Throwable t = catchThrowable(() -> service.deduct(10L, 10));

        assertThat(t).isInstanceOf(BusinessException.class);
        verify(stockMapper, never()).updateById(org.mockito.ArgumentMatchers.any());
        verify(lock).unlock();   // finally 兜底：异常也得解锁，否则后面全卡住
    }

    @Test
    void 恢复库存_拿同一把锁() {
        when(stockMapper.selectById(10L)).thenReturn(stock(50, 1));

        service.restore(10L, 5);

        // 关键：restore 和 deduct 必须同一把锁，才是"一致并发控制"
        verify(redissonClient).getLock("lock:product:10");
        verify(lock).lock();
        verify(stockMapper).updateById(org.mockito.ArgumentMatchers.argThat(
                s -> s.getStock() == 55));
        verify(lock).unlock();
    }

    @Test
    void 恢复不存在的商品_不写库_但仍还锁() {
        when(stockMapper.selectById(10L)).thenReturn(null);

        service.restore(10L, 5);

        verify(stockMapper, never()).updateById(org.mockito.ArgumentMatchers.any());
        verify(lock).unlock();
    }
}
