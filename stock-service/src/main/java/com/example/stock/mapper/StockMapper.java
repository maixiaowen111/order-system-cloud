package com.example.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.stock.entity.Stock;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 库存 Mapper — 并发控制的核心在这里
 *
 * atomicDeduct / atomicRestore 用一条原子 UPDATE 完成"读改写"，而不是
 * "先 SELECT 再 UPDATE"：
 *   · deduct 的 WHERE stock >= #{quantity} 是防超卖的唯一可靠闸门——
 *     两个并发请求同时扣，数据库行锁保证只有一个能命中，另一个影响 0 行。
 *   · 不需要分布式锁：DB 原子 UPDATE + 行锁天然串行化同一商品的并发操作，
 *     也避免了"锁在事务提交前释放"导致读到未提交库存的窗口。
 *   · restore 是纯加操作，没有超卖风险，直接原子 UPDATE。
 */
@Mapper
public interface StockMapper extends BaseMapper<Stock> {

    /** 原子扣减：只在库存足够且商品上架时扣，返回影响行数（0=不够/不存在/下架） */
    @Update("UPDATE t_product SET stock = stock - #{quantity} "
            + "WHERE id = #{productId} AND stock >= #{quantity} AND status = 1 AND deleted = 0")
    int atomicDeduct(@Param("productId") Long productId, @Param("quantity") Integer quantity);

    /** 原子恢复：加操作无超卖风险，直接加 */
    @Update("UPDATE t_product SET stock = stock + #{quantity} "
            + "WHERE id = #{productId} AND deleted = 0")
    int atomicRestore(@Param("productId") Long productId, @Param("quantity") Integer quantity);
}
