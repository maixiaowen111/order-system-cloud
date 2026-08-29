package com.example.order.consumer;

import com.example.order.entity.MessageProcessRecord;
import com.example.order.mapper.MessageProcessRecordMapper;
import com.example.order.service.OrderEventProcessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 订单事件消费者 — 可靠消息消费（双重防线 + 兜底补偿）
 *
 * 防线 1：前置检查 → 已处理的消息直接跳过（主动防御，问题拦截在重投之前）
 * 防线 2：DB 唯一索引 uk_msg_id → 重复插入抛异常（被动防御，最后一道保险）
 * 兜底：  MessageAckScheduler 定时扫描 PROCESSING 僵尸记录并告警
 *
 * 为什么改成接收 MessageExt 而不是 Map？
 *   需要 RocketMQ 消息 ID（msgId）来精确定位"这条消息是否处理过"。
 *   之前用 (order_no, type) 防重，但一个订单可能有多条 MQ 消息（比如补发），
 *   用 msg_id 做唯一标记才能精确识别。
 *
 * 为什么业务处理抽到 OrderEventProcessService：
 *   @Transactional 要生效必须走 AOP 代理，同类内部调用（this.doProcess）会绕过代理。
 *   现在 onMessage() 只做前置检查/分发，真正的事务逻辑经代理调用独立 bean。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "ORDER_TOPIC",
        consumerGroup = "order-event-consumer-group"
)
public class OrderEventConsumer implements RocketMQListener<MessageExt> {

    private final MessageProcessRecordMapper processRecordMapper;
    private final ObjectMapper objectMapper;
    private final OrderEventProcessService processService;

    @Override
    public void onMessage(MessageExt messageExt) {
        String msgId = messageExt.getMsgId();
        log.info("[MQ消费] 收到消息，msgId={}, body={}", msgId, new String(messageExt.getBody()));

        // ========== 防线 1：前置状态检查 ==========
        // 两种情况跳过：
        //   ① SUCCESS  → 已处理完成，直接 ACK
        //   ② PROCESSING → 另一个消费者正在处理，抛异常让 Broker 重投，
        //                   下次投递时要么 SUCCESS（别人处理完了）要么没记录（别人回滚了）
        if (processRecordMapper.existsSuccess(msgId)) {
            log.info("[幂等] msgId={} 已处理成功，跳过", msgId);
            return;
        }
        if (processRecordMapper.existsProcessing(msgId)) {
            log.warn("[并发] msgId={} 正在被另一个消费者处理，等待重投", msgId);
            // 必须抛异常 → 不 ACK → Broker 稍后重投 → 重投时再检查状态
            throw new RuntimeException("消息 " + msgId + " 正在处理中，等待下次投递");
        }

        // 解析消息体
        Map<String, Object> data;
        try {
            data = objectMapper.readValue(messageExt.getBody(), Map.class);
        } catch (Exception e) {
            log.error("[MQ消费] 消息体解析失败，msgId={}", msgId, e);
            // 解析失败 → 不可能重试成功，直接记录死信并返回
            recordFailed(msgId, (String) null, "消息体解析失败: " + e.getMessage());
            return;
        }

        String orderNo = (String) data.get("orderNo");
        Long userId = Long.valueOf(data.get("userId").toString());

        // ========== 防线 2：经代理调用事务处理（OrderEventProcessService） ==========
        // 业务逻辑 + PROCESSING/SUCCESS 状态标记在同一本地事务中，保证原子性：
        //   全部成功 → 提交；中途抛异常 → PROCESSING 回滚，重投时防线 1 发现未处理，重新执行
        try {
            processService.doProcess(msgId, orderNo, userId, data);
        } catch (DuplicateKeyException e) {
            // 并发场景：两个消费者同时拿到同一条消息，都通过了防线 1，
            // 但只有一个能成功 INSERT PROCESSING 记录（uk_msg_id）。
            // 失败的这个必须抛异常 → 不 ACK → Broker 重投，
            // 重投时防线 1 会检查状态：SUCCESS（另一个成功了）或 PROCESSING（还在处理）
            log.warn("[并发] msgId={} 唯一索引冲突，另一个消费者已抢占，等待重投", msgId);
            throw new RuntimeException("并发冲突，msgId=" + msgId + " 已被另一个消费者抢占");
        } catch (Exception e) {
            log.error("[MQ消费] 业务处理异常，msgId={}, orderNo={}", msgId, orderNo, e);
            // 异常会触发 MQ 重投 → 重投时防线 1 检查 status != SUCCESS → 重新处理
            throw e;
        }
    }

    /** 处理失败时记录死信，避免无限重试 */
    private void recordFailed(String msgId, String orderNo, String errorMsg) {
        try {
            MessageProcessRecord record = new MessageProcessRecord();
            record.setMsgId(msgId);
            record.setOrderNo(orderNo != null ? orderNo : "UNKNOWN");
            record.setStatus("FAIL");
            record.setErrorMsg(errorMsg);
            record.setCreateTime(LocalDateTime.now());
            processRecordMapper.insert(record);
        } catch (Exception ignored) {
            // 记录失败本身不应阻塞
        }
    }
}
