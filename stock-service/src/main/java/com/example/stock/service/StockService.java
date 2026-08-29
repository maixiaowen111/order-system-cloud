package com.example.stock.service;

public interface StockService {
    /**
     * 扣减库存（带业务幂等键）
     * @param orderNo  业务单号（订单号），构成幂等键的一部分，防止重复扣减
     * @return 商品的当前价格（用于订单计算金额）
     */
    java.math.BigDecimal deduct(String orderNo, Long productId, Integer quantity);

    /** 恢复库存（取消订单时），orderNo 同样做幂等键，防止重复加库存 */
    void restore(String orderNo, Long productId, Integer quantity);

    /** 查询当前库存 */
    Integer getStock(Long productId);
}
