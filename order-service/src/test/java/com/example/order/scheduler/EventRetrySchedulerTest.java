package com.example.order.scheduler;

import com.example.order.entity.EventRecord;
import com.example.order.mapper.EventRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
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
 */
class EventRetrySchedulerTest {

    private EventRecordMapper eventRecordMapper;
    private RocketMQTemplate rocketMQTemplate;
    private EventRetryScheduler scheduler;

    @BeforeEach
    void setUp() {
        eventRecordMapper = mock(EventRecordMapper.class);
        rocketMQTemplate = mock(RocketMQTemplate.class);
        scheduler = new EventRetryScheduler(eventRecordMapper, rocketMQTemplate,
                new ObjectMapper());
    }

    private static EventRecord event(Long id, String orderNo) {
        EventRecord r = new EventRecord();
        r.setId(id);
        r.setOrderNo(orderNo);
        r.setEventData("{\"orderNo\":\"" + orderNo + "\",\"userId\":5}");
        r.setStatus("WAIT");
        r.setRetryCount(0);
        r.setMaxRetry(3);
        r.setNextRetryTime(LocalDateTime.now());
        return r;
    }

    @Test
    void 抢到发送权的事件才发_没抢到的跳过() {
        EventRecord mine = event(1L, "NO1");
        EventRecord takenByOther = event(2L, "NO2");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(mine, takenByOther));
        when(eventRecordMapper.claimForSend(1L)).thenReturn(1);  // 本实例抢到
        when(eventRecordMapper.claimForSend(2L)).thenReturn(0);  // 已被另一实例抢走

        scheduler.scanAndRetry();

        // 只有抢到的 NO1 发了，NO2 没发
        verify(rocketMQTemplate, times(1)).syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L));
        // NO1 标记 SUCCESS，NO2 不动
        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "SUCCESS".equals(r.getStatus())));
        verify(eventRecordMapper, never()).updateById(argThat(r -> r.getId().equals(2L)));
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
        EventRecord record = event(1L, "NO1");
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(1L)).thenReturn(1);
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
        EventRecord record = event(1L, "NO1");
        record.setRetryCount(2);   // 再失败一次就 = maxRetry(3)
        when(eventRecordMapper.selectList(any())).thenReturn(List.of(record));
        when(eventRecordMapper.claimForSend(1L)).thenReturn(1);
        when(rocketMQTemplate.syncSend(eq("ORDER_TOPIC"), any(Message.class), eq(3000L)))
                .thenThrow(new RuntimeException("broker down"));

        scheduler.scanAndRetry();

        verify(eventRecordMapper).updateById(argThat(r ->
                r.getId().equals(1L) && "FAIL".equals(r.getStatus())));
    }
}
