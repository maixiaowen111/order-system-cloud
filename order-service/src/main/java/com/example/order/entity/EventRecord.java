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
    /** WAIT / SENDING / SUCCESS / FAIL */
    private String status;
    /** 领取发送权的实例标识（多实例部署时标记"谁在发"，崩溃回收依据之一） */
    private String claimOwner;
    /** 领取时间：SENDING 僵尸判定用它（在途事件被误回收的修复点） */
    private LocalDateTime claimedAt;
    private Integer retryCount;
    private Integer maxRetry;
    private LocalDateTime nextRetryTime;
    private String errorMsg;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
