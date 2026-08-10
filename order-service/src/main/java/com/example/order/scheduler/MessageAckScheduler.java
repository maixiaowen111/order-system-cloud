package com.example.order.scheduler;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.order.entity.MessageProcessRecord;
import com.example.order.mapper.MessageProcessRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * ACK 补偿调度器 — 消费端最后的兜底防线
 *
 * 场景：消费者处理业务成功、更新 process_record 为 SUCCESS 后，
 *       向 Broker 提交 ACK 时网络抖动失败。
 *       RocketMQ Spring Boot 会自动重试提交位点，但如果长时间卡住，
 *       这里扫描出来后打印告警，方便人工介入排查。
 *
 * 注意：这不是重发 ACK（RocketMQ 客户端内部会处理），
 *       而是监控告警——发现"业务成功了但状态异常"的记录。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MessageAckScheduler {

    private final MessageProcessRecordMapper processRecordMapper;

    /**
     * 每 30 秒扫描一次
     * 找出超过 5 分钟还处于 PROCESSING 状态的记录 → 可能是异常卡住
     */
    @Scheduled(fixedDelay = 30_000)
    public void scanStaleProcessing() {
        LambdaQueryWrapper<MessageProcessRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(MessageProcessRecord::getStatus, "PROCESSING")
               .le(MessageProcessRecord::getCreateTime, LocalDateTime.now().minusMinutes(5))
               .last("LIMIT 20");
        List<MessageProcessRecord> list = processRecordMapper.selectList(wrapper);
        if (list.isEmpty()) return;

        log.warn("[ACK补偿] 发现 {} 条超过 5 分钟未完成的消息:", list.size());
        for (MessageProcessRecord r : list) {
            log.warn("[ACK补偿] msgId={}, orderNo={}, 创建时间={} — 可能业务异常卡住，建议人工排查",
                    r.getMsgId(), r.getOrderNo(), r.getCreateTime());
        }
    }
}
