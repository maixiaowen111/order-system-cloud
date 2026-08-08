package com.example.stock.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.math.BigDecimal;

/**
 * 库存实体 — 映射 t_product 表
 *
 * 注意：stock-service 不拥有 Product 的全部字段，只关心库存相关
 * 这是微服务拆分后常见的设计：每个服务只映射自己需要的列
 */
@Data
@TableName("t_product")
public class Stock {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String name;
    private BigDecimal price;
    private Integer stock;
    private Integer status;
}
