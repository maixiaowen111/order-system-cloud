package com.example.order.service.impl;

import com.example.order.entity.EventRecord;
import com.example.order.mapper.EventRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 补偿任务落库（mock mapper，不碰真库）：
 *   下单失败、同步补偿失败后，把"恢复一个商品库存"落成 STOCK_COMPENSATE 事件，
 *   数据与 STOCK_RESTORE 同构（items 数组），调度器 deliverStockRestore 直接复用，
 *   带幂等键明细（orderNo + productId + quantity），自动重试直到成功或进死信。
 */
class CompensationServiceTest {

    private final EventRecordMapper eventRecordMapper = mock(EventRecordMapper.class);
    private final CompensationService compensationService =
            new CompensationService(eventRecordMapper, new ObjectMapper());

    @Test
    void 补偿失败进任务_落STOCK_COMPENSATE事件_带幂等键明细() {
        compensationService.enqueueRestore("NO2026", 10L, 2);

        verify(eventRecordMapper).insert(argThat(rec ->
                "STOCK_COMPENSATE".equals(rec.getEventType())
                        && "NO2026".equals(rec.getOrderNo())
                        && "WAIT".equals(rec.getStatus())
                        && rec.getRetryCount() == 0
                        && rec.getMaxRetry() == 3
                        && rec.getNextRetryTime() != null
                        // 数据与 STOCK_RESTORE 同构：{"orderNo","items":[{"productId","quantity"}]}
                        && rec.getEventData() != null
                        && rec.getEventData().contains("NO2026")
                        && rec.getEventData().contains("10")
                        && rec.getEventData().contains("2")));
    }

    @Test
    void 多个失败商品_逐条落任务_不互相覆盖() {
        compensationService.enqueueRestore("NO2026", 10L, 2);
        compensationService.enqueueRestore("NO2026", 20L, 1);

        // t_event_record 只有非唯一索引 idx_order_no，没有 (order_no, event_type) 唯一键，
        // 同 order 的补偿项各自独立落库、独立重试；stock-service 幂等键保证不会双还
        // 断言用 "productId":N（带 JSON 键前缀）避免 orderNo "NO2026" 里的 "20" 误匹配
        verify(eventRecordMapper).insert(argThat(rec -> rec.getEventData().contains("\"productId\":10")));
        verify(eventRecordMapper).insert(argThat(rec -> rec.getEventData().contains("\"productId\":20")));
    }
}
