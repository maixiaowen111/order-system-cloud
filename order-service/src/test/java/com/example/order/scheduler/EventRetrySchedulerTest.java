package com.example.order.scheduler;

import com.example.order.entity.EventRecord;
import com.example.order.feign.StockFeignClient;
import com.example.order.mapper.EventRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Outbox 独立发布器（EventRetryScheduler）的条件抢占验证（mock mapper，不碰真库）：
 *   多实例部署时两个调度器可能同时扫到同一条 WAIT 记录，
 *   先 claimForSend（WAIT→SENDING，影响行数做闸门）者发送，另一个跳过 —— 消息绝不重复发送。
 *   发送失败则回滚回 WAIT 按指数退避重试。
 *
 *   按事件类型分发（本次新增）：
 *     · ORDER_CREATED → 发 RocketMQ（syncSend ORDER_TOPIC）
 *     · STOCK_RESTORE → 调 stock-service 恢复库存（Feign 逐项补发，带幂等键）
 *   库存恢复超时/下游不可用 → 退回 WAIT 重试，即使请求实际已生效，幂等键让重试变成无害回放。
 */
class EventRetrySchedulerTest {

    private EventRecordMapper eventRecordMapper;
    private RocketMQTemplate rocketMQTemplate;
    private StockFeignClient stockFeignClient;
    private EventRetryScheduler scheduler;

    @BeforeEach
    void setUp() {
        eventRecordMapper = mock(EventRecordMapper.class);
        rocketMQTemplate = mock(RocketMQTemplate.class);
        stockFeignClient = mock(StockFeignClient.class);
        scheduler = new EventRetryScheduler(eventRecordMapper, rocketMQTemplate,
                stockFeignClient, new ObjectMapper());
    }

    private static EventRecord mqEvent(Long id, String orderNo) {
        EventRecord r = new EventRecord();
        r.setId(id);
        r.setOrderNo(orderNo);
        r.setEventType("ORDER_CREATED");
        r.setEventData("{\"orderNo\":\"" + orderNo + "\",\"userId\":5}");
        r.setStatus("WAIT");
        r.setRetryCount(0);
        r.setMaxRetry(3);
        r.setNextRetryTime(LocalDateTime.now());
        return r;
    }

    /** STOCK_RESTORE 事件：items 是取消订单时落的明细（productId + quantity） */
    private static EventRecord stockRestoreEvent(Long id, String orderNo, String itemsJson) {
        EventRecord r = mqEvent(id, orderNo);
        r.setEventType("STOCK_RESTORE");
        r.setEventData("{\"orderNo\":\"" + orderNo + "\",\"items\":" + itemsJson + "}");
        return r;
    }

    // ---------- ORDER_CREATED → RocketMQ ----------

    @Test
    void 抢到发送权的事件才发_没抢到的跳过() {
        EventRecord mine = mqEvent(1L, "NO1");
        EventRecord takenByOther = mqEvent(2L, "NO2");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(mine, takenByOther));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);  // 本实例抢到
        when(eventRecordMapper.claimForSend(eq(2L), anyString())).thenReturn(0);  // 已被另一实例抢走

        scheduler.scanAndRetry();

        // 只有抢到的 NO1 发了，NO2 没发
        verify(rocketMQTemplate, times(1)).syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L));
        // NO1 标记 SUCCESS，NO2 不动
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "SUCCESS".equals(r.getStatus())));
        verify(eventRecordMapper, never()).updateById(argThat(r -> r.getId().equals(2L)));
    }

    @Test
    void 抢占发送权_携带非空实例标识_供崩溃排查() {
        EventRecord mine = mqEvent(1L, "NO1");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(mine));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        // claimForSend 第二参是本实例的 claimOwner：非空、带 order- 前缀，
        // 崩溃后靠它排查"这条 SENDING 是谁发的 / 回收时该不该信"
        verify(eventRecordMapper).claimForSend(eq(1L), argThat(owner ->
                owner != null && owner.startsWith("order-") && owner.length() > 5));
    }

    @Test
    void 每次扫描先回收崩溃实例遗留的SENDING僵尸() {
        when(eventRecordMapper.selectList(any())).thenReturn(List.of());

        scheduler.scanAndRetry();

        // 第一件事就是收回卡在 SENDING 超过阈值的记录 → 别的实例才能补发
        verify(eventRecordMapper).reclaimStuck(any(LocalDateTime.class));
    }

    @Test
    void 发送失败_回滚回WAIT_退避重试() {
        EventRecord record = mqEvent(1L, "NO1");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);
        // 发送抛异常（Broker 挂了等）
        when(rocketMQTemplate.syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L)))
                .thenThrow(new RuntimeException("broker down"));

        scheduler.scanAndRetry();

        // 状态回滚回 WAIT（不是卡在 SENDING），重试次数 +1，下次还能补发
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L)
                        && "WAIT".equals(r.getStatus())
                        && r.getRetryCount() == 1
                        && r.getNextRetryTime() != null));
    }

    @Test
    void 超过最大重试_进入死信FAIL() {
        EventRecord record = mqEvent(1L, "NO1");
        record.setRetryCount(2);   // 再失败一次就 = maxRetry(3)
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);
        when(rocketMQTemplate.syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L)))
                .thenThrow(new RuntimeException("broker down"));

        scheduler.scanAndRetry();

        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "FAIL".equals(r.getStatus())));
    }

    // ---------- STOCK_RESTORE → Feign 恢复库存 ----------

    @Test
    void 恢复库存成功_逐项调Feign_带幂等键_标记SUCCESS() {
        EventRecord record = stockRestoreEvent(1L, "NO1",
                "[{\"productId\":10,\"quantity\":2},{\"productId\":20,\"quantity\":1}]");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        // 每项都调 stock-service 恢复，body 带 orderNo + 商品 + 数量（幂等键）
        // 注意：eventData 里的数字经 Jackson 解析是 Integer，用 Number 统一比较
        verify(stockFeignClient).restore(argThat(body ->
                "NO1".equals(body.get("orderNo"))
                        && ((Number) body.get("productId")).intValue() == 10
                        && ((Number) body.get("quantity")).intValue() == 2));
        verify(stockFeignClient).restore(argThat(body ->
                "NO1".equals(body.get("orderNo"))
                        && ((Number) body.get("productId")).intValue() == 20
                        && ((Number) body.get("quantity")).intValue() == 1));
        // 不是发 MQ 的事件（syncSend 第三参是 long 基本类型，要用 anyLong 而非 any）
        verify(rocketMQTemplate, never()).syncSend(any(), any(Message.class), anyLong());
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "SUCCESS".equals(r.getStatus())));
    }

    @Test
    void 恢复库存超时_回滚回WAIT_重试_不双还库存() {
        EventRecord record = stockRestoreEvent(1L, "NO1",
                "[{\"productId\":10,\"quantity\":2}]");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);
        // Feign 超时/下游不可用（请求可能实际已生效——靠幂等键兜住）
        when(stockFeignClient.restore(any())).thenThrow(new RuntimeException("restore timeout"));

        scheduler.scanAndRetry();

        // 退回 WAIT 退避重试，不是卡死 SENDING；库存那边有幂等键，重试=无害回放
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L)
                        && "WAIT".equals(r.getStatus())
                        && r.getRetryCount() == 1));
    }

    @Test
    void 恢复事件缺items_视为坏数据_重试不崩() {
        EventRecord record = stockRestoreEvent(1L, "NO1", "null");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "WAIT".equals(r.getStatus()) && r.getRetryCount() == 1));
        verify(stockFeignClient, never()).restore(any());
    }

    // ---------- STOCK_COMPENSATE → Feign 恢复库存（下单失败补偿兜底） ----------

    @Test
    void 补偿任务STOCK_COMPENSATE_与恢复同链路_带幂等键_标记SUCCESS() {
        EventRecord record = stockRestoreEvent(1L, "NO1",
                "[{\"productId\":10,\"quantity\":2}]");
        record.setEventType("STOCK_COMPENSATE");   // 下单失败、同步补偿失败后落的持久化补偿任务
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        // 复用 deliverStockRestore：逐项 Feign 恢复，body 带 orderNo + 商品 + 数量（幂等键）
        verify(stockFeignClient).restore(argThat(body ->
                "NO1".equals(body.get("orderNo"))
                        && ((Number) body.get("productId")).intValue() == 10
                        && ((Number) body.get("quantity")).intValue() == 2));
        // 不是发 MQ 的事件
        verify(rocketMQTemplate, never()).syncSend(any(), any(Message.class), anyLong());
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "SUCCESS".equals(r.getStatus())));
    }
}
