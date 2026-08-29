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
     * 多实例部署时两个调度器可能同时扫到同一条 WAIT 记录——
     * 谁先执行这条 UPDATE 谁影响行数=1，另一个=0，跳过，消息绝不重复发送。
     */
    @Update("UPDATE t_event_record SET status = 'SENDING' WHERE id = #{id} AND status = 'WAIT'")
    int claimForSend(@Param("id") Long id);

    /**
     * 回收僵尸 SENDING 记录：发送实例中途崩溃时记录卡在 SENDING 超过阈值，
     * 下个周期扫回来置回 WAIT，让其他实例补发（配合消费端 msgId 幂等，重复无害）。
     */
    @Update("UPDATE t_event_record SET status = 'WAIT' WHERE status = 'SENDING' AND next_retry_time < #{before}")
    int reclaimStuck(@Param("before") LocalDateTime before);
}
