package com.example.stock.service.impl;

import com.example.common.exception.BusinessException;
import com.example.stock.entity.Stock;
import com.example.stock.entity.StockOperation;
import com.example.stock.mapper.StockMapper;
import com.example.stock.mapper.StockOperationMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 库存并发安全验证（mock mapper + 假的"数据库行锁"语义，不连真库）：
 *
 * 核心命题：
 *   ① 防超卖靠原子 UPDATE（WHERE stock >= ?），不是分布式锁。
 *      FakeStock 用 synchronized 模拟"数据库行锁"的读改写串行化——
 *      20 线程抢 10 件库存，只有 10 个能扣到，另外 10 个拿"库存不足"，绝不超过库存。
 *   ② 幂等键 (orderNo, productId, operation) 防重复：同键二次扣减回放不双扣，
 *      同键二次恢复跳过不双还，最终库存正确。
 *   ③ 商品不存在/下架、库存不足，都抛业务异常而不是静默。
 */
class StockServiceImplTest {

    /** 假的库存"数据库"：行锁语义 + 唯一键闸门，忠实模拟真实 SQL 效果 */
    private static class FakeStock {
        final StockMapper stockMapper = mock(StockMapper.class);
        final StockOperationMapper opMapper = mock(StockOperationMapper.class);
        final AtomicInteger stock;
        final Set<String> applied = ConcurrentHashMap.newKeySet();   // 已抢占的幂等键
        volatile StockOperation lastResult;                          // 最近一次 markResult
        volatile Integer lastClaimQuantity;                          // 最近一次抢占用的数量（回放要带上它）
        Supplier<Stock> stockSupplier;                               // selectById 可覆盖（测缺失/下架）

        FakeStock(int initial) {
            this.stock = new AtomicInteger(initial);
            this.stockSupplier = this::currentEntity;
            // atomicDeduct：synchronized = 模拟 DB 行锁；完整建模 WHERE 条件——
            //   id 存在 + status=1 + 够扣 才算命中 1 行，商品不存在/下架/不足 都返回 0 行
            when(stockMapper.atomicDeduct(anyLong(), anyInt())).thenAnswer(inv -> {
                synchronized (stock) {
                    Stock current = stockSupplier.get();
                    if (current == null || current.getStatus() != 1) return 0;
                    int qty = inv.getArgument(1);
                    if (stock.get() >= qty) {
                        stock.addAndGet(-qty);
                        return 1;
                    }
                    return 0;
                }
            });
            // atomicRestore：无超卖风险，加；商品不存在返回 0 行（调用方仍正常记录结果）
            when(stockMapper.atomicRestore(anyLong(), anyInt())).thenAnswer(inv -> {
                if (stockSupplier.get() == null) return 0;
                int qty = inv.getArgument(1);
                stock.addAndGet(qty);
                return 1;
            });
            when(stockMapper.selectById(anyLong())).thenAnswer(inv -> stockSupplier.get());
            // insertClaim：唯一键闸门，重复插入抛 DuplicateKeyException
            when(opMapper.insertClaim(anyString(), anyLong(), anyString(), anyInt())).thenAnswer(inv -> {
                String key = key(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
                if (!applied.add(key)) {
                    throw new DuplicateKeyException("dup " + key);
                }
                lastClaimQuantity = inv.getArgument(3);   // 记住本次扣/还的数量，回放时带出来
                return 1;
            });
            when(opMapper.markResult(anyString(), anyLong(), anyString(), anyInt(), any())).thenAnswer(inv -> {
                StockOperation op = new StockOperation();
                op.setOrderNo(inv.getArgument(0));
                op.setProductId(inv.getArgument(1));
                op.setOperation(inv.getArgument(2));
                op.setStockAfter(inv.getArgument(3));
                op.setPrice((BigDecimal) inv.getArgument(4));
                lastResult = op;
                return 1;
            });
            // 回放：同键重试时查已记录的结果（带上当时扣/还的数量，供数量一致性校验）
            when(opMapper.selectOne(any())).thenAnswer(inv -> {
                if (lastResult == null) {
                    return null;
                }
                StockOperation replay = new StockOperation();
                replay.setOrderNo(lastResult.getOrderNo());
                replay.setProductId(lastResult.getProductId());
                replay.setOperation(lastResult.getOperation());
                replay.setStockAfter(lastResult.getStockAfter());
                replay.setPrice(lastResult.getPrice());
                replay.setQuantity(lastClaimQuantity);
                return replay;
            });
        }

        Stock currentEntity() {
            Stock s = new Stock();
            s.setId(10L);
            s.setStock(stock.get());
            s.setStatus(1);
            s.setPrice(new BigDecimal("8999.00"));
            return s;
        }

        static String key(String orderNo, Long productId, String op) {
            return orderNo + "|" + productId + "|" + op;
        }
    }

    private static StockServiceImpl service(FakeStock fake) {
        return new StockServiceImpl(fake.stockMapper, fake.opMapper);
    }

    @Test
    void 扣减成功_原子UPDATE扣掉_返回价格() {
        FakeStock fake = new FakeStock(100);
        StockServiceImpl service = service(fake);

        BigDecimal price = service.deduct("A1", 10L, 2);

        assertThat(price).isEqualByComparingTo("8999.00");
        assertThat(fake.stock.get()).isEqualTo(98);                       // 100-2
        assertThat(fake.lastResult.getStockAfter()).isEqualTo(98);        // 结果已回填
    }

    @Test
    void 库存不足_抛异常_原子UPDATE不扣() {
        FakeStock fake = new FakeStock(5);
        StockServiceImpl service = service(fake);

        Throwable t = catchThrowable(() -> service.deduct("A1", 10L, 10));

        assertThat(t).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getMessage()).contains("库存不足"));
        assertThat(fake.stock.get()).isEqualTo(5);  // 一行没扣
    }

    @Test
    void 商品下架_抛异常() {
        FakeStock fake = new FakeStock(100);
        fake.stockSupplier = () -> {
            Stock s = fake.currentEntity();
            s.setStatus(0);  // 下架
            return s;
        };
        StockServiceImpl service = service(fake);

        Throwable t = catchThrowable(() -> service.deduct("A1", 10L, 1));

        assertThat(t).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getMessage()).contains("已下架"));
    }

    @Test
    void 商品不存在_抛异常() {
        FakeStock fake = new FakeStock(100);
        fake.stockSupplier = () -> null;
        StockServiceImpl service = service(fake);

        Throwable t = catchThrowable(() -> service.deduct("A1", 10L, 1));

        assertThat(t).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getMessage()).contains("不存在"));
    }

    // ---------- 幂等键：重复扣减/恢复 ----------

    @Test
    void 同键重复扣减_回放不双扣() {
        FakeStock fake = new FakeStock(10);
        StockServiceImpl service = service(fake);

        BigDecimal first = service.deduct("A1", 10L, 2);   // 扣到 8
        BigDecimal second = service.deduct("A1", 10L, 2);  // 同键重试 → 回放

        assertThat(first).isEqualByComparingTo(second);     // 价格不变，订单金额不受影响
        assertThat(fake.stock.get()).isEqualTo(8);          // 没再扣：还是 8，不是 6
    }

    @Test
    void 同键重复恢复_跳过不双还() {
        FakeStock fake = new FakeStock(10);
        StockServiceImpl service = service(fake);
        service.deduct("A1", 10L, 2);    // 10 → 8

        service.restore("A1", 10L, 2);   // 8 → 10
        service.restore("A1", 10L, 2);   // 同键重试 → 跳过

        assertThat(fake.stock.get()).isEqualTo(10);   // 不是 12，绝不凭空加库存
    }

    @Test
    void 扣减恢复来回_最终库存正确() {
        FakeStock fake = new FakeStock(10);
        StockServiceImpl service = service(fake);

        service.deduct("A1", 10L, 3);    // 10 → 7
        service.deduct("A2", 10L, 2);    // 7 → 5
        service.restore("A1", 10L, 3);   // 5 → 8
        service.restore("A2", 10L, 2);   // 8 → 10

        assertThat(fake.stock.get()).isEqualTo(10);   // 全程净零，无泄漏
    }

    // ---------- 并发：防超卖 ----------

    @Test
    void 并发20线程抢10件库存_只有10个成功_绝不超过库存() throws Exception {
        FakeStock fake = new FakeStock(10);
        StockServiceImpl service = service(fake);
        int threads = 20;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();
        Thread[] pool = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool[i] = new Thread(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                try {
                    service.deduct("order-" + idx, 10L, 1);  // 每单扣 1 件
                    success.incrementAndGet();
                } catch (BusinessException e) {
                    if (e.getMessage().contains("库存不足")) {
                        insufficient.incrementAndGet();
                    }
                }
            });
            pool[i].start();
        }
        for (Thread t : pool) {
            t.join();
        }

        assertThat(success.get()).isEqualTo(10);         // 只有 10 个抢到
        assertThat(insufficient.get()).isEqualTo(10);    // 其余 10 个拿库存不足
        assertThat(fake.stock.get()).isZero();           // 库存精确到 0，没有超卖也没有负数
    }

    @Test
    void 恢复不存在的商品_不崩_记录结果() {
        FakeStock fake = new FakeStock(0);
        fake.stockSupplier = () -> null;
        StockServiceImpl service = service(fake);

        service.restore("A1", 10L, 5);   // 商品没了也要正常返回（幂等闸门照常记录）

        assertThat(fake.lastResult).isNotNull();
        assertThat(fake.lastResult.getStockAfter()).isZero();
    }
}
