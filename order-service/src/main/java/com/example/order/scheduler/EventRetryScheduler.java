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
 * 事件重试调度器 — 定时扫描 MQ 发送失败的事件，尝试补发
 *
 * 场景：发 MQ 时 Broker 宕机 → 事件记录 status=WAIT
 *       → 本调度器每 5 秒扫描一次 → 重新发送 → 成功标记 SUCCESS
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventRetryScheduler {

    private final EventRecordMapper eventRecordMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 5000)
    public void scanAndRetry() {
        LambdaQueryWrapper<EventRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(EventRecord::getStatus, "WAIT")
               .le(EventRecord::getNextRetryTime, LocalDateTime.now())
               .last("LIMIT 20");
        List<EventRecord> list = eventRecordMapper.selectList(wrapper);
        if (list.isEmpty()) return;

        log.info("[补发] 扫描到 {} 条待发送事件", list.size());
        for (EventRecord record : list) {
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
                int retry = record.getRetryCount() + 1;
                record.setRetryCount(retry);
                record.setErrorMsg(e.getMessage());
                if (retry >= record.getMaxRetry()) {
                    record.setStatus("FAIL");
                    log.error("[补发] 事件进入死信，id={}, orderNo={}", record.getId(), record.getOrderNo());
                } else {
                    record.setNextRetryTime(LocalDateTime.now().plusMinutes(retry * 2L));
                    log.warn("[补发] 事件重试，id={}, retryCount={}", record.getId(), retry);
                }
                eventRecordMapper.updateById(record);
            }
        }
    }
}
