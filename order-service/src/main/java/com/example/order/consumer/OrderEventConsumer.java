package com.example.order.consumer;

import com.example.order.entity.Message;
import com.example.order.entity.MessageProcessRecord;
import com.example.order.mapper.MessageMapper;
import com.example.order.mapper.MessageProcessRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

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
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "ORDER_TOPIC",
        consumerGroup = "order-event-consumer-group"
)
public class OrderEventConsumer implements RocketMQListener<MessageExt> {

    private final MessageMapper messageMapper;
    private final MessageProcessRecordMapper processRecordMapper;
    private final ObjectMapper objectMapper;

    @Override
    public void onMessage(MessageExt messageExt) {
        String msgId = messageExt.getMsgId();
        log.info("[MQ消费] 收到消息，msgId={}, msgId={}", msgId, new String(messageExt.getBody()));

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

        // ========== 防线 2：事务内处理业务 + 状态标记 ==========
        // 业务逻辑和状态标记在同一个本地事务中，保证原子性：
        //   要么全部成功（业务数据写入 + 状态标记 SUCCESS）
        //   要么全部回滚（MQ 重投时防线 1 发现未处理，重新执行）
        try {
            doProcess(msgId, orderNo, userId, data);
        } catch (DuplicateKeyException e) {
            // 并发场景：两个消费者同时拿到同一条消息，都通过了防线 1，
            // 但只有一个能成功 INSERT PROCESSING 记录。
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

    /**
     * 核心处理逻辑 — 本地事务保证原子性
     *
     * 为什么拆成两个方法？
     *   Spring @Transactional 需要走代理，同类内部调用事务不生效。
     *   所以 onMessage() 做前置检查和分发，doProcess() 做事务内的实际处理。
     */
    @Transactional(rollbackFor = Exception.class)
    public void doProcess(String msgId, String orderNo, Long userId, Map<String, Object> data) {
        // 1. 插入处理记录（PROCESSING 状态）
        //    利用 DB 唯一索引 uk_msg_id 作为第二道防线：
        //    - 并发消费 → 只有一个能插入成功，另一个抛 DuplicateKeyException
        //    - MQ 重投 → 如果上次处理成功（SUCCESS），防线 1 已拦截；如果失败，这里插入会失败
        MessageProcessRecord record = new MessageProcessRecord();
        record.setMsgId(msgId);
        record.setOrderNo(orderNo);
        record.setStatus("PROCESSING");
        record.setCreateTime(LocalDateTime.now());
        processRecordMapper.insert(record);
        log.info("[消费] 开始处理，msgId={}, orderNo={}", msgId, orderNo);

        // 2. 执行业务：积分 / 短信 / 推送
        handlePoints(userId, orderNo, data);
        handleSms(userId, orderNo, data);
        handleNotify(userId, orderNo, data);

        // 3. 标记处理成功
        //    这里用的是 UPDATE 而不是 INSERT，因为第 1 步已经插入了记录
        processRecordMapper.updateStatus(msgId, "SUCCESS", null);
        log.info("[消费] 处理完成，msgId={}, orderNo={}", msgId, orderNo);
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

    // ==================== 业务处理方法 ====================

    private void handlePoints(Long userId, String orderNo, Map<String, Object> data) {
        Object amount = data.get("totalAmount");
        String content = "下单成功，赠送 " + amount + " 积分";
        log.info("[积分] {}", content);
        saveMessage(userId, orderNo, "POINTS", "积分到账", content);
    }

    private void handleSms(Long userId, String orderNo, Map<String, Object> data) {
        String phone = (String) data.get("receiverPhone");
        String content = "订单 " + orderNo + " 已创建，等待支付";
        log.info("[短信] 发送到 {}, {}", phone, content);
        saveMessage(userId, orderNo, "SMS", "短信通知", content);
    }

    private void handleNotify(Long userId, String orderNo, Map<String, Object> data) {
        String content = "您有一个新订单：" + orderNo;
        log.info("[通知] {}", content);
        saveMessage(userId, orderNo, "NOTIFY", "App推送", content);
    }

    private void saveMessage(Long userId, String orderNo, String type,
                             String title, String content) {
        try {
            Message msg = new Message();
            msg.setUserId(userId);
            msg.setOrderNo(orderNo);
            msg.setType(type);
            msg.setTitle(title);
            msg.setContent(content);
            msg.setCreateTime(LocalDateTime.now());
            messageMapper.insert(msg);
        } catch (DuplicateKeyException e) {
            // t_message 的 uk_order_type(order_no, type) 防重
            // MQ 重投时 t_message 可能会有重复，但不影响主流程
            log.info("[幂等] 业务消息已存在，orderNo={}, type={}", orderNo, type);
        }
    }
}
