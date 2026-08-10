package com.example.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 用户消息 — MQ消费者处理完非核心业务后写入
 */
@Data
@TableName("t_message")
public class Message {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String orderNo;
    /** POINTS / SMS / NOTIFY */
    private String type;
    private String title;
    private String content;
    private LocalDateTime createTime;
}
