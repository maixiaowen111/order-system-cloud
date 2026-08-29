package com.example.stock.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 库存操作幂等记录 — 映射 t_stock_operation 表
 *
 * 唯一键 (orderNo, productId, operation) 就是业务幂等键：
 *   一次"扣减/恢复"只允许生效一次。Feign 重试、调度器补发带上同一业务键，
 *   第二次命中直接回放已记录的结果，绝不再扣/再加库存。
 */
@Data
@TableName("t_stock_operation")
public class StockOperation {

    public static final String OP_DEDUCT = "DEDUCT";
    public static final String OP_RESTORE = "RESTORE";

    @TableId(type = IdType.AUTO)
    private Long id;
    private String orderNo;
    private Long productId;
    /** DEDUCT-扣减 RESTORE-恢复 */
    private String operation;
    private Integer quantity;
    /** 操作后的库存；回放时返回给调用方 */
    private Integer stockAfter;
    /** 扣减时返回的价格；回放时原样返回，订单金额不受重试影响 */
    private BigDecimal price;
    private LocalDateTime createTime;
}
