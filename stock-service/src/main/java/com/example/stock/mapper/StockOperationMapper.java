package com.example.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.stock.entity.StockOperation;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

/**
 * 库存操作幂等表 Mapper
 *
 * insertClaim 是"幂等闸门"：依赖唯一键 (orderNo, productId, operation)。
 *   第一个请求插入成功（拿到闸门）才允许动库存；
 *   第二个同键请求插入撞唯一键 → 抛 DuplicateKeyException → 走回放分支，绝不再扣。
 *   插入和库存 UPDATE 在同一个本地事务里，失败一起回滚，闸门自动释放。
 */
@Mapper
public interface StockOperationMapper extends BaseMapper<StockOperation> {

    /** 抢占业务幂等键：撞唯一键会抛 DuplicateKeyException */
    @Insert("INSERT INTO t_stock_operation (order_no, product_id, operation, quantity) "
            + "VALUES (#{orderNo}, #{productId}, #{operation}, #{quantity})")
    int insertClaim(@Param("orderNo") String orderNo,
                    @Param("productId") Long productId,
                    @Param("operation") String operation,
                    @Param("quantity") Integer quantity);

    /** 记录操作结果：库存操作完成后回填，供同键重试回放 */
    @Update("UPDATE t_stock_operation SET stock_after = #{stockAfter}, price = #{price} "
            + "WHERE order_no = #{orderNo} AND product_id = #{productId} AND operation = #{operation}")
    int markResult(@Param("orderNo") String orderNo,
                   @Param("productId") Long productId,
                   @Param("operation") String operation,
                   @Param("stockAfter") Integer stockAfter,
                   @Param("price") BigDecimal price);

    /** 删除一条幂等记录（用于补偿场景清理，当前流程靠事务回滚即可，保留备用） */
    @Delete("DELETE FROM t_stock_operation "
            + "WHERE order_no = #{orderNo} AND product_id = #{productId} AND operation = #{operation}")
    int deleteByBizKey(@Param("orderNo") String orderNo,
                       @Param("productId") Long productId,
                       @Param("operation") String operation);
}
