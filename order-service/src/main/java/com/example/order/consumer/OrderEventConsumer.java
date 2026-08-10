package com.example.order.consumer;

import com.example.order.entity.Message;
import com.example.order.mapper.MessageMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "ORDER_TOPIC",
        consumerGroup = "order-event-consumer-group"
)
public class OrderEventConsumer implements RocketMQListener<Map> {

    private final MessageMapper messageMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void onMessage(Map data) {
        String orderNo = (String) data.get("orderNo");
        Long userId = Long.valueOf(data.get("userId").toString());
        log.info("[MQ消费] 收到订单事件，orderNo={}", orderNo);

        // ① 赠送积分
        handlePoints(userId, orderNo, data);

        // ② 发送短信
        handleSms(userId, orderNo, data);

        // ③ Push 通知
        handleNotify(userId, orderNo, data);

        log.info("[MQ消费] 处理完成，orderNo={}", orderNo);
    }

    private void handlePoints(Long userId, String orderNo, Map data) {
        Object amount = data.get("totalAmount");
        String content = "下单成功，赠送 " + amount + " 积分";
        log.info("[积分] {}", content);

        saveMessage(userId, orderNo, "POINTS", "积分到账", content);
    }

    private void handleSms(Long userId, String orderNo, Map data) {
        String phone = (String) data.get("receiverPhone");
        String content = "订单 " + orderNo + " 已创建，等待支付";
        log.info("[短信] 发送到 {}, {}", phone, content);

        saveMessage(userId, orderNo, "SMS", "短信通知", content);
    }

    private void handleNotify(Long userId, String orderNo, Map data) {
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
            // 唯一索引 uk_order_type(order_no, type) 防重
            // MQ 重投导致重复消费 → 这里捕获，不抛异常，不阻塞其他消息处理
            log.info("[幂等] 消息已处理过，跳过，orderNo={}, type={}", orderNo, type);
        }
    }
}
