package com.example.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.order.entity.Order;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OrderMapper extends BaseMapper<Order> {

    /**
     * 条件更新：只有 WAIT_PAY 才置 PAID，返回影响行数。
     * 并发下两个请求同时支付，只有一个能命中——谁的影响行数=0 谁被拦下。
     */
    @Update("UPDATE t_order SET status = 'PAID' WHERE id = #{id} AND status = 'WAIT_PAY' AND deleted = 0")
    int markPaid(@Param("id") Long id);

    /**
     * 条件更新：只有 WAIT_PAY 才置 CANCELLED，返回影响行数。
     * 并发取消同理——先抢到取消权的那一个才恢复库存，杜绝重复恢复。
     */
    @Update("UPDATE t_order SET status = 'CANCELLED' WHERE id = #{id} AND status = 'WAIT_PAY' AND deleted = 0")
    int markCancelled(@Param("id") Long id);
}
