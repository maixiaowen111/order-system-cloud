package com.example.order.service;

import com.example.order.entity.Message;
import com.example.order.entity.MessageProcessRecord;
import com.example.order.mapper.MessageMapper;
import com.example.order.mapper.MessageProcessRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 消息处理服务 — 从 OrderEventConsumer 抽出来的"事务执行体"。
 *
 * 为什么要独立成一个 bean：
 *   Spring 的 @Transactional 靠 AOP 代理生效。消费端 OrderEventConsumer 里，
 *   doProcess() 被 onMessage() 同类内部调用——走的是 this.doProcess()，
 *   代理被绕过，事务根本没开。一旦业务中途抛异常，前面插入的 PROCESSING 记录
 *   不会回滚，消息会永久卡在"正在处理"（重投也进不去），要靠告警才发现。
 *   抽成独立 @Service 后，消费端经代理调用本方法，事务真正生效：
 *   业务抛异常 → PROCESSING 记录回滚 → MQ 重投时干干净净重新处理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderEventProcessService {

    private final MessageMapper messageMapper;
    private final MessageProcessRecordMapper processRecordMapper;

    /**
     * 在本地事务里执行业务 + 状态标记，二者原子：
     *   要么业务数据写入 + PROCESSING→SUCCESS 全部成功，
     *   要么全部回滚（MQ 重投时重新执行）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void doProcess(String msgId, String orderNo, Long userId, Map<String, Object> data) {
        // 1. 插入处理记录（PROCESSING 状态）
        //    利用 DB 唯一索引 uk_msg_id 做并发抢占：
        //    两个消费者同时处理同一条消息，只有一个插入成功，另一个抛 DuplicateKeyException。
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
        processRecordMapper.updateStatus(msgId, "SUCCESS", null);
        log.info("[消费] 处理完成，msgId={}, orderNo={}", msgId, orderNo);
    }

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
            // t_message 的 uk_order_type(order_no, type) 防重：
            // MQ 重投时业务消息可能已存在，不影响主流程
            log.info("[幂等] 业务消息已存在，orderNo={}, type={}", orderNo, type);
        }
    }
}
