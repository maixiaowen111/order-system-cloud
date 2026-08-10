package com.example.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.order.entity.MessageProcessRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MessageProcessRecordMapper extends BaseMapper<MessageProcessRecord> {

    /** 前置检查：消息是否已处理成功 */
    @Select("SELECT COUNT(1) > 0 FROM t_message_process_record WHERE msg_id = #{msgId} AND status = 'SUCCESS'")
    boolean existsSuccess(@Param("msgId") String msgId);

    /** 前置检查：消息是否正在被另一个消费者处理 */
    @Select("SELECT COUNT(1) > 0 FROM t_message_process_record WHERE msg_id = #{msgId} AND status = 'PROCESSING'")
    boolean existsProcessing(@Param("msgId") String msgId);

    /** 更新处理状态 */
    @Update("UPDATE t_message_process_record SET status = #{status}, error_msg = #{errorMsg} WHERE msg_id = #{msgId}")
    int updateStatus(@Param("msgId") String msgId,
                     @Param("status") String status,
                     @Param("errorMsg") String errorMsg);
}
