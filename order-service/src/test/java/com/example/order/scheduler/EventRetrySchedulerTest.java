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
import java.util.Objects;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Outbox 独立发布器（EventRetryScheduler）的条件抢占验证（mock mapper，不碰真库）：
 *   多实例部署时两个调度器可能同时扫到同一条 WAIT 记录，
 *   先 claimForSend（WAIT→SENDING，影响行数做闸门）者发送，另一个跳过 —— 消息绝不重复发送。
 *   发送失败则回滚回 WAIT 按指数退避重试，超最大重试进死信 FAIL。
 *
 *   新旧实例互不覆盖（本次加固）：
 *     成功/失败的状态回写都不再是无条件 updateById，而是带"仍持有发送权"条件的
 *     markSendSuccess / markSendResult（WHERE id + SENDING + claim_owner）。
 *     发送期间被回收（reclaimStuck）并被另一实例重新领取的事件，旧实例命中 0 行
 *     → 不覆盖新实例的状态；新实例自行按自己的节奏补发。
 *
 *   按事件类型分发：
 *     · ORDER_CREATED → 发 RocketMQ（syncSend ORDER_TOPIC）
 *     · STOCK_RESTORE / STOCK_COMPENSATE → 调 stock-service 恢复库存（Feign 逐项补发，带幂等键）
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

    /** 断言"本实例的 claimOwner"：非空、带 order- 前缀（崩溃后靠它排查） */
    private static String thisInstanceOwner() {
        return argThat(owner -> owner != null && owner.startsWith("order-") && owner.length() > 5);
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
        // NO1 条件标记 SUCCESS（带本实例 owner），NO2 完全不碰
        verify(eventRecordMapper).markSendSuccess(eq(1L), thisInstanceOwner());
        verify(eventRecordMapper, never()).markSendSuccess(eq(2L), anyString());
        verify(eventRecordMapper, never()).updateById(any());
    }

    @Test
    void 抢占发送权_携带非空实例标识_供崩溃排查() {
        EventRecord mine = mqEvent(1L, "NO1");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(mine));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        // claimForSend 第二参是本实例的 claimOwner：非空、带 order- 前缀，
        // 崩溃后靠它排查"这条 SENDING 是谁发的 / 回收时该不该信"
        verify(eventRecordMapper).claimForSend(eq(1L), thisInstanceOwner());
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

        // 条件回写：仍持发送权 → 状态回 WAIT（不是卡在 SENDING）、重试次数 +1、排下次退避时间
        verify(eventRecordMapper).markSendResult(eq(1L), thisInstanceOwner(),
                eq("WAIT"), eq(1), argThat(Objects::nonNull), anyString());
        verify(eventRecordMapper, never()).updateById(any());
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

        // 死信：状态 FAIL、重试次数到 3、不再排下次重试（nextRetryTime=null）
        verify(eventRecordMapper).markSendResult(eq(1L), thisInstanceOwner(),
                eq("FAIL"), eq(3), isNull(), anyString());
    }

    // ---------- 新旧实例互不覆盖（本次加固核心） ----------

    @Test
    void 旧实例发送成功_发送权已被回收转手_命中0行_不覆盖新实例() {
        EventRecord record = mqEvent(1L, "NO1");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);
        // 发送期间该事件被 reclaimStuck 回收并被另一实例重新领取（SENDING + 新 claim_owner）
        // → 旧实例的 markSendSuccess 条件更新命中 0 行
        when(eventRecordMapper.markSendSuccess(eq(1L), anyString())).thenReturn(0);

        scheduler.scanAndRetry();

        // 旧实例不写任何状态：新实例的状态（可能是自己的 SENDING/WAIT）原样保留，
        // 不会凭空把记录盖成 SUCCESS（另一方已重新领取，会按自己的节奏补发）
        verify(eventRecordMapper).markSendSuccess(eq(1L), thisInstanceOwner());
        verify(eventRecordMapper, never()).updateById(any());
        verify(eventRecordMapper, never()).markSendResult(any(), anyString(), anyString(),
                any(), any(), anyString());
    }

    @Test
    void 旧实例发送失败_发送权已被回收转手_不把失败计数写上新实例() {
        EventRecord record = mqEvent(1L, "NO1");
        record.setRetryCount(2);
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);
        when(rocketMQTemplate.syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L)))
                .thenThrow(new RuntimeException("broker down"));
        // 旧实例（本实例）的发送权已被回收 → markSendResult 命中 0 行
        when(eventRecordMapper.markSendResult(eq(1L), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(0);

        scheduler.scanAndRetry();

        // 旧实例的"第 3 次失败 → FAIL"绝不能落到新实例头上：
        // 新实例已重新领取、从自己的 retry_count 起算，旧实例这轮计数被丢弃
        verify(eventRecordMapper).markSendResult(eq(1L), thisInstanceOwner(),
                eq("FAIL"), eq(3), isNull(), anyString());
        verify(eventRecordMapper, never()).updateById(any());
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
        verify(eventRecordMapper).markSendSuccess(eq(1L), thisInstanceOwner());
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
        verify(eventRecordMapper).markSendResult(eq(1L), thisInstanceOwner(),
                eq("WAIT"), eq(1), argThat(Objects::nonNull), anyString());
    }

    @Test
    void 恢复事件缺items_视为坏数据_重试不崩() {
        EventRecord record = stockRestoreEvent(1L, "NO1", "null");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(eq(1L), anyString())).thenReturn(1);

        scheduler.scanAndRetry();

        verify(eventRecordMapper).markSendResult(eq(1L), thisInstanceOwner(),
                eq("WAIT"), eq(1), argThat(Objects::nonNull), anyString());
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
        verify(eventRecordMapper).markSendSuccess(eq(1L), thisInstanceOwner());
    }

    // ---------- 人工重试：死信 FAIL 复位重发 ----------

    @Test
    void 人工重试_死信FAIL复位WAIT重新进入发送池() {
        when(eventRecordMapper.requeueFailed(1L)).thenReturn(1);   // 命中，复位成功

        scheduler.requeueFailedEvent(1L);

        verify(eventRecordMapper).requeueFailed(1L);
    }

    @Test
    void 人工重试_事件不在FAIL_命中0行_不误伤() {
        when(eventRecordMapper.requeueFailed(2L)).thenReturn(0);   // 正在发送/已成功的复位 0 行

        scheduler.requeueFailedEvent(2L);

        verify(eventRecordMapper).requeueFailed(2L);
    }
}
