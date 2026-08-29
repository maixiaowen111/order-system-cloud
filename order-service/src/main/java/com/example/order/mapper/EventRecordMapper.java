package com.example.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.order.entity.EventRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface EventRecordMapper extends BaseMapper<EventRecord> {

    /**
     * 条件抢占发送权：只有 status=WAIT 的才轮到本次发送，返回影响行数。
     * 抢占同时写上 claim_owner（谁在发）和 claimed_at（领取时间）：
     * 多实例部署时两个调度器可能同时扫到同一条 WAIT 记录——
     * 谁先执行这条 UPDATE 谁影响行数=1，另一个=0，跳过，消息绝不重复发送。
     */
    @Update("UPDATE t_event_record SET status = 'SENDING', claim_owner = #{owner}, claimed_at = NOW() " +
            "WHERE id = #{id} AND status = 'WAIT'")
    int claimForSend(@Param("id") Long id, @Param("owner") String owner);

    /**
     * 回收僵尸 SENDING 记录：发送实例中途崩溃时记录卡在 SENDING 超过阈值，
     * 下个周期扫回来置回 WAIT（清掉领取痕迹），让其他实例补发（配合消费端 msgId 幂等，重复无害）。
     *
     * 判定基准必须是 claimed_at（领取时间）而不是 next_retry_time（入队/退避时间）：
     * next_retry_time 是事件进入待发送队列的时间，排了队才被领取发送的在途事件，
     * 其 next_retry_time 早已过期——用它判僵死会把"正在正常发送"的事件误回收重复补发。
     */
    @Update("UPDATE t_event_record SET status = 'WAIT', claim_owner = NULL " +
            "WHERE status = 'SENDING' AND claimed_at < #{before}")
    int reclaimStuck(@Param("before") LocalDateTime before);

    /**
     * 条件标记发送成功：必须是"本实例正持有着发送权"才允许 SUCCESS。
     * 防旧实例覆盖：发送期间如果事件被回收（reclaimStuck）并被另一实例重新领取，
     * 旧实例的 UPDATE 命中 0 行——绝不把新实例的状态（可能是 WAIT 重试中）盖成 SUCCESS。
     */
    @Update("UPDATE t_event_record SET status = 'SUCCESS' " +
            "WHERE id = #{id} AND status = 'SENDING' AND claim_owner = #{owner}")
    int markSendSuccess(@Param("id") Long id, @Param("owner") String owner);

    /**
     * 条件标记发送结果（重试回 WAIT / 死信 FAIL）：同样必须仍是本实例持有发送权。
     * 命中 0 行说明发送权已被回收/转手，旧实例的失败计数绝不能写到新实例头上。
     */
    @Update("UPDATE t_event_record SET status = #{status}, retry_count = #{retryCount}, " +
            "next_retry_time = #{nextRetryTime}, error_msg = #{errorMsg} " +
            "WHERE id = #{id} AND status = 'SENDING' AND claim_owner = #{owner}")
    int markSendResult(@Param("id") Long id, @Param("owner") String owner,
                       @Param("status") String status, @Param("retryCount") Integer retryCount,
                       @Param("nextRetryTime") LocalDateTime nextRetryTime,
                       @Param("errorMsg") String errorMsg);

    /**
     * 人工重试入口：把死信 FAIL 复位回 WAIT 重新进发送池（清掉领取痕迹与失败记录）。
     * 只允许 FAIL 复位，其他状态（正在发送/已成功）不受影响，返回影响行数当闸门。
     */
    @Update("UPDATE t_event_record SET status = 'WAIT', retry_count = 0, next_retry_time = NOW(), " +
            "claim_owner = NULL, error_msg = NULL WHERE id = #{id} AND status = 'FAIL'")
    int requeueFailed(@Param("id") Long id);
}
