package com.example.stock.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.common.exception.BusinessException;
import com.example.stock.entity.Stock;
import com.example.stock.entity.StockOperation;
import com.example.stock.mapper.StockMapper;
import com.example.stock.mapper.StockOperationMapper;
import com.example.stock.service.StockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 库存服务实现 — 并发安全靠两条，不靠分布式锁：
 *
 * ① 原子 UPDATE 防超卖：deduct 用 `UPDATE ... SET stock=stock-? WHERE stock>=?`，
 *    数据库行锁天然串行化同一商品的并发扣减，只有一个请求能命中。
 *    之前"Redis 锁 + SELECT + UPDATE"有两个隐患：锁释放与事务提交不同步，
 *    且锁本身不是防超卖的可靠闸门；现在 DB 原子 UPDATE 一步到位。
 *
 * ② 幂等键防重复：唯一键 (orderNo, productId, operation) 做闸门。
 *    扣减/恢复先 insertClaim 抢占该键——撞唯一键就说明这个业务操作已经处理过，
 *    直接回放已记录的结果（扣减返回原价格、恢复直接跳过），绝不再扣/再加。
 *    这是 order-service Feign 重试、调度器补发的兜底：超时重试不会双扣/双还。
 *
 * 本地事务：insertClaim + 原子 UPDATE + markResult 同进同退（@Transactional）。
 *   扣不动抛异常 → 闸门随事务回滚自动释放，调用方重试时还能再试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockServiceImpl implements StockService {

    private final StockMapper stockMapper;
    private final StockOperationMapper stockOperationMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal deduct(String orderNo, Long productId, Integer quantity) {
        // ① 幂等闸门：同键已处理过 → 回放，绝不再扣
        try {
            stockOperationMapper.insertClaim(orderNo, productId, StockOperation.OP_DEDUCT, quantity);
        } catch (DuplicateKeyException e) {
            StockOperation done = findExisting(orderNo, productId, StockOperation.OP_DEDUCT);
            if (done != null && done.getStockAfter() != null) {
                assertSameQuantity(done, quantity, "扣减");
                log.info("幂等命中（扣减）：orderNo={}, productId={} 已处理过，回放结果", orderNo, productId);
                return done.getPrice();
            }
            // 理论上不会到这：同键并发在途时让调用方稍后重试
            throw new BusinessException(500, "该扣减请求正在处理中，请稍后重试");
        }

        // ② 原子扣减：WHERE stock >= ? 是并发防超卖的唯一可靠闸门
        int affected = stockMapper.atomicDeduct(productId, quantity);
        if (affected == 0) {
            // 扣不动：要么商品不存在/下架，要么库存不足（闸门随事务回滚自动释放）
            Stock stock = stockMapper.selectById(productId);
            if (stock == null || stock.getStatus() != 1) {
                throw new BusinessException(400, "商品不存在或已下架");
            }
            throw new BusinessException(400, "库存不足，剩余：" + stock.getStock());
        }

        // ③ 回填结果，供同键重试回放
        Stock after = stockMapper.selectById(productId);
        stockOperationMapper.markResult(orderNo, productId, StockOperation.OP_DEDUCT,
                after.getStock(), after.getPrice());
        log.info("库存扣减成功，orderNo={}, productId={}, 扣减={}, 剩余={}",
                orderNo, productId, quantity, after.getStock());
        return after.getPrice();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restore(String orderNo, Long productId, Integer quantity) {
        // ① 幂等闸门：同键已恢复过 → 跳过，绝不再加（重复取消/重试不会凭空加库存）
        try {
            stockOperationMapper.insertClaim(orderNo, productId, StockOperation.OP_RESTORE, quantity);
        } catch (DuplicateKeyException e) {
            StockOperation done = findExisting(orderNo, productId, StockOperation.OP_RESTORE);
            if (done != null && done.getStockAfter() != null) {
                assertSameQuantity(done, quantity, "恢复");
                log.info("幂等命中（恢复）：orderNo={}, productId={} 已恢复过，跳过", orderNo, productId);
                return;
            }
            // 同键并发在途时让调用方稍后重试
            throw new BusinessException(500, "该恢复请求正在处理中，请稍后重试");
        }

        // ② 原子恢复：加操作无超卖风险，直接加
        stockMapper.atomicRestore(productId, quantity);

        // ③ 回填结果
        Stock after = stockMapper.selectById(productId);
        stockOperationMapper.markResult(orderNo, productId, StockOperation.OP_RESTORE,
                after != null ? after.getStock() : 0, null);
        log.info("库存恢复，orderNo={}, productId={}, 恢复={}, 当前={}",
                orderNo, productId, quantity, after != null ? after.getStock() : 0);
    }

    @Override
    public Integer getStock(Long productId) {
        Stock stock = stockMapper.selectById(productId);
        return stock != null ? stock.getStock() : 0;
    }

    private StockOperation findExisting(String orderNo, Long productId, String operation) {
        return stockOperationMapper.selectOne(new LambdaQueryWrapper<StockOperation>()
                .eq(StockOperation::getOrderNo, orderNo)
                .eq(StockOperation::getProductId, productId)
                .eq(StockOperation::getOperation, operation));
    }

    /**
     * 幂等回放前校验数量一致：同一个幂等键 (orderNo, productId, operation) 只对应一次"扣/还"。
     * 若重试传入的数量和已处理的数量不一致，说明调用方在拿同一业务键"偷偷改数量"——
     * 必须明确报参数冲突，而不是静默回放（否则同键不同 quantity 会造成调用方以为生效了）。
     */
    private void assertSameQuantity(StockOperation done, Integer requested, String action) {
        if (!Objects.equals(done.getQuantity(), requested)) {
            throw new BusinessException(400,
                    "参数冲突：订单 " + done.getOrderNo() + " 商品 " + done.getProductId()
                            + " 的" + action + "已处理过（数量=" + done.getQuantity()
                            + "），本次请求数量=" + requested + "，同一幂等键不允许修改数量");
        }
    }
}
