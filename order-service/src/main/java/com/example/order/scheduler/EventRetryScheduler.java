package com.example.order.scheduler;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.order.entity.EventRecord;
import com.example.order.feign.StockFeignClient;
import com.example.order.mapper.EventRecordMapper;
import com.example.order.service.impl.CompensationService;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 事件重试调度器 — 独立的 Outbox 发布器，定时扫描待发送事件，按类型补发：
 *
 *   · ORDER_CREATED    → 发 RocketMQ（下单后通知积分/短信/推送）
 *   · STOCK_RESTORE    → 调 stock-service 恢复库存（取消订单时，Feign 补发）
 *   · STOCK_COMPENSATE → 调 stock-service 恢复库存（下单失败、同步补偿失败的持久化兜底）
 *
 * 场景：业务只把事件落库（status=WAIT，与业务同事务），本调度器每 5 秒扫描一次，
 *       拿到一条就发一条，成功标记 SUCCESS。下游不可用 → 记录留在 WAIT →
 *       下个周期重试，直到成功或超过最大重试进入死信（FAIL）。
 *       库存恢复补发带幂等键（orderNo+productId+RESTORE），重试绝不重复加库存。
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
    private static final String EVENT_STOCK_RESTORE = "STOCK_RESTORE";

    private final EventRecordMapper eventRecordMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final StockFeignClient stockFeignClient;
    private final ObjectMapper objectMapper;

    /**
     * 本实例的发送者标识：claim 事件时写进 claim_owner，崩溃后靠它排查/回收。
     * 刻意用非 final 内联字段——它不参与 @RequiredArgsConstructor 的 4 参构造，
     * 每实例一个，重启换新，保证多实例 claim 互不冒充。
     */
    private String claimOwner = "order-" + UUID.randomUUID().toString().substring(0, 8);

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
            int claimed = eventRecordMapper.claimForSend(record.getId(), claimOwner);
            if (claimed == 0) {
                log.info("[补发] 事件已被其他实例领取，跳过 id={}", record.getId());
                continue;
            }
            try {
                Map<String, Object> data = objectMapper.readValue(
                        record.getEventData(), new TypeReference<Map<String, Object>>() {});
                if (EVENT_STOCK_RESTORE.equals(record.getEventType())
                        || CompensationService.EVENT_STOCK_COMPENSATE.equals(record.getEventType())) {
                    deliverStockRestore(record.getOrderNo(), data);   // 恢复库存：Feign 补发
                } else {
                    deliverToMq(record.getOrderNo(), data);           // 其他：发 RocketMQ
                }
                // 成功标记带"仍持有发送权"条件：发送期间事件被回收（reclaimStuck）并被另一实例
                // 重新领取的，本实例命中 0 行——绝不覆盖新实例的状态（事件已发成功，对方幂等兜底）
                int successUpdated = eventRecordMapper.markSendSuccess(record.getId(), claimOwner);
                if (successUpdated == 0) {
                    log.warn("[补发] 发送成功但发送权已被回收转手，不覆盖新实例状态，id={}, orderNo={}",
                            record.getId(), record.getOrderNo());
                } else {
                    log.info("[补发] 事件发送成功，id={}, orderNo={}, type={}",
                            record.getId(), record.getOrderNo(), record.getEventType());
                }
            } catch (Exception e) {
                // 发送失败 → 回滚回 WAIT 按指数退避重试；超过最大重试进死信 FAIL（告警 + 人工重试）
                int retry = record.getRetryCount() + 1;
                String status;
                LocalDateTime nextRetryTime = null;
                if (retry >= record.getMaxRetry()) {
                    status = "FAIL";
                    log.error("[补发] 事件进入死信，id={}, orderNo={}，请人工介入重试（requeueFailedEvent）",
                            record.getId(), record.getOrderNo(), e);
                } else {
                    status = "WAIT";
                    nextRetryTime = LocalDateTime.now().plusMinutes(retry * 2L);
                    log.warn("[补发] 事件重试，id={}, retryCount={}", record.getId(), retry, e);
                }
                // 失败标记同样必须仍持有发送权：发送权已被回收转手时，旧实例的失败计数
                // 绝不能写到新实例头上（新实例可能已重试成功或进了自己的死信节奏）
                int resultUpdated = eventRecordMapper.markSendResult(record.getId(), claimOwner,
                        status, retry, nextRetryTime, e.getMessage());
                if (resultUpdated == 0) {
                    log.warn("[补发] 发送失败但发送权已被回收转手，不覆盖新实例状态，id={}", record.getId());
                }
            }
        }
    }

    /**
     * 人工重试入口：把一条死信 FAIL 事件复位回 WAIT 重新进发送池。
     * 用于"排除了故障原因后手动补发"——自动重试已放弃的事件，靠人兜底而不是永远卡死。
     * 只复位 FAIL：正在发送/已成功的不会被动。供内部管理端点调用（见 OutboxAdminController）。
     */
    public void requeueFailedEvent(Long id) {
        int updated = eventRecordMapper.requeueFailed(id);
        if (updated == 0) {
            log.warn("人工重试失败：事件不存在或不在 FAIL 状态，id={}", id);
        } else {
            log.info("人工重试：FAIL 事件已复位 WAIT 重新发送，id={}", id);
        }
    }

    /** 发 RocketMQ（ORDER_CREATED 等业务事件） */
    private void deliverToMq(String orderNo, Map<String, Object> data) {
        Message<Map<String, Object>> message = MessageBuilder
                .withPayload(data)
                .setHeader("KEYS", orderNo)
                .build();
        rocketMQTemplate.syncSend("ORDER_TOPIC", message, 3000);
    }

    /**
     * 恢复库存（STOCK_RESTORE / STOCK_COMPENSATE）：逐项调 stock-service，每项带幂等键。
     * 两种事件来源不同（正常取消 / 下单失败补偿兜底），补发链路共用。
     * 超时/下游不可用会抛异常 → 由外层 catch 退回 WAIT 按退避重试；
     * 即使请求其实已生效（超时前到达），幂等键也能让重试变成无害回放。
     */
    private void deliverStockRestore(String orderNo, Map<String, Object> data) {
        Object rawItems = data.get("items");
        if (!(rawItems instanceof List)) {
            throw new IllegalStateException("STOCK_RESTORE 事件缺少 items 数据");
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) rawItems;
        for (Map<String, Object> item : items) {
            Map<String, Object> body = new HashMap<>();
            body.put("orderNo", orderNo);
            body.put("productId", item.get("productId"));
            body.put("quantity", item.get("quantity"));
            stockFeignClient.restore(body);
        }
        log.info("[补发] 库存恢复完成，orderNo={}, 商品数={}", orderNo, items.size());
    }
}
