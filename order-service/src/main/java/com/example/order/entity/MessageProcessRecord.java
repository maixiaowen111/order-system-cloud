package com.example.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 消息处理记录 — 消费端幂等标记表
 *
 * 与 t_message 的区别：
 *   t_message          → 业务结果（展示给用户看：积分/短信/推送）
 *   t_message_process_record → 消费标记（这条 MQ 消息处理过没有）
 *
 * 为什么需要这张表？
 *   t_message 用 (order_no, type) 做唯一索引，但一个订单可以有多条 MQ 消息
 *   （比如补发），用 msg_id 做唯一标记才能精确识别"这条消息是不是处理过"。
 */
@Data
@TableName("t_message_process_record")
public class MessageProcessRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    /** RocketMQ 消息 ID（全局唯一） */
    private String msgId;
    /** 关联订单号 */
    private String orderNo;
    /** PROCESSING / SUCCESS */
    private String status;
    /** 失败原因 */
    private String errorMsg;
    private LocalDateTime createTime;
}
