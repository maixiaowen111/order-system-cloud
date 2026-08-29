package com.example.order.service.impl;

import com.example.order.entity.EventRecord;
import com.example.order.mapper.EventRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 补偿任务落库服务 — 把"下单失败恢复已扣库存"从同步打印日志升级为持久化补偿任务。
 *
 * 为什么需要 REQUIRES_NEW：
 *   调用方（OrderServiceImpl.create）整个事务正在回滚，catch 里的补偿在"注定回滚"
 *   的事务中执行。补偿事件必须在独立事务里落库，否则跟着外层一起回滚 = 补偿任务丢了
 *   = 库存永久少扣。REQUIRES_NEW 挂起当前事务、另开新事务提交，外层回滚不影响它。
 *
 * 事件类型 STOCK_COMPENSATE 与取消订单的 STOCK_RESTORE 复用同一条处理链路
 * （EventRetryScheduler 都走 deliverStockRestore → Feign restore，带幂等键，
 *  失败自动退避重试直到成功或进死信），但语义不同：
 *   · STOCK_RESTORE   = 正常取消订单的库存恢复
 *   · STOCK_COMPENSATE = 下单失败、同步补偿恢复失败后的持久化兜底
 * 库存恢复幂等由 stock-service 的 (orderNo, productId, operation) 键保证，
 * 调度器重复补发是无害回放，不会凭空加库存。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CompensationService {

    /** Outbox 事件类型：下单失败补偿恢复库存（调度器 Feign 补发） */
    public static final String EVENT_STOCK_COMPENSATE = "STOCK_COMPENSATE";

    private final EventRecordMapper eventRecordMapper;
    private final ObjectMapper objectMapper;

    /**
     * 把"恢复一个商品的库存"落成一条持久化补偿任务（独立事务，外层回滚不丢）。
     * 落库后由 EventRetryScheduler 扫描补发，自动重试。
     *
     * @throws IllegalStateException 事件序列化失败时抛出——补偿任务绝不能静默丢失
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void enqueueRestore(String orderNo, Long productId, Integer quantity) {
        EventRecord record = new EventRecord();
        record.setOrderNo(orderNo);
        record.setEventType(EVENT_STOCK_COMPENSATE);
        try {
            Map<String, Object> item = new HashMap<>();
            item.put("productId", productId);
            item.put("quantity", quantity);
            Map<String, Object> data = new HashMap<>();
            data.put("orderNo", orderNo);
            data.put("items", List.of(item));   // 与 STOCK_RESTORE 同构：调度器 deliverStockRestore 直接复用
            record.setEventData(objectMapper.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("补偿事件序列化失败，orderNo=" + orderNo, e);
        }
        record.setStatus("WAIT");
        record.setRetryCount(0);
        record.setMaxRetry(3);
        record.setNextRetryTime(LocalDateTime.now());
        eventRecordMapper.insert(record);
        log.warn("同步补偿失败，已转入持久化补偿任务，orderNo={}, productId={}, quantity={}",
                orderNo, productId, quantity);
    }
}
