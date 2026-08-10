package com.example.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 本地事件记录 — MQ 发送失败兜底
 */
@Data
@TableName("t_event_record")
public class EventRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String orderNo;
    private String eventType;
    /** JSON 格式的事件数据 */
    private String eventData;
    /** WAIT / SUCCESS / FAIL */
    private String status;
    private Integer retryCount;
    private Integer maxRetry;
    private LocalDateTime nextRetryTime;
    private String errorMsg;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
