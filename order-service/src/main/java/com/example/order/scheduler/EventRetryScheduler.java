package com.example.order.scheduler;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.order.entity.EventRecord;
import com.example.order.mapper.EventRecordMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 事件重试调度器 — 独立的 Outbox 发布器，定时扫描待发送事件，补发 MQ
 *
 * 场景：下单只把事件落库（status=WAIT，与订单同事务），本调度器每 5 秒扫描一次，
 *       拿到一条就发一条，成功标记 SUCCESS。发 MQ 时 Broker 宕机 → 记录留在 WAIT →
 *       下个周期重试，直到成功或超过最大重试进入死信（FAIL）。
 *
 * 防重复领取：发送前先 claimForSend() 条件更新（WAIT→SENDING，影响行数做闸门）。
 *   多实例部署时两个调度器可能同时扫到同一条记录，谁先 claim 谁发，另一个跳过。
 *   发送实例崩溃留下的 SENDING 僵尸由 reclaimStuck() 收回 WAIT 补发
 *   （消费端有 msgId 幂等兜底，重复发送无害）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventRetryScheduler {

    /** SENDING 超过该时长视为发送实例崩溃留下的僵尸，收回 WAIT */
    private static final int STUCK_MINUTES = 10;

    private final EventRecordMapper eventRecordMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 5000)
    public void scanAndRetry() {
        // 0. 回收崩溃实例遗留的 SENDING 僵尸，重新进入待发送池
        eventRecordMapper.reclaimStuck(LocalDateTime.now().minusMinutes(STUCK_MINUTES));

        LambdaQueryWrapper<EventRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(EventRecord::getStatus, "WAIT")
               .le(EventRecord::getNextRetryTime, LocalDateTime.now())
               .last("LIMIT 20");
        List<EventRecord> list = eventRecordMapper.selectList(wrapper);
        if (list.isEmpty()) return;

        log.info("[补发] 扫描到 {} 条待发送事件", list.size());
        for (EventRecord record : list) {
            // 1. 条件抢占：只有仍 WAIT 的才轮到本次发送（防多实例重复发送）
            int claimed = eventRecordMapper.claimForSend(record.getId());
            if (claimed == 0) {
                log.info("[补发] 事件已被其他实例领取，跳过 id={}", record.getId());
                continue;
            }
            try {
                Map<String, Object> data = objectMapper.readValue(
                        record.getEventData(), new TypeReference<Map<String, Object>>() {});
                Message<Map<String, Object>> message = MessageBuilder
                        .withPayload(data)
                        .setHeader("KEYS", record.getOrderNo())
                        .build();
                rocketMQTemplate.syncSend("ORDER_TOPIC", message, 3000);

                record.setStatus("SUCCESS");
                eventRecordMapper.updateById(record);
                log.info("[补发] 事件发送成功，id={}, orderNo={}", record.getId(), record.getOrderNo());
            } catch (Exception e) {
                // 发送失败 → 状态回滚回 WAIT，按指数退避排下次重试
                int retry = record.getRetryCount() + 1;
                record.setRetryCount(retry);
                record.setErrorMsg(e.getMessage());
                if (retry >= record.getMaxRetry()) {
                    record.setStatus("FAIL");
                    log.error("[补发] 事件进入死信，id={}, orderNo={}", record.getId(), record.getOrderNo());
                } else {
                    record.setStatus("WAIT");
                    record.setNextRetryTime(LocalDateTime.now().plusMinutes(retry * 2L));
                    log.warn("[补发] 事件重试，id={}, retryCount={}", record.getId(), retry);
                }
                eventRecordMapper.updateById(record);
            }
        }
    }
}
