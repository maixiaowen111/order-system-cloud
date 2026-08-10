package com.example.order.validate;

import com.example.order.entity.Cart;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 订单校验上下文 — 携带校验过程中需要的所有数据
 *
 * 为什么用上下文而不是方法参数？
 *   每个 Handler 可能需要不同的数据，通过上下文传递避免参数列表膨胀。
 *   新增 Handler 需要新数据时，往上下文加字段就行，不影响已有 Handler 的签名。
 */
@Data
public class OrderValidateContext {

    /** 购物车记录 */
    private List<Cart> cartList;

    /** 校验错误（不立即抛异常，收集完一起返回，给用户完整提示） */
    private List<String> errors = new ArrayList<>();

    public boolean hasError() {
        return !errors.isEmpty();
    }

    public void addError(String msg) {
        errors.add(msg);
    }
}
