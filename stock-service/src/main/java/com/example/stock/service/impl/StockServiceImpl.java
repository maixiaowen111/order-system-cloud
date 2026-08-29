package com.example.stock.service.impl;

import com.example.common.exception.BusinessException;
import com.example.stock.entity.Stock;
import com.example.stock.mapper.StockMapper;
import com.example.stock.service.StockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * 库存服务实现
 *
 * 分布式锁在 stock-service 内部加锁，调用方（order-service）不需要关心锁逻辑
 * 这就是微服务的好处：每个服务封装自己的并发控制策略
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockServiceImpl implements StockService {

    private final StockMapper stockMapper;
    private final RedissonClient redissonClient;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal deduct(Long productId, Integer quantity) {
        RLock lock = redissonClient.getLock("lock:product:" + productId);
        lock.lock();
        try {
            Stock stock = stockMapper.selectById(productId);
            if (stock == null || stock.getStatus() != 1) {
                throw new BusinessException(400, "商品不存在或已下架");
            }
            if (stock.getStock() < quantity) {
                throw new BusinessException(400,
                        "库存不足，剩余：" + stock.getStock());
            }
            stock.setStock(stock.getStock() - quantity);
            stockMapper.updateById(stock);
            log.info("库存扣减成功，productId={}, 扣减={}, 剩余={}",
                    productId, quantity, stock.getStock());
            return stock.getPrice();  // 返回价格供订单计算金额
        } finally {
            lock.unlock();
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restore(Long productId, Integer quantity) {
        // 和扣减拿同一把锁：lock:product:{id}
        // 没有它，扣减（加锁）和恢复（裸读改写）会互相穿插——
        // 两个并发取消各自读到的 stock 都是旧值，恢复就少加了一次，库存永久丢失。
        RLock lock = redissonClient.getLock("lock:product:" + productId);
        lock.lock();
        try {
            Stock stock = stockMapper.selectById(productId);
            if (stock != null) {
                stock.setStock(stock.getStock() + quantity);
                stockMapper.updateById(stock);
                log.info("库存恢复，productId={}, 恢复={}, 当前={}",
                        productId, quantity, stock.getStock());
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Integer getStock(Long productId) {
        Stock stock = stockMapper.selectById(productId);
        return stock != null ? stock.getStock() : 0;
    }
}
